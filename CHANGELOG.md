# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [1.0.0] - 2026-12-10

### Added
- 11-module Android architecture (`:app`, 7 `:core:*` modules, 3 `:feature:*` modules) targeting `minSdk = 32` / `targetSdk = 36` with Jetpack Compose and Material 3 UI.
- 22-process Android WebView isolation (`:main`, `:incognito`, and 20 named `:sandbox.<color>` profiles) with per-process WebView data directory suffixes and `:phoenix` process guard.
- Rust `litebox-core` shared library (`0.1.0`) exposed via UniFFI + JNA with 16 KB ELF `LOAD` alignment (`arm64-v8a`, `armeabi-v7a`, `x86_64`):
  - Content Blocker engine backed by Public Suffix List (`public_suffix_list.dat`) and hosts rules.
  - Tracking parameter stripper (88 parameters) and redirect URL unwrapper.
  - Reader Mode DOM extractor, readability scorer, reading-time estimator, and Web App Manifest parser.
  - RSS/Atom syndication feed parser and CSS-selector Web Monitor extractor with bounded Levenshtein deduplication.
  - UserScripts parser and `@match`/`@include`/`@exclude` matcher enforcing `@grant none` and zero `@require`.
  - `.litebox` ZIP backup/restore codec with optional `LBENC1\0\0` Argon2id + AES-256-GCM encryption and entry/size bounds.
- Complete 15-route `AdminActivity` interface for managing Lite Apps, 24 curated library recipes, 6 bundled UserScripts, custom catalogs, tags, content blockers, privacy controls, and batch/single `.litebox` export and restore.
- Share-target router (`ShareActivity`), desktop shortcut & widget picker (`WidgetConfigActivity`), Quick Settings tile to close all Lite Apps, and WorkManager background syncs.
