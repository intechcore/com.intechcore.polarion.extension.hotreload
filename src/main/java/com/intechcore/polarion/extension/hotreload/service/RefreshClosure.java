package com.intechcore.polarion.extension.hotreload.service;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.osgi.framework.Bundle;
import org.osgi.framework.namespace.PackageNamespace;
import org.osgi.framework.wiring.BundleRevision;
import org.osgi.framework.wiring.BundleRevisions;
import org.osgi.framework.wiring.BundleWire;
import org.osgi.framework.wiring.BundleWiring;
import org.osgi.framework.wiring.FrameworkWiring;
import org.osgi.resource.Namespace;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * The dependency closure of changed bundles, with the reason each bundle is in it.
 * <p>
 * A bundle depends statically when it requires a bundle of the closure through {@code Import-Package} or
 * {@code Require-Bundle}. A bundle with {@code DynamicImport-Package} gets a wire to every exporter of a package it
 * looks up, whether or not it finds the class. On Polarion 2612, {@code org.glassfish.jaxb.runtime} does so with
 * the exported root packages of several extensions. A refresh then reaches it and every platform bundle that requires it.
 */
final class RefreshClosure {

    private static final int SHOWN_NAMES = 3;
    private static final String IMPORTS_DYNAMICALLY = "imports dynamically ";

    private final Set<Bundle> staticBundles;
    private final Set<Bundle> dynamicBundles;
    private final Map<Bundle, String> reasons;

    private RefreshClosure(@NotNull Set<Bundle> staticBundles, @NotNull Set<Bundle> dynamicBundles, @NotNull Map<Bundle, String> reasons) {
        this.staticBundles = staticBundles;
        this.dynamicBundles = dynamicBundles;
        this.reasons = reasons;
    }

    @NotNull
    static RefreshClosure of(@NotNull FrameworkWiring frameworkWiring, @NotNull Collection<Bundle> changed) {
        if (changed.isEmpty()) {
            return new RefreshClosure(Set.of(), Set.of(), Map.of());
        }
        Collection<Bundle> closure = frameworkWiring.getDependencyClosure(changed);
        Set<Bundle> reached = new LinkedHashSet<>(changed);
        Map<Bundle, String> reasons = new LinkedHashMap<>();
        boolean grown = true;
        while (grown) {
            grown = false;
            for (Bundle bundle : closure) {
                if (!reached.contains(bundle)) {
                    String reason = staticReason(bundle, reached);
                    if (reason != null) {
                        reached.add(bundle);
                        reasons.put(bundle, reason);
                        grown = true;
                    }
                }
            }
        }
        Set<Bundle> staticBundles = new LinkedHashSet<>();
        Set<Bundle> dynamicBundles = new LinkedHashSet<>();
        for (Bundle bundle : closure) {
            if (reached.contains(bundle)) {
                staticBundles.add(bundle);
            } else {
                dynamicBundles.add(bundle);
                reasons.put(bundle, dynamicReason(bundle, reached));
            }
        }
        return new RefreshClosure(staticBundles, dynamicBundles, reasons);
    }

    /**
     * @return every bundle a refresh of the changed bundles reaches
     */
    @NotNull
    Set<Bundle> bundles() {
        Set<Bundle> all = new LinkedHashSet<>(staticBundles);
        all.addAll(dynamicBundles);
        return all;
    }

    /**
     * @return why a refresh must not run, or {@code null} when it reaches reloadable bundles only
     */
    @Nullable
    String blocker(@NotNull Predicate<Bundle> reloadable) {
        for (Bundle bundle : staticBundles) {
            if (!reloadable.test(bundle)) {
                return "Refresh would reach " + bundle.getSymbolicName() + ", which is not an extension bundle ("
                        + bundle.getSymbolicName() + " " + reasons.get(bundle) + ")";
            }
        }
        List<String> blocked = dynamicBundles.stream().filter(reloadable.negate()).map(Bundle::getSymbolicName).toList();
        if (blocked.isEmpty()) {
            return null;
        }
        String names = blocked.size() <= SHOWN_NAMES
                ? String.join(", ", blocked)
                : String.join(", ", blocked.subList(0, SHOWN_NAMES)) + " and " + (blocked.size() - SHOWN_NAMES) + " more";
        List<String> importers = dynamicBundles.stream()
                .filter(bundle -> reasons.get(bundle).startsWith(IMPORTS_DYNAMICALLY))
                .map(bundle -> bundle.getSymbolicName() + " " + reasons.get(bundle))
                .toList();
        return "Refresh would reach " + blocked.size() + " bundle(s) that are not extension bundles (" + names + ")"
                + (importers.isEmpty() ? "" : "; dynamic imports in the closure: " + String.join(", ", importers));
    }

    /**
     * A bundle without wiring information counts as a static dependent, as the framework closure says it depends.
     */
    @Nullable
    private static String staticReason(@NotNull Bundle bundle, @NotNull Set<Bundle> reached) {
        List<BundleWire> wires = requiredWires(bundle);
        if (wires == null) {
            return "depends on " + names(reached);
        }
        for (BundleWire wire : wires) {
            BundleWiring providerWiring = wire.getProviderWiring();
            if (providerWiring == null) {
                return "has a wire that changed meanwhile";
            }
            if (reached.contains(providerWiring.getBundle()) && !isDynamic(wire)) {
                return describe(wire, providerWiring.getBundle());
            }
        }
        return null;
    }

    @NotNull
    private static String dynamicReason(@NotNull Bundle bundle, @NotNull Set<Bundle> reached) {
        List<BundleWire> wires = requiredWires(bundle);
        if (wires != null) {
            for (BundleWire wire : wires) {
                BundleWiring providerWiring = wire.getProviderWiring();
                if (providerWiring != null && isDynamic(wire) && reached.contains(providerWiring.getBundle())) {
                    return describe(wire, providerWiring.getBundle());
                }
            }
        }
        return "requires a bundle that imports dynamically from them";
    }

    private static boolean isDynamic(@NotNull BundleWire wire) {
        return PackageNamespace.RESOLUTION_DYNAMIC.equals(wire.getRequirement().getDirectives().get(Namespace.REQUIREMENT_RESOLUTION_DIRECTIVE));
    }

    @NotNull
    private static String describe(@NotNull BundleWire wire, @NotNull Bundle providerBundle) {
        String provider = providerBundle.getSymbolicName();
        Object value = wire.getCapability().getAttributes().get(wire.getCapability().getNamespace());
        String what = BundleRevision.PACKAGE_NAMESPACE.equals(wire.getCapability().getNamespace())
                ? "package " + value + " of " + provider
                : provider;
        return (isDynamic(wire) ? IMPORTS_DYNAMICALLY : "requires ") + what;
    }

    /**
     * The wires of every revision in use, so the old revision of an updated bundle counts until the refresh.
     *
     * @return {@code null} when the bundle tells nothing about its wiring
     */
    @Nullable
    private static List<BundleWire> requiredWires(@NotNull Bundle bundle) {
        BundleRevisions revisions = bundle.adapt(BundleRevisions.class);
        if (revisions == null) {
            return null;
        }
        List<BundleWire> wires = new ArrayList<>();
        for (BundleRevision revision : revisions.getRevisions()) {
            BundleWiring wiring = revision.getWiring();
            if (wiring != null && wiring.isInUse()) {
                List<BundleWire> required = wiring.getRequiredWires(null);
                if (required != null) {
                    wires.addAll(required);
                }
            }
        }
        return wires;
    }

    @NotNull
    private static String names(@NotNull Collection<Bundle> bundles) {
        return bundles.stream().map(Bundle::getSymbolicName).toList().toString();
    }
}
