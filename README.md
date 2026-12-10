# LiteBox

[![CI](https://github.com/arthur-morgan141/litebox/actions/workflows/ci.yml/badge.svg)](https://github.com/arthur-morgan141/litebox/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)
![Android API](https://img.shields.io/badge/Android-API%2032%20--%2036-green.svg)
![Rust](https://img.shields.io/badge/Rust-1.100.1-orange.svg)

**LiteBox** (`io.github.arthur_morgan141.litebox`) is an isolated, privacy-focused Android Lite-App browser built with a **Hybrid Kotlin + Jetpack Compose + Rust (UniFFI)** architecture. It turns web apps into standalone sandboxed Lite Apps running across 22 isolated WebView processes with zero telemetry, zero analytics, and zero proprietary services.

## Key Features

- **22 Isolated WebView Processes**: Main profile (`BrowserActivity`), ephemeral `:incognito` (`IncognitoActivity`), and 20 color-named `:sandbox.<color>` processes — each with isolated WebView data directories and a strict `:phoenix` process guard.
- **Rust-Powered Core Engines (`litebox-core`)**:
  - **Content Blocker & PSL**: Host and eTLD+1 matching backed by Mozilla's Public Suffix List and hosts lists (e.g. StevenBlack, Peter Lowe, URLHaus).
  - **Tracking & Redirect Stripper**: Strips 88 known tracking query parameters and unwraps redirect wrappers.
  - **Reader Mode & Web Manifest Parser**: DOM pre-cleaning, readability scoring, 275 WPM reading-time calculation, and themeable reader palettes.
  - **Syndication Feeds & Web Monitors**: RSS/Atom parsing and CSS-selector DOM extraction via `scraper` with bounded Levenshtein deduplication.
  - **UserScripts Engine**: Bundled library (6 `@grant none` scripts), custom catalog support, in-app editor with live Rust header/compatibility checks, local SAF import, and `ACTION_VIEW` `content://` intake.
  - **Encrypted `.litebox` Backup & Restore**: Portable ZIP bundles and optional `LBENC1\0\0` containers encrypted with Argon2id + AES-256-GCM, supporting batch backup/restore and interactive conflict resolution (`SKIP` / `OVERWRITE` / `IMPORT_AS_COPY`).
- **Android 15/16 Ready**: 16 KB ELF page-size alignment (`-Wl,-z,max-page-size=16384`) across `arm64-v8a`, `armeabi-v7a`, and `x86_64`, plus `EdgeToEdge` / predictive back support.
- **Independent & Zero-Telemetry**: WebView metrics opt-out, Safe Browsing toggle, HTTPS-by-default (`usesCleartextTraffic="false"` except `localhost`/`127.0.0.1`), and zero commercial billing or crash-reporting SDKs.

## Project Structure

```text
litebox/
├── app/                   # Android entrypoint, Activities, routing, WorkManager workers, assets
├── core/
│   ├── model/             # Domain models, contracts, validators
│   ├── ui/                # Material 3 theme, shared Compose components, icons
│   ├── database/          # SQLDelight schemas & repositories (litebox.db, prefs.db, content-blocker.db)
│   ├── prefs/             # Typed preferences & bounded TLS SPKI override store
│   ├── network/           # OkHttp client & 3-tier cached text fetcher
│   ├── rustbridge/        # UniFFI/JNA Kotlin facade & Gradle cargo-ndk/16 KB tasks
│   └── webview/           # Hardened CoreWebView, navigation policy, JS bridges, UserScripts store
├── feature/
│   ├── admin/             # 15-route Admin Compose UI, Lite Apps, Settings, UserScripts, Backup/Restore
│   ├── browser/           # WebView browser UI & Reader Mode screen
│   └── shortcuts/         # Share target router & desktop shortcut/widget configurator
├── rust/
│   ├── litebox-core/      # Rust library exposed via UniFFI (backup, blocker, feeds, readability, tracking, userscript, utils)
│   └── uniffi-bindgen/    # Host UniFFI Kotlin binding generator
└── docs/                  # Architecture, build, and security documentation
```

## Documentation

- [Architecture Overview](docs/architecture.md)
- [Building from Source](docs/building.md)
- [Security Model](docs/security-model.md)
- [Contributing Guide](CONTRIBUTING.md)
- [Security Policy](SECURITY.md)

## Quick Build

Prerequisites: **JDK 21** (targeting JVM 17 bytecode), **Android SDK 36**, **NDK `28.2.13676358`**, **Rust `1.100.1`** (automatically selected by `rust/rust-toolchain.toml`), and **`cargo-ndk`**.

```bash
# 1. Verify Rust core & unit tests
cd rust
cargo fmt --check
cargo clippy --workspace --all-targets -- -D warnings
cargo test --workspace
cd ..

# 2. Verify 16 KB ELF alignment, run all Android unit tests, and assemble debug APK
./gradlew :core:rustbridge:verify16KbAlignment testDebugUnitTest :app:assembleDebug
```

See [docs/building.md](docs/building.md) for full environment setup, release signing (`LITEBOX_KEYSTORE_*` or `keystore.properties`), and APK verification commands.

## License

LiteBox is distributed under the **MIT License** — see [LICENSE](LICENSE) and [THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md).
