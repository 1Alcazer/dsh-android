# DSH Android (`dev.dsh.android`)

Full **DeepSeek Harness (`@deepseek-ai/dsh@0.2.3-alpha.3` + Cordis `4.2.0-alpha.2`)** running **100% natively on Android ARM64 (Bionic ELF64)** at hardware speed—no `proot`, no glibc container, W^X `targetSdk=35` compliant, 16 KB page-aligned, with unrestricted non-root workstation & `uid=2000` Shizuku/ADB escalation bridges.

## Architecture

- **Native Bionic Runtime (`android/app/src/main/jniLibs/arm64-v8a`)**
  - `libnode.so` (Node.js `26.14.0`), `libbash.so`, `libgit.so`, `libgit-remote-http.so`, `librg.so`, `libqjs_cli.so`
  - **Compiled C/C++/ASM N-API & Host Addons**:
    - `libdsh_require_builtin.so` — N-API v9 builtin module access
    - `libdsh_flock.so` — async POSIX file lock (`LOCK_EX | LOCK_NB`)
    - `libdsh_pty.so` — ARM64 `forkpty()` (`node-pty`)
    - `libdsh_koffi.so` — C/ARM64-asm dynamic FFI (`koffi` with `syscall(__NR_statx)` Android shim)
    - `libdsh_landlock_run.so` — native static/PIE Landlock binary
    - `libdsh_android_host.so` — JNI hardware telemetry, Conscrypt/system CA bundle builder, W^X symlink setup, process-group cleanup
    - `libdsh_ctl.so` — fast native C11 CLI client (`dsh-ctl`, `xdg-open`, `open`)
  - **Bundled ARM64 Bionic Workstation**: `libbusybox_cli.so` (150+ UNIX applets), `libcurl_cli.so`, `libsqlite3_cli.so`, `libjq_cli.so`, `libzip_cli.so`, `libunzip_cli.so`, `libadb.so` (ADB 37.0.0)
- **Unrestricted Non-Root Execution**
  - Defaults `DSH_PERMISSION_MODE=danger-full-access` (toggleable in Android Settings) so filesystem and bash tools operate directly across `/storage/emulated/0`, `$DSH_HOME`, and active workspaces with zero container stalls.
  - `@deepseek-ai/dsh-sandbox-local` is patched to pass commands cleanly inside Android's per-app UID sandbox even if `workspace-write` or `read-only` mode is selected in the UI.
- **Zero-Root `uid=2000` System Control (`dsh-ctl`)**
  - `DshControlServer` binds `127.0.0.1:0` with a per-session Bearer token (`DSH_ANDROID_CTL_URL`, `DSH_ANDROID_CTL_TOKEN`):
    - `dsh-ctl status` — battery, thermal, storage, RAM/CPU, Shizuku & ADB status
    - `dsh-ctl sys "<cmd>"` — executes commands under `uid=2000(shell)` automatically via pure-Binder `ShizukuBridge` or paired on-device Wireless Debugging (`AdbBridge` + `libadb.so`)
    - `dsh-ctl notify`, `dsh-ctl toast`, `dsh-ctl clipboard get|set`, `dsh-ctl open` (`DshFileProvider`), `dsh-ctl speak`
- **WebView Anti-Freeze Optimization**
  - Disables expensive `backdrop-filter` pixel readbacks on coarse/touch displays while preserving hardware-accelerated streaming, `RENDERER_PRIORITY_IMPORTANT`, `interactive-widget=resizes-content`, multi-file uploads, `blob:` downloads, mic permissions, and renderer recovery.

## Repository Layout

- `android/app/src/main/java/dev/dsh/android/` — Java UI, foreground engine lifecycle, Shizuku/ADB/HTTP bridges
- `android/app/src/main/java/moe/shizuku/api/` — Parcelable Shizuku Binder carrier (`BinderContainer`)
- `android/app/src/main/cpp/` — `dsh_android_host.c` & `dsh_ctl.c`
- `android/app/src/main/res/` & `assets/` — Material dark UI resources, license notices, provider presets, git templates
- `tools/` — `build_native.py`, `stage_workstation.py`, `patch_engine.py`, `pack_engine.py`, `build_apk.py`, `verify_e2e_tar_boot.py`, `verify_subsystems.mjs`

## Build From Source (Native Android ARM64)

```bash
python3 tools/build_native.py
python3 tools/stage_workstation.py
python3 tools/patch_engine.py
python3 tools/pack_engine.py
python3 tools/build_apk.py
python3 tools/verify_e2e_tar_boot.py
```
