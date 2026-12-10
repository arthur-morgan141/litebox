## Summary

- What does this PR change and why?

## Affected Modules

- [ ] `:app`
- [ ] `:core:*`
- [ ] `:feature:*`
- [ ] `rust/litebox-core` / `uniffi-bindgen`
- [ ] Documentation / CI

## Verification Checklist

- [ ] `cd rust && cargo fmt --check`
- [ ] `cd rust && cargo clippy --workspace --all-targets -- -D warnings`
- [ ] `cd rust && cargo test --workspace`
- [ ] `./gradlew :core:rustbridge:verify16KbAlignment`
- [ ] `./gradlew testDebugUnitTest`
- [ ] `./gradlew :app:assembleDebug :app:assembleRelease`
- [ ] Zero telemetry, Play Billing, GMS, Firebase, or heavy JVM HTML/XML parser dependencies added
