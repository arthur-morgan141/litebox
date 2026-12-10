# LiteBox Security Model

## Transport & Network Security

- **HTTPS by Default**: `app/src/main/AndroidManifest.xml` sets `android:usesCleartextTraffic="false"`. `app/src/main/res/xml/network_security_config.xml` restricts trust anchors to system CAs and allows cleartext HTTP solely for loopback (`localhost` and `127.0.0.1`) local testing.
- **Zero Telemetry in WebView**: `android.webkit.WebView.MetricsOptOut` is `true` and `android.webkit.WebView.EnableSafeBrowsing` is `true`.
- **SPKI-Scoped TLS Overrides**: Certificate error bypasses are never wildcarded by trust-all handlers. `SslErrorPolicy` and `SslOverrideStore` key temporary/persisted exceptions strictly by normalized `(host, spkiSha256Hex)`, and `IncognitoActivity` retains overrides only in memory (`InMemorySslOverrideRepository`) until exit.

## WebView & Intent Hardening

- **Multi-Process Boundary**: Lite Apps assigned to distinct sandboxes run in separate Android OS processes with isolated WebView storage suffixes (`:incognito`, `:sandbox.red`..`:sandbox.tangerine`).
- **Intent Sanitization (`ExternalIntentSanitizer`)**: External `intent://` or custom-scheme URIs are stripped of explicit `ComponentName`, selectors, `ClipData`, URI permission grant flags (`FLAG_GRANT_READ_URI_PERMISSION`, etc.), and internal package extras (`com.litebox.*`, `io.github.arthur_morgan141.litebox.*`, `androidx.*`, `android.support.*`) before external launch; fallback redirects allow only validated `http://` / `https://` URLs.
- **Minimal `@JavascriptInterface` Surface**: Only three narrow interfaces are exposed on `CoreWebView`: `"blobdownloader"`, `"printing"`, and `"pageSrc"`.
- **Restricted UserScripts**: `rust/litebox-core/src/userscript.rs` validates all UserScripts, rejecting any `@require` external code fetches or privileged `@grant` permissions beyond `@grant none`, and enforces a `1 MiB` UTF-8 size budget (`UserScriptDiskStore.MAX_USERSCRIPT_BYTES`).

## `.litebox` Backup & Encryption Format

`rust/litebox-core/src/backup.rs` enforces both cryptographic and parser-level limits:

- **Hard Resource Bounds**: Maximum **64 ZIP entries** (`HARD_MAX_ENTRIES = 64`), maximum **16 MiB uncompressed payload** (`HARD_MAX_UNCOMPRESSED_BYTES = 16 * 1024 * 1024`), and explicit rejection of path-traversal entry names (`..`, leading `/`, `\`, null bytes).
- **Encrypted Container (`LBENC1\0\0`)**:
  - **Header**: 8-byte magic `LBENC1\0\0` || 16-byte random CSPRNG salt (`SysRng`) || 12-byte random nonce (`36` bytes total, authenticated as AAD over magic + salt).
  - **Key Derivation**: **Argon2id** (`m = 19,456 KiB` / 19 MiB, `t = 2` iterations, `p = 1` lane, 32-byte key).
  - **Authenticated Encryption**: **AES-256-GCM** with 16-byte authentication tag and `AAD = magic || salt`.
  - Passphrase buffers handled in `BackupRestoreViewModel` are defensively copied for worker threads and zeroed in `finally` blocks after FFI calls complete.

## Panic-Free FFI Boundary

`rust/litebox-core` maps validation, crypto, and parsing errors cleanly into `LiteBoxCoreError` across UniFFI (`[profile.release]` uses `panic = "abort"` only for truly unrecoverable aborts) and blocks any initialization from `:phoenix` via `ProcessGuard.requireNonPhoenix`.
