# Third-Party Licenses & Attributions

LiteBox is licensed under the [MIT License](LICENSE). It incorporates or links against open-source software and public data listed below.

## Bundled Data & Filter List References

| Component / Asset | Source | License |
|---|---|---|
| Public Suffix List (`app/src/main/assets/public_suffix_list.dat`) | [publicsuffix.org](https://publicsuffix.org/) | Mozilla Public License 2.0 (MPL-2.0) |
| StevenBlack Unified Hosts (referenced in `app/src/main/assets/content-blockers.json`) | [github.com/StevenBlack/hosts](https://github.com/StevenBlack/hosts) | MIT |
| Peter Lowe's Ad & Tracking Server List (referenced in `app/src/main/assets/content-blockers.json`) | [pgl.yoyo.org/adservers/](https://pgl.yoyo.org/adservers/) | Permissive / attribution |
| URLHaus Malware Domains (referenced in `app/src/main/assets/content-blockers.json`) | [urlhaus.abuse.ch](https://urlhaus.abuse.ch/) | CC0 1.0 |

## Android & JVM Dependencies

Versions are pinned in [`gradle/libs.versions.toml`](gradle/libs.versions.toml).

| Library | License |
|---|---|
| AndroidX (`core-ktx`, `core-splashscreen`, `activity-compose`, `appcompat`, `constraintlayout`, `drawerlayout`, `swiperefreshlayout`, `lifecycle-*`, `navigation-compose`, `sqlite-framework`, `work-runtime-ktx`, `startup-runtime`, `profileinstaller`, `webkit`, `graphics-path`, `graphics-shapes`, `palette-ktx`, `documentfile`, `exifinterface`, `window`) | Apache License 2.0 |
| Jetpack Compose & Material 3 | Apache License 2.0 |
| Kotlin Standard Library, `kotlinx-coroutines`, `kotlinx-serialization-json` | Apache License 2.0 |
| SQLDelight (`android-driver`, `sqlite-driver`, `coroutines-extensions`) | Apache License 2.0 |
| OkHttp & Okio | Apache License 2.0 |
| Coil 3 (`coil-compose`, `coil-network-okhttp`) | Apache License 2.0 |
| AndroidSVG | Apache License 2.0 |
| ProcessPhoenix | Apache License 2.0 |
| Java Native Access (JNA) | Apache License 2.0 OR LGPL-2.1-or-later |
| JUnit 4 (test-only) | Eclipse Public License 1.0 |

## Rust Core Dependencies

Versions are pinned in [`rust/Cargo.lock`](rust/Cargo.lock).

| Crate | Version | License |
|---|---|---|
| `uniffi` / `uniffi_bindgen` | 0.33.0 | Mozilla Public License 2.0 (MPL-2.0) |
| `scraper` | 0.29.0 | ISC |
| `feed-rs` | 3.1.0 | MIT |
| `zip` | 9.9.0 | MIT |
| `aes-gcm` | 0.11.1 | MIT OR Apache-2.0 |
| `argon2` | 0.6.0 | MIT OR Apache-2.0 |
| `md-5` | 0.11.0 | MIT OR Apache-2.0 |
| `rand` | 0.10.4 | MIT OR Apache-2.0 |
| `regex` | 1.13.2 | MIT OR Apache-2.0 |
| `serde` | 1.0.229 | MIT OR Apache-2.0 |
| `serde_json` | 1.0.157 | MIT OR Apache-2.0 |
| `sha2` | 0.11.3 | MIT OR Apache-2.0 |
| `thiserror` | 2.0.21 | MIT OR Apache-2.0 |
| `url` | 2.5.9 | MIT OR Apache-2.0 |
