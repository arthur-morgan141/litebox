# LiteBox Architecture

LiteBox separates UI, storage, and WebView lifecycle orchestration in **Kotlin** from CPU-intensive parsing, filtering, and cryptography in a shared **Rust** library (`litebox-core`) bridged through **UniFFI** + **JNA**.

## Gradle Module Graph

The workspace contains **11 Gradle modules**:

```text
:app
├── :feature:browser ──▶ :core:webview, :core:ui, :core:model
├── :feature:admin   ──▶ :core:database, :core:prefs, :core:network, :core:rustbridge, :core:webview, :core:ui, :core:model
├── :feature:shortcuts ▶ :core:ui, :core:model, :core:rustbridge
├── :core:webview    ──▶ :core:rustbridge, :core:database, :core:prefs, :core:model
├── :core:network    ──▶ :core:rustbridge, :core:model
├── :core:database   ──▶ :core:model
├── :core:prefs
├── :core:ui         ──▶ :core:model
├── :core:rustbridge
└── :core:model
```

Key technology versions (pinned in `gradle/libs.versions.toml`):
- **Android**: `compileSdk = 36`, `targetSdk = 36`, `minSdk = 32`, AGP `8.9.1`, JDK 17 target bytecode
- **Kotlin & Compose**: Kotlin `2.0.21`, Coroutines `1.9.0`, `kotlinx-serialization-json` `1.7.3`, Jetpack Compose BOM `2024.12.01`, Material 3 `1.3.1`, Navigation Compose `2.8.5`
- **Rust & FFI**: Rust `1.100.1`, UniFFI `0.33.0`, JNA `5.17.0`

## Multi-Process WebView Isolation

`AndroidManifest.xml` declares **22 isolated browser Activity modes** managed by `SandboxActivityMapper`:

- **`BrowserActivity`** (`:main`): Default Lite-App profile.
- **`IncognitoActivity`** (`:incognito`): Ephemeral session with in-memory TLS overrides and cleanup on exit (`IncognitoDataCleaner`).
- **`BrowserActivityRed` .. `BrowserActivityTangerine`** (20 `:sandbox.<color>` processes): Each sandbox assigns a distinct `WebView.setDataDirectorySuffix(...)` so cookies, IndexedDB, LocalStorage, and caches remain isolated per container.
- **`WebActivity` / `ShareActivity` / `WidgetConfigActivity`**: Headless/translucent entrypoint Activities in `:main` that clean incoming URLs, resolve matching Lite Apps, and route into the assigned process task.
- **`AdminActivity`**: Single-instance Jetpack Compose admin shell hosting **15 `AdminRoute` destinations** (`Home`, `CreateLiteApp`, `LiteAppsLibrary`, `MainSettings`, `LiteAppsSettings`, `SandboxSettings`, `PrivacySettings`, `ContentBlockerSettings`, `TagsSettings`, `UserScriptsSettings`, `TextFileEditor`, `UserScriptLibrary`, `AboutSettings`, `Debug`, `MaterialYouColors`).

### `:phoenix` Process Guard

`ProcessPhoenix` spawns a transient `:phoenix` helper process during app restarts. `WorkScheduler.shouldSchedulePeriodicWork` and `ProcessGuard.requireNonPhoenix` ensure that `:phoenix` never loads `liblitebox_core.so`, schedules `WorkManager` jobs (`WorkManagerInitializer` is disabled via `androidx.startup` manifest merger rules), or touches SQLite databases.

## Data Persistence Layer (`:core:database` & `:core:prefs`)

LiteBox uses **SQLDelight 2.0.2** across three dedicated SQLite databases:

1. `LiteBoxDatabase` (`litebox.db`) — Lite Apps, endpoints, tags, feeds/monitors, and script attachments.
2. `PrefsDatabase` (`prefs.db`) — Typed runtime settings and bounded `(host, spkiSha256)` TLS override entries (`SslOverrideStore`).
3. `ContentBlockerDatabase` (`content-blocker.db`) — Content blocker host sources and rules.

## Rust Core (`rust/litebox-core`)

`litebox-core` (`0.1.0`) is compiled for `arm64-v8a`, `armeabi-v7a`, and `x86_64` via `cargo-ndk` (Android API level 32) with `-C link-arg=-Wl,-z,max-page-size=16384` in `rust/.cargo/config.toml` so every ELF `LOAD` segment satisfies Android 15/16 **16 KB page-size alignment**:

| Module | Responsibility |
|---|---|
| `blocker` | Parses Mozilla & binary Public Suffix Lists and host files into a process-shared `ContentBlockerEngine` |
| `tracking` | Removes 88 tracking query parameters and unwraps common redirect URLs |
| `readability` | DOM pre-cleaning, multi-pass readability scoring, 275 WPM estimation, Web App Manifest parsing |
| `feeds` | Parses RSS/Atom feeds (`feed-rs`) and CSS-selector DOM monitors (`scraper`) with bounded Levenshtein deduplication |
| `userscript` | Parses UserScript headers, validates `@grant none` + zero `@require` compatibility, evaluates `@match`/`@include`/`@exclude` |
| `backup` | Builds/extracts `.litebox` ZIP bundles with optional `LBENC1\0\0` Argon2id + AES-256-GCM encryption |
| `utils` | Omnibox normalization, first-URL extraction, filename sanitization, MD5/SHA-256 helpers, Client Hints UA resolution |
