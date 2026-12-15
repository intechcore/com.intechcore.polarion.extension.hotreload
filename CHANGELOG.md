# Changelog

All notable changes to this project are documented here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and the project uses
[Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Fixed
- A rescan that changed administration pages failed on Polarion 2612 with a `NullPointerException`:
  HiveMind had not built the administration pages configuration yet.

## [1.0.1] - 2026-12-12

- Maintenance release: dependency and CI updates.

## [1.0.0] - 2026-12-08

### Changed
- **Breaking:** the extension requires Polarion 2612. It builds on
  `ch.sbb.polarion.extension.generic` 17.0.1. Polarion 2606 gets fixes in the 0.1.x releases.

### Fixed
- A rescan that changed administration pages failed on Polarion 2612: the extension did not find the
  HiveMind registry behind the Guice platform of Polarion 2612.

## [0.1.0] - 2026-11-26

### Added
- The extension skeleton: About, Disclaimer and REST API pages in the global Administration menu.
- Rescan of the extensions folder: installs, updates, replaces and uninstalls extension bundles without a restart.
- Refresh of web applications, administration pages, workflow functions, LiveReport widgets, Velocity contexts and navigation extenders.
- The Rescan Extensions page in the global Administration menu.
- The REST endpoints `GET /api/changes` and `POST /api/rescan` for global administrators with a personal access token.
