package com.intechcore.polarion.extension.hotreload.inject;

import com.intechcore.polarion.extension.hotreload.descriptor.ExtensionDescriptor;
import com.intechcore.polarion.extension.hotreload.internal.Reflect;
import com.polarion.alm.tracker.ITrackerService;
import com.polarion.alm.tracker.workflow.config.IContribution;
import com.polarion.alm.tracker.workflow.IContributionsManager;
import com.polarion.platform.core.PlatformContext;
import com.polarion.platform.jobs.IJobService;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.osgi.framework.Bundle;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Writes HiveMind contributions straight into the Polarion singletons that copied them at startup.
 * <p>
 * Polarion never reads these configuration points again after startup: Guice copies them into its singletons, and
 * the HiveMind registry refuses new contributions once started. So the singletons are the only place to change.
 */
public class ContributionInjector {

    private static final String UI_BUNDLE = "com.polarion.alm.ui";
    private static final String WIKI_BUNDLE = "com.polarion.alm.wiki";
    private static final String GUICE_BUNDLE = "com.polarion.platform.guice";
    private static final String GUICE_PLATFORM = "com.polarion.platform.guice.ipi.GuicePlatform";
    private static final String TRACKER_BUNDLE = "com.polarion.alm.tracker";
    private static final String INSTANCE_PREFIX = "instance:";

    private final List<String> log;
    private final JobUnitFactories jobUnitFactories;

    public ContributionInjector(@NotNull List<String> log) {
        this.log = log;
        this.jobUnitFactories = new JobUnitFactories(
                () -> PlatformContext.getPlatform().lookupService(IJobService.class).getJobUnitRepository(), log);
    }

    /**
     * Removes what the old revision of a bundle contributed. Entries are matched by key, and object values also by
     * the class loader that loaded them, so stale objects go even when the new descriptor dropped their key.
     * <p>
     * Workflow holders stay in place: {@link #add} points them to the class of the new revision, and
     * {@link #finish} removes those of uninstalled bundles. Velocity and rendering context keys go only when
     * {@link #add} can create them again, that is for {@code instance:} values.
     */
    public void remove(@NotNull ExtensionDescriptor descriptor, @NotNull String symbolicName, @Nullable ClassLoader oldClassLoader) {
        removeAdministrationPages(descriptor);
        removeWidgets(descriptor.getWidgets().keySet(), oldClassLoader);
        replaceVelocityContext(descriptor.getVelocityContext(), oldClassLoader, Map.of());
        replaceRenderingContext(descriptor.getRenderingContext(), oldClassLoader, Map.of());
        removeNavigationExtenders(oldClassLoader);
        jobUnitFactories.collect(symbolicName, descriptor);
        collectWorkflowHolders(symbolicName, oldClassLoader);
    }

    /**
     * Builds the lazily created HiveMind services this class reads, while every extension jar still exists.
     * HiveMind loads all contributed classes when it builds them: built later, after a jar was deleted, one class
     * resolves to {@code null} and ContributionsManager stops filling its functions half way (NPE in
     * {@code setFunctionsList}), losing Polarion's own functions too until restart.
     */
    public static void buildLazyServices() {
        ITrackerService trackerService = PlatformContext.getPlatform().lookupService(ITrackerService.class);
        trackerService.getWorkflowManager().getContributionsManager().getFunctions("WorkItem");
        Object provider = guiceInstance(UI_BUNDLE, "com.polarion.alm.portal.web.server.NavigationTopicProvider");
        for (Object extender : castMap(Reflect.getField(provider, "extenders")).values()) {
            Reflect.unwrapHiveMindProxy(extender);
        }
    }

    public void add(@NotNull ExtensionDescriptor descriptor, @NotNull Bundle bundle) {
        addAdministrationPages(descriptor.getAdministrationPages());
        addWidgets(descriptor.getWidgets(), bundle);
        replaceVelocityContext(Map.of(), null, instantiateValues(descriptor.getVelocityContext(), bundle));
        replaceRenderingContext(Map.of(), null, instantiateValues(descriptor.getRenderingContext(), bundle));
        addNavigationExtenders(descriptor.getNavigationExtenderClasses(), bundle);
        jobUnitFactories.replace(bundle.getSymbolicName(), descriptor, className -> Reflect.newInstance(loadClass(bundle, className)));
        repointWorkflowHolders(bundle);
        addWorkflowFunctions(descriptor.getWorkflowFunctions(), bundle);
    }

    /**
     * Removes the workflow holders no new revision claimed, because their bundle is uninstalled. The holders of
     * the unfinished bundles stay: only they can bring back conditions, validators and signature policies.
     *
     * @param unfinished the symbolic names of the bundles that did not come back
     */
    public void finish(@NotNull Set<String> unfinished) {
        jobUnitFactories.finish(unfinished);
        Set<Object> unclaimed = PendingWorkflowHolders.takeAllExcept(unfinished);
        if (unclaimed.isEmpty()) {
            return;
        }
        WorkflowContributions contributions = workflowContributions();
        if (contributions != null) {
            log.add("workflow contributions: removed " + contributions.remove(unclaimed));
        }
    }

    /**
     * @return the symbolic names of the bundles whose old workflow holders or job factories wait for a new revision
     */
    @NotNull
    public static Set<String> pendingSymbolicNames() {
        Set<String> names = PendingWorkflowHolders.symbolicNames();
        names.addAll(JobUnitFactories.pendingSymbolicNames());
        return names;
    }

    // --- administration pages: AdministrationPageExtenderProvider (Guice singleton) ---

    /**
     * Removes pages by key, and also every page whose URL points into one of the bundle's web applications:
     * those pages cannot work once the context is gone.
     */
    private void removeAdministrationPages(@NotNull ExtensionDescriptor descriptor) {
        Set<String> keys = adminKeys(newAdministrationPages(descriptor.getAdministrationPages()));
        List<String> urlPrefixes = descriptor.getWebapps().stream().map(w -> "/" + w.name() + "/").toList();
        if (keys.isEmpty() && urlPrefixes.isEmpty()) {
            return;
        }
        Object provider = guiceInstance(UI_BUNDLE, "com.polarion.alm.administration.web.server.AdministrationPageExtenderProvider");
        List<Object> kept = new ArrayList<>();
        List<String> removed = new ArrayList<>();
        for (Object extender : currentAdministrationPages(provider)) {
            Object pageUrl = Reflect.getField(extender, "pageUrl");
            boolean intoRemovedWebapp = pageUrl instanceof String url && urlPrefixes.stream().anyMatch(url::startsWith);
            if (keys.contains(adminKey(extender)) || intoRemovedWebapp) {
                removed.add(adminKey(extender));
            } else {
                kept.add(extender);
            }
        }
        if (!removed.isEmpty()) {
            Reflect.call(provider, "setAdministrationPageExtenders", new LinkedHashSet<>(kept));
            syncAdministrationPagesConfiguration(kept);
            log.add("administration pages: removed " + removed);
        }
    }

    private void addAdministrationPages(@NotNull List<Map<String, String>> pages) {
        if (pages.isEmpty()) {
            return;
        }
        Object provider = guiceInstance(UI_BUNDLE, "com.polarion.alm.administration.web.server.AdministrationPageExtenderProvider");
        List<Object> added = newAdministrationPages(pages);
        Set<String> newKeys = adminKeys(added);
        List<Object> result = new ArrayList<>();
        for (Object extender : currentAdministrationPages(provider)) {
            if (!newKeys.contains(adminKey(extender))) {
                result.add(extender);
            }
        }
        result.addAll(added);
        Reflect.call(provider, "setAdministrationPageExtenders", new LinkedHashSet<>(result));
        syncAdministrationPagesConfiguration(result);
        log.add("administration pages: added " + newKeys);
    }

    /**
     * Mirrors the menu into the HiveMind configuration point it was copied from at startup. admin-menu-organizer
     * reads its declared order from there, and refuses or drops entries the registry does not know.
     * The provider holds the same instances as the registry, so entries are compared by identity:
     * known entries keep their declared position, new ones go to the end.
     */
    private void syncAdministrationPagesConfiguration(@NotNull List<Object> menu) {
        Object registry = Reflect.call(hiveMindPlatform(), "getRegistry");
        Object infrastructure = Reflect.getField(registry, "_infrastructure");
        Object point = castMap(Reflect.getField(infrastructure, "_configurationPoints")).get(ExtensionDescriptor.ADMINISTRATION_PAGE_EXTENDERS);
        if (point == null) {
            log.add("WARNING HiveMind configuration " + ExtensionDescriptor.ADMINISTRATION_PAGE_EXTENDERS + " not found, not synchronized");
            return;
        }
        syncElements(point, menu);
    }

    /**
     * {@code getElements()} builds the elements lazily: until something reads them, it returns a proxy and
     * {@code _elements} stays {@code null}. Copying the proxy builds them. Holders of that proxy get the new list too.
     */
    static void syncElements(@NotNull Object point, @NotNull List<Object> menu) {
        List<?> elements = (List<?>) Reflect.call(point, "getElements");
        List<?> declared = new ArrayList<>(elements);

        Set<Object> inMenu = Collections.newSetFromMap(new IdentityHashMap<>());
        inMenu.addAll(menu);
        Set<Object> inDeclared = Collections.newSetFromMap(new IdentityHashMap<>());
        inDeclared.addAll(declared);

        List<Object> next = new ArrayList<>();
        declared.stream().filter(inMenu::contains).forEach(next::add);
        menu.stream().filter(e -> !inDeclared.contains(e)).forEach(next::add);
        List<Object> unmodifiable = Collections.unmodifiableList(next);

        Reflect.setField(point, "_elements", unmodifiable);
        if (Reflect.hasField(elements, "_inner")) {
            Reflect.setField(elements, "_inner", unmodifiable);
        }
    }

    @NotNull
    @SuppressWarnings("unchecked")
    private static List<Object> currentAdministrationPages(@NotNull Object provider) {
        return new ArrayList<>((List<Object>) Reflect.getField(provider, "extenders"));
    }

    /**
     * Keys come from Polarion's own getters, which derive a missing id from the name and a missing parent node id
     * from the parent node name.
     */
    @NotNull
    private static Set<String> adminKeys(@NotNull List<Object> extenders) {
        Set<String> keys = new LinkedHashSet<>();
        for (Object extender : extenders) {
            keys.add(adminKey(extender));
        }
        return keys;
    }

    @NotNull
    private static List<Object> newAdministrationPages(@NotNull List<Map<String, String>> pages) {
        return pages.stream().map(ContributionInjector::newAdministrationPage).toList();
    }

    @NotNull
    private static Object newAdministrationPage(@NotNull Map<String, String> attributes) {
        Class<?> extenderClass = Reflect.loadClass(UI_BUNDLE, "com.polarion.alm.administration.web.server.AdministrationPageExtender");
        Object extender = Reflect.newInstance(extenderClass);
        attributes.forEach((name, value) -> setBeanProperty(extender, name, value));
        return extender;
    }

    @NotNull
    private static String adminKey(@NotNull Object extender) {
        return Reflect.call(extender, "getParentNodeId") + "/" + Reflect.call(extender, "getId");
    }

    private static void setBeanProperty(@NotNull Object bean, @NotNull String name, @NotNull String value) {
        String setter = "set" + Character.toUpperCase(name.charAt(0)) + name.substring(1);
        if (name.endsWith("Scope")) {
            Reflect.call(bean, setter, Boolean.parseBoolean(value));
        } else {
            Reflect.call(bean, setter, value);
        }
    }

    // --- rich page widgets: live map of the richPageWidgetContribution service ---

    // Requests read the widget map at the same time, so it is replaced by a changed copy, never changed in place.

    private void removeWidgets(@NotNull Set<String> ids, @Nullable ClassLoader oldClassLoader) {
        Object registered = Reflect.call(widgetService(), "getRegisteredWidgets");
        LinkedHashMap<String, Object> widgets = new LinkedHashMap<>(castMap(Reflect.getField(registered, "map")));
        List<String> removed = new ArrayList<>();
        widgets.entrySet().removeIf(e -> {
            boolean stale = ids.contains(e.getKey()) || loadedBy(e.getValue(), oldClassLoader);
            if (stale) {
                removed.add(e.getKey());
            }
            return stale;
        });
        if (!removed.isEmpty()) {
            Reflect.setField(registered, "map", widgets);
            log.add("widgets: removed " + removed);
        }
    }

    private void addWidgets(@NotNull Map<String, String> widgets, @NotNull Bundle bundle) {
        if (widgets.isEmpty()) {
            return;
        }
        Object registered = Reflect.call(widgetService(), "getRegisteredWidgets");
        LinkedHashMap<String, Object> next = new LinkedHashMap<>(castMap(Reflect.getField(registered, "map")));
        next.putAll(instantiateValues(widgets, bundle));
        Reflect.setField(registered, "map", next);
        log.add("widgets: added " + widgets.keySet());
    }

    @NotNull
    private static Object widgetService() {
        Class<?> type = Reflect.loadClass(UI_BUNDLE, "com.polarion.alm.server.rp.RichPageWidgetContribution");
        return PlatformContext.getPlatform().lookupService(type);
    }

    // --- velocity context of rich pages and wiki rendering context (Guice singletons) ---

    private void replaceVelocityContext(@NotNull Map<String, String> oldValues, @Nullable ClassLoader oldClassLoader, @NotNull Map<String, Object> add) {
        Object provider = guiceInstance(UI_BUNDLE, "com.polarion.alm.shared.api.model.rp.internal.RichPageVelocityContextProviderImpl");
        Map<String, Object> current = castMap(Reflect.call(provider, "getRichPageVelocityContextMap"));
        Map<String, Object> next = replace(current, oldValues, oldClassLoader, add);
        if (next != null) {
            Reflect.call(provider, "setRichPageVelocityContextMap", next);
            log.add("rich page velocity context: now " + next.keySet().size() + " entries, changed " + changedKeys(current, next));
        }
    }

    private void replaceRenderingContext(@NotNull Map<String, String> oldValues, @Nullable ClassLoader oldClassLoader, @NotNull Map<String, Object> add) {
        Object wikiService = guiceInstance(WIKI_BUNDLE, "com.polarion.alm.wiki.internal.WikiService");
        Map<String, Object> current = castMap(Reflect.call(wikiService, "getWikiRenderingContextMap"));
        Map<String, Object> next = replace(current, oldValues, oldClassLoader, add);
        if (next != null) {
            Reflect.call(wikiService, "setWikiRenderingContextMap", next);
            log.add("wiki rendering context: now " + next.keySet().size() + " entries, changed " + changedKeys(current, next));
        }
    }

    /**
     * Removes the {@code instance:} keys of the old descriptor and other objects of the old class loader, then adds
     * the new entries. Other keys of the old descriptor stay: {@link #add} cannot create them again.
     *
     * @param oldValues the context items of the old descriptor, key to value
     * @return the new map, or {@code null} when nothing changes
     */
    @Nullable
    static Map<String, Object> replace(@NotNull Map<String, Object> current, @NotNull Map<String, String> oldValues,
                                       @Nullable ClassLoader oldClassLoader, @NotNull Map<String, Object> add) {
        Set<String> removeKeys = instanceKeys(oldValues);
        Map<String, Object> next = new HashMap<>(current);
        boolean changed = next.keySet().removeIf(k -> removeKeys.contains(k)
                || (!oldValues.containsKey(k) && loadedBy(current.get(k), oldClassLoader)));
        if (!add.isEmpty()) {
            next.putAll(add);
            changed = true;
        }
        return changed ? next : null;
    }

    @NotNull
    private static Set<String> changedKeys(@NotNull Map<String, Object> before, @NotNull Map<String, Object> after) {
        Set<String> keys = new LinkedHashSet<>();
        before.forEach((k, v) -> {
            if (after.get(k) != v) {
                keys.add(k);
            }
        });
        after.forEach((k, v) -> {
            if (before.get(k) != v) {
                keys.add(k);
            }
        });
        return keys;
    }

    // --- navigation extenders: NavigationTopicProvider (Guice singleton) ---

    private void removeNavigationExtenders(@Nullable ClassLoader oldClassLoader) {
        if (oldClassLoader == null) {
            return;
        }
        Object provider = guiceInstance(UI_BUNDLE, "com.polarion.alm.portal.web.server.NavigationTopicProvider");
        // Requests copy this map at the same time, so it is replaced by a changed copy, never changed in place.
        Map<String, Object> extenders = new LinkedHashMap<>(castMap(Reflect.getField(provider, "extenders")));
        List<String> removed = new ArrayList<>();
        extenders.entrySet().removeIf(e -> {
            // Extenders contributed with translator="service" are HiveMind proxies of a generated class.
            boolean stale = loadedBy(Reflect.unwrapHiveMindProxy(e.getValue()), oldClassLoader);
            if (stale) {
                removed.add(e.getKey());
            }
            return stale;
        });
        if (!removed.isEmpty()) {
            Reflect.setField(provider, "extenders", extenders);
            log.add("navigation extenders: removed " + removed);
        }
    }

    private void addNavigationExtenders(@NotNull List<String> classNames, @NotNull Bundle bundle) {
        if (classNames.isEmpty()) {
            return;
        }
        Object provider = guiceInstance(UI_BUNDLE, "com.polarion.alm.portal.web.server.NavigationTopicProvider");
        // Same key as NavigationTopicProvider.setExtenders, which changes the map in place.
        Map<String, Object> extenders = new LinkedHashMap<>(castMap(Reflect.getField(provider, "extenders")));
        for (String className : classNames) {
            Object extender = Reflect.newInstance(loadClass(bundle, className));
            extenders.put((String) Reflect.call(extender, "getId"), extender);
        }
        Reflect.setField(provider, "extenders", extenders);
        log.add("navigation extenders: added " + classNames);
    }

    // --- workflow contributions: ContributionsManager creates a new instance per call ---

    /**
     * Remembers the holders whose class the old revision loaded: functions, conditions, validators and signature
     * policies alike. They keep working with the old class until {@link #add} or {@link #finish} handles them.
     */
    void collectWorkflowHolders(@NotNull String symbolicName, @Nullable ClassLoader oldClassLoader) {
        if (oldClassLoader == null) {
            return;
        }
        WorkflowContributions contributions = workflowContributions();
        if (contributions == null) {
            return;
        }
        Set<Object> holders = contributions.holders(c -> c.getClassLoader() == oldClassLoader);
        if (!holders.isEmpty()) {
            PendingWorkflowHolders.add(symbolicName, holders);
        }
    }

    /**
     * Points the holders of the old revision to the same class in the new one. A holder whose class is gone is removed.
     * <p>
     * Workflow functions are removed too: the descriptor declares them in full, so {@link #addWorkflowFunctions}
     * creates them again with the new parameters, and a function the new revision dropped stays gone. Conditions,
     * validators and signature policies have no descriptor here, so they keep their holder.
     */
    void repointWorkflowHolders(@NotNull Bundle bundle) {
        Set<Object> holders = PendingWorkflowHolders.take(bundle.getSymbolicName());
        if (holders == null) {
            return;
        }
        WorkflowContributions contributions = workflowContributions();
        if (contributions == null) {
            return;
        }
        Set<Object> gone = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<String> repointed = new LinkedHashSet<>();
        for (Object holder : holders) {
            if (contributions.isFunction(holder)) {
                gone.add(holder);
                continue;
            }
            String className = ((Class<?>) Reflect.call(holder, "getClazz")).getName();
            try {
                Reflect.call(holder, "setClazz", bundle.loadClass(className));
                repointed.add((String) Reflect.call(holder, "getName"));
            } catch (ClassNotFoundException e) {
                gone.add(holder);
            }
        }
        if (!repointed.isEmpty()) {
            log.add("workflow contributions: class replaced " + repointed);
        }
        if (!gone.isEmpty()) {
            log.add("workflow contributions: removed " + contributions.remove(gone));
        }
    }

    /**
     * {@code getFunctions} returns a copy, so changes go to the internal maps of the real ContributionsManager.
     *
     * @return {@code null} when the manager is not the expected class
     */
    @Nullable
    private WorkflowContributions workflowContributions() {
        ITrackerService trackerService = PlatformContext.getPlatform().lookupService(ITrackerService.class);
        Object manager = Reflect.unwrapHiveMindProxy(trackerService.getWorkflowManager().getContributionsManager());
        if (!manager.getClass().getName().endsWith(".ContributionsManager")) {
            log.add("WARNING workflow contributions not changed: unexpected manager " + manager.getClass().getName());
            return null;
        }
        return new WorkflowContributions(manager);
    }

    private void addWorkflowFunctions(@NotNull List<ExtensionDescriptor.WorkflowFunction> functions, @NotNull Bundle bundle) {
        if (functions.isEmpty()) {
            return;
        }
        ITrackerService trackerService = PlatformContext.getPlatform().lookupService(ITrackerService.class);
        IContributionsManager manager = trackerService.getWorkflowManager().getContributionsManager();
        Class<?> holderClass = Reflect.loadClass(TRACKER_BUNDLE, "com.polarion.alm.tracker.ipi.workflow.ContributionHolder");
        Class<?> parameterClass = Reflect.loadClass(TRACKER_BUNDLE, "com.polarion.alm.tracker.ipi.workflow.Parameter");

        for (ExtensionDescriptor.WorkflowFunction function : functions) {
            Class<?> functionClass = loadClass(bundle, function.className());
            String prototype = function.prototype() != null ? function.prototype() : "WorkItem";
            IContribution existing = manager.getFunctions(prototype).get(function.name());
            if (existing != null) {
                Reflect.call(existing, "setClazz", functionClass);
                log.add("workflow function '" + function.name() + "': class replaced");
                continue;
            }
            Object holder = Reflect.newInstance(holderClass);
            Reflect.call(holder, "setName", function.name());
            Reflect.call(holder, "setClazz", functionClass);
            Reflect.call(holder, "setHidden", function.hidden());
            if (function.prototype() != null) {
                Reflect.call(holder, "setPrototype", function.prototype());
            }
            if (function.description() != null) {
                Reflect.call(holder, "setDescription", function.description());
            }
            for (ExtensionDescriptor.WorkflowParameter parameter : function.parameters()) {
                Object p = Reflect.newInstance(parameterClass);
                Reflect.call(p, "setName", parameter.name());
                Reflect.call(p, "setId", parameter.id());
                if (parameter.description() != null) {
                    Reflect.call(p, "setDescription", parameter.description());
                }
                Reflect.call(holder, "addParameter", p);
            }
            Map<String, Object> toAdd = new HashMap<>();
            toAdd.put(function.name(), holder);
            Reflect.call(manager, "addFunctions", toAdd);
            log.add("workflow function '" + function.name() + "': added");
        }
    }

    // --- helpers ---

    /**
     * The platform that carries the HiveMind registry. Up to Polarion 2606 that is the platform itself.
     * Since Polarion 2612 the platform is {@code GuicePlatform}, which holds the HiveMind platform behind it.
     */
    @NotNull
    static Object hiveMindPlatform() {
        Object platform = PlatformContext.getPlatform();
        if (!GUICE_PLATFORM.equals(platform.getClass().getName())) {
            return platform;
        }
        return Reflect.callStatic(platform.getClass(), "getHiveMindPlatform");
    }

    @NotNull
    private static Object guiceInstance(@NotNull String bundleSymbolicName, @NotNull String className) {
        Class<?> guicePlatform = Reflect.loadClass(GUICE_BUNDLE, GUICE_PLATFORM);
        Object injector = Reflect.callStatic(guicePlatform, "getGlobalInjector");
        // Every consumer used here is bound in(Singleton.class), so this returns the live instance, not a new one.
        return Reflect.call(injector, "getInstance", Reflect.loadClass(bundleSymbolicName, className));
    }

    @NotNull
    private Map<String, Object> instantiateValues(@NotNull Map<String, String> values, @NotNull Bundle bundle) {
        Map<String, Object> result = new HashMap<>();
        values.forEach((key, value) -> {
            if (value.startsWith(INSTANCE_PREFIX)) {
                result.put(key, Reflect.newInstance(loadClass(bundle, value.substring(INSTANCE_PREFIX.length()))));
            } else {
                log.add("WARNING: '" + key + "' = '" + value + "' skipped, only instance: values are supported");
            }
        });
        return result;
    }

    @NotNull
    private static Set<String> instanceKeys(@NotNull Map<String, String> values) {
        Set<String> keys = new LinkedHashSet<>();
        values.forEach((key, value) -> {
            if (value.startsWith(INSTANCE_PREFIX)) {
                keys.add(key);
            }
        });
        return keys;
    }

    @NotNull
    private static Class<?> loadClass(@NotNull Bundle bundle, @NotNull String className) {
        try {
            return bundle.loadClass(className);
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException("Class " + className + " not found in " + bundle.getSymbolicName(), e);
        }
    }

    private static boolean loadedBy(@Nullable Object value, @Nullable ClassLoader classLoader) {
        return value != null && classLoader != null && value.getClass().getClassLoader() == classLoader;
    }

    @NotNull
    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(@Nullable Object map) {
        return map != null ? (Map<String, Object>) map : Map.of();
    }
}
