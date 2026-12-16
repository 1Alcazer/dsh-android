# Changelog

All notable changes to this project are documented here.

The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/).

## [0.3.0-rc.2] - 2026-12-16

Upgraded Android runtime engine to upstream **`@deepseek-ai/dsh@0.3.0-rc.2`** on Bionic ARM64 with lean optimizations and zero-root Shizuku/ADB integration.

### Changed & Optimized
- **Upstream `@deepseek-ai/dsh@0.3.0-rc.2`**: Updated all 4 Android Cordis suites (`github`, `cad3d`, `video`, `re`), `@deepseek-ai/dsh-util-file-operations` + `@deepseek-ai/dsh-exec-host` SELinux `link(2)`/`createIfAbsent` fallbacks, and `rish` wrapper fallback in `dsh-android-suites-common`.
- **Lean Runtime & Bionic Compiler Optimization**: Pruned `235.6 MiB` of desktop prebuilds, source maps, type definitions, and docs (`dsh-engine.tar.gz` reduced to `52 MiB`), and compiled native helpers (`libdsh_ctl.so`, `libdsh_android_host.so`, `libdsh_cad_convert.so`) with `-O3 -march=armv8.1-a -ffunction-sections -fdata-sections -Wl,--gc-sections`.
- **Provider Presets (`provider-presets.json`)**: Added `deepseek-anthropic` (`https://api.deepseek.com/anthropic/v1`, `deepseek-flash` / `deepseek-v4-pro`) and `local-free` (`http://127.0.0.1:8080/v1`, `local-model`).

## [0.2.3-hybrid-workstation] - 2026-12-04

Upgraded **DSH Hybrid Native (`0.2.3-alpha.3`)** into a full-featured native
ARM64 Android workstation (`27 MB` 16 KB page-aligned Play-Protect-clean APK,
`1.1 MB` standalone `dshd`, `~8.1 MB` standalone RSS).

### Added & Upgraded

- **Self-Contained ARM64 Workstation (`tools/stage_workstation.py`, `WorkstationInstaller.kt`)**:
  Bundled 22 W^X-compliant `$ORIGIN`-patched ELF64 binaries and shared libraries
  (`bash 5.3.20`, `git 2.56.1` + `git-remote-http`, `rg 16.0.0`, `curl 8.22.0`,
  `quickjs-ng 0.18.0`, `libsqlite3.so 3.54.1` with FTS5, `libssl-3.so`/`libcrypto-3.so`)
  plus 157 merged Android Conscrypt/system root CA certs and `git-core` templates.
- **Embedded QuickJS-NG ES2023 PTC & SQLite FTS5 (`extras_ptc_sqlite.cpp`)**:
  Native `ptc_eval` tool & `/api/ptc/run` REPL (`dsh.read`, `dsh.write`, `dsh.ls`,
  `dsh.grep`, `dsh.bash` in `~1.9 ms`) and SQLite FTS5 BM25 transcript search
  (`/api/sessions/search`, included in CoW DB snapshots).
- **Interactive `forkpty()` Bash 5.3 Terminal (`/ws/pty`) & Workbench Studio (`web_ui.rs`)**:
  Official Montserrat typography & dark/light tokens from `@deepseek-ai/dsh-web-frontend`,
  collapsible Sessions/FTS5 sidebar, File Explorer + Code Editor, Git status/diff/log,
  CoW StepWorld scrubber, and Trace-to-WASM JIT panel.
- **OpenCode Zen / Go / Free + DeepSeek Catalog & Auto-Routing (`llm.rs`)**:
  Live `/models` discovery from OpenCode Zen/Go alongside DeepSeek Account PKCE
  OAuth and BYOK OpenAI/Anthropic/Responses endpoints.

## [0.2.3-hybrid-native] - 2026-12-03

Rewrote the latest PC DeepSeek Harness (`0.2.3-alpha.3`) from TypeScript into a
**Hybrid Rust + Zig + C/C++20** native ARM64 engine (`5.3 MB` live RSS, `1.8 MB`
Play-Protect-clean APK, `948 KB` standalone `dshd` server).

### Added

- **Hybrid Polyglot Native Core (`dsh-native/core/`)**:
  - **Zig (`dsh_zig.zig`)**: `@Vector(16, u8)` ARM64 NEON SIMD scanner, SHA-256,
    spec-compliant WebAssembly 1.0 binary encoder (`zig_wasm_compile`), and
    deterministic in-process WASM Stack VM (`zig_wasm_exec`) with fuel meter and
    `DeoptGuard` traps.
  - **C++20 (`cow_vfs.cpp`, `sys_shell.cpp`, `jni_bridge.cpp`)**: Kernel-level
    Copy-on-Write (`FICLONE`/CAS hardlink) world micro-snapshots, 4-way
    concurrent speculative parallel branching, time-travel workspace/DB rewind,
    persistent warm `/system/bin/sh` pool (`~1.3 ms/cmd`), C POSIX regex grep,
    mobile thermal/RAM governor, and full JNI/Conscrypt bridge.
  - **Rust (`rust/src/*.rs`)**: Multi-threaded HTTP/1.1 + SSE + RFC6455
    WebSocket (`/api/remote.mux`) server (`127.0.0.1`), 2PC HTTP mutation staging
    proxy, DeepSeek Account PKCE OAuth (`x-dsh-auth-token`), dual Anthropic
    Messages & OpenAI streaming client, and `WebChromeClient.onShowFileChooser` +
    `/api/upload` (`multipart/form-data`, `application/octet-stream`, base64)
    with binary PNG/JPEG/WebP/GIF dimension sniffing.

## [0.1.3-native] - 2026-11-30

Added `dsh-native/`: an independent, zero-Node, zero-`proot` pure native ARM64
Android implementation (`862 KB` APK) alongside the existing `0.1.3` release.

### Added

- **Native C JNI Shell Pool (`dsh-native/app/src/main/cpp/dsh_native.c`)**:
  Persistent warm `/system/bin/sh` workers with `poll()` + sentinel framing and
  `forkpty()` interactive PTY sessions, compiled with `-march=armv8.1-a -O3` and
  16 KB ELF page alignment (`libdshnative.so`).
- **`TurboTools` & `AgentEngine`**: Composite/compound tools (`batch_exec`,
  `project_recon`, `smart_read`, `patch_file`, `fast_search`,
  `workspace_checkpoint`), zero-alloc SSE streaming with `reasoning_content`,
  TLS pre-warming, loop detection, and offline `demoMode`.
- **5-Tier Near-Root `ElevationManager`**: `su` -> Shizuku/Stellar Binder IPC ->
  pure-Kotlin ADB TCP loopback (`AdbLoopbackClient`) -> `rish` -> Android
  sandbox, paired with `DshAccessibilityService` (ScreenSense),
  `DshDeviceAdminReceiver`, `SafBridge`, `AppInstaller`, `DaemonService`,
  `PluginManager`, and a 5-tab Glass WebView IDE (`index.html`).
- **Documentation**: Added
  [docs/NATIVE_OPTIMIZATION_REPORT.md](docs/NATIVE_OPTIMIZATION_REPORT.md).

## [0.1.3] - 2026-11-15

Repairs DeepSeek account sign-in for real: the engine's outbound HTTPS now has
a trust store it actually honours, and every device gets a verifiable
self-test of it.

### Fixed

- **Account sign-in ("Network error, please retry").** The bundled Node has no
  embedded CA list and its OpenSSL was pointed at a host path that does not
  exist on Android (`/etc/tls/cert.pem`), so *every* outbound request failed
  with `UNABLE_TO_GET_ISSUER_CERT_LOCALLY`. The engine turned that into the
  `no-response` account error, which the interface shows as a network error
  during sign-in. 0.1.2 only exported `SSL_CERT_DIR`, which this build ignores;
  the runtime only accepts a single PEM file. The app now merges every
  readable CA source on the device (Conscrypt/APEX store, `/system` store,
  user store) into one cached PEM bundle and exports `SSL_CERT_FILE`,
  `NODE_EXTRA_CA_CERTS`, `CURL_CA_BUNDLE` and `GIT_SSL_CAINFO`; a Mozilla
  bundle ships as an asset for devices with no readable system store.
- **Trust-store diagnostics.** The engine runs a TLS self-test against
  `https://api.deepseek.com/` with the exact environment the engine uses and
  writes the result to the app log (`tls` tag), so a failed sign-in can be
  classified without a debugger.

### Changed

- **Smoother shell.** The WebView renderer is kept alive while off-screen
  (`setRendererPriorityPolicy`), on top of the hardware layer, offscreen
  pre-raster, and the mobile CSS polish from 0.1.2.

## [0.1.2] - 2026-11-15

Fixes outbound connectivity for the bundled Node engine and improves the
WebView shell feel on device.

### Fixed

- **Engine outbound HTTPS.** The Node process now discovers the Android system
  CA store (and common bundle locations) and exports `SSL_CERT_FILE`,
  `SSL_CERT_DIR`, `NODE_EXTRA_CA_CERTS`, and the equivalent Git/cURL
  variables. Without this, OpenSSL could not verify external certificates, so
  account sign-in and provider requests failed with network errors even when
  the device had internet access.
- **Smoother shell.** WebViews use hardware layers, disable overscroll glow and
  scrollbars, pre-raster offscreen content where supported, and inject a small
  mobile polish stylesheet (tap highlight/callout removed, viewport-fit cover).

## [0.1.1] - 2026-11-15

Reliability and sign-in release. Fixes the WebView popup path that DeepSeek
account sign-in depends on, plus several long-running stability issues.

### Fixed

- **DeepSeek account sign-in.** The WebView now enables multiple windows and
  implements `onCreateWindow`, so the `window.open()` popup used by
  `dsh-client-ui-settings-account` is no longer dropped. The popup inherits
  the cookie jar and can complete the loopback `/oauth/callback` exchange,
  after which `window.close()` dismisses it. The "Copy sign-in link" fallback
  still works.
- **Android 7 verifier crash.** `onRenderProcessGone(WebView,
  RenderProcessGoneDetail)` moved to an API-26-only client subclass; the base
  client no longer references an API-26 type on minSdk 24.
- **Predictive back.** Registered an `OnBackInvokedCallback` on Android 13+
  and enabled `android:enableOnBackInvokedCallback`, so back navigation no
  longer bypasses the WebView history when targeting Android 16.
- **Session persistence.** Cookies are flushed on pause, page finish, and
  destroy, so the 30-day auth cookie survives process death.
- **Stale-token recovery.** A 401 reloads the one-time token URL twice and
  then restarts the engine for a fresh token, instead of looping on a dead
  URL. The token entry is removed from WebView history after the redirect.
- **Attachment URLs.** `dsh-app://app/api/...` URLs used by file previews are
  mapped to the loopback server and proxied with the current cookie.
- **Engine cleanup.** Stop, crash, and stale-PID cleanup now walk `/proc` and
  kill descendant bash/git/session processes, not just the Node parent.
- **Workspace selection.** `$EXTERNAL_STORAGE/DSH` is only used when it is
  actually writable; otherwise the app-private workspace is selected.
- **Log safety.** Timestamp formatting is thread-local, file writes are
  synchronized, and the engine log rotates at 2 MiB with one previous file.
- **Foreground service type.** Switched from `dataSync` (capped at six hours
  on Android 15+) to `specialUse`, with the required subtype property.
- **Network security.** Cleartext is restricted to `127.0.0.1`, `localhost`,
  and `::1`; external traffic must use TLS.
- **Crash recovery.** The service retries an unexpectedly stopped engine with
  bounded backoff (3 s, 10 s, 30 s, 60 s, 120 s) and honours explicit stop.
- **V8 heap sizing.** The old-space limit now scales with physical RAM (512 MB
  to 2 GB) instead of a binary low-RAM flag.

### Added

- About screen diagnostics: WebView package/version, outbound HTTPS
  reachability, and live loopback engine status.

### Build

- The APK is signed with APK Signature Scheme v2 only, which is what
  targetSdk 36 requires. `apksigner` is tried first; when it truncates large
  output (seen on some Android/Termux runtimes), `scripts/sign-apk-v2.py`
  writes the same v2 block directly and the result still verifies with the
  official `apksigner`.

### Known limitations

- Device-side installation and real account sign-in still need validation on
  physical hardware; see [docs/device-testing.md](docs/device-testing.md).

## [0.1.0] - 2026-11-14

First public preview. Signed arm64 APK published as a release asset.

### Added

- Native Java/Android shell that runs the official
  `@deepseek-ai/dsh@0.2.2-rc.2` engine on a bundled Node.js 26 runtime.
- Bundled GNU bash 5.3.20 and Git 2.56.1 with HTTPS transport, so DSH's shell
  and version-control tools work on-device.
- Foreground service that keeps the engine alive with a low-importance
  notification and wake lock, plus start/stop actions.
- WebView UI with one-time token authentication against the loopback engine.
- One-time seeding of curated model providers: OpenRouter, Groq, Cerebras,
  DeepSeek, Together AI, and SiliconFlow.
- Safe mode: backs up the profile patch and boots with official bundle
  defaults when an extension breaks startup.
- Native settings for restart/stop, payload re-extraction, storage access,
  telemetry (off by default), battery settings, logs, and about.
- In-app crash/engine log viewer, third-party license texts, and download,
  upload, and microphone bridges.
- On-device build pipeline (`aapt2` → `javac` → `D8` → package → `apksigner`)
  with no Gradle.

### Known limitations

- Office document conversion is unavailable; the WASM LibreOffice kit is
  pruned from the payload to keep the APK small.
- Git remotes must use HTTPS; SSH is not bundled.
- `arm64-v8a` only.
- Signed with a local development key; not a Play Store build.
- Installed-APK verification on physical hardware is pending; see
  [docs/device-testing.md](docs/device-testing.md).
