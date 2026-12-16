# DeepSeek Harness Android (`dev.dsh.android`)

<p align="center">
  <a href="https://github.com/1Alcazer/dsh-android/releases/latest">
    <img src="https://img.shields.io/github/v/release/1Alcazer/dsh-android?style=for-the-badge&color=4ADE80" alt="Latest Release" />
  </a>
  <a href="https://github.com/1Alcazer/dsh-android/releases/download/v0.3.0-rc.2-suites/DSH-Android-0.3.0-rc.2-arm64.apk">
    <img src="https://img.shields.io/badge/Download-ARM64_APK_(165.10_MiB)-5B7CFA?style=for-the-badge&logo=android&logoColor=white" alt="Download DSH Android APK" />
  </a>
  <img src="https://img.shields.io/badge/Runtime-Node_v26.14_Bionic-339933?style=for-the-badge&logo=node.js&logoColor=white" alt="Node 26 Bionic" />
  <img src="https://img.shields.io/badge/Access-Zero--Root_Shizuku_%2B_ADB-F59E0B?style=for-the-badge" alt="Zero-Root Shizuku + ADB" />
</p>

## Measured ARM64 Bionic Benchmarks (`v0.3.0-rc.2`)

| Metric | Measured Result |
| :--- | :--- |
| APK Size / Compressed Engine | `165.10 MiB` APK · `52 MiB` `dsh-engine.tar.gz` (`235.6 MiB` desktop bloat pruned) |
| Cold Engine Extraction | `5,951 ms` (`28,131` entries, `3,765` symlinks) |
| Cold Server Boot (`dsh web` on `libnode.so`) | `7,597 ms` (`GET / 200 OK` `50,075` bytes) |
| Native Alignment & Integrity | 252 shared libraries verified 16KB ELF `p_align`, APK v2+v3 signed, all 6 subsystems + 4 suites E2E |


Full **DeepSeek Harness (`@deepseek-ai/dsh@0.3.0-rc.2` + Cordis `4.2.0`)** with a **native Android ARM64 (Bionic ELF64) backend** (Node.js `26.14.0`, native C/C++/Go/Rust CLI tools, and 5 N-API `.so` addons; no `proot`, no glibc container, W^X `targetSdk=35` compliant, 16 KB ELF page-aligned) paired with an Android `WebView` frontend (`@deepseek-ai/dsh-web-frontend`), built-in native Cordis domain suites (`GitHub`, `3D CAD`, `Video & Photo`, `Reverse Engineering`), and `uid=2000` Shizuku/ADB escalation bridges.

## Architecture

- **Native Bionic Runtime (`android/app/src/main/jniLibs/arm64-v8a`) + Web UI Surface**
  - `MainActivity` hosts Android's Chromium `WebView` against the local loopback HTTP/WebSocket server (`libnode.so` running `dsh web --host 127.0.0.1 --port 0`).
  - **Bundled `pnpm` 11.28 + `dsh` wrappers (`$FILES/bin/{pnpm,dsh}`)** and SELinux `link()` -> atomic `lstat`+`rename`/`copyFile` fallbacks for Android non-root app sandboxes (`standard`, `ptc`, `minimal`, `cordis` Creator mode, file creation, JSONL/SQLite persistence, and binary attachment uploads).
  - `libnode.so` (Node.js `26.14.0`), `libbash.so`, `libgit.so`, `libgit-remote-http.so`, `librg.so`, `libqjs_cli.so`
  - **Compiled C/C++/ASM N-API & Host Addons**:
    - `libdsh_require_builtin.so` — N-API v9 builtin module access
    - `libdsh_flock.so` — async POSIX file lock (`LOCK_EX | LOCK_NB`)
    - `libdsh_pty.so` — ARM64 `forkpty()` (`node-pty`)
    - `libdsh_koffi.so` — C/ARM64-asm dynamic FFI (`koffi` with `syscall(__NR_statx)` Android shim)
    - `libdsh_landlock_run.so` — native static/PIE Landlock binary
    - `libdsh_android_host.so` — JNI hardware telemetry, Conscrypt/system CA bundle builder, W^X symlink setup, process-group cleanup
    - `libdsh_cad_convert.so` — native C++ Assimp 3D CAD converter & mesh topology/volume analyzer
    - `libdsh_ctl.so` — fast native C11 CLI client (`dsh-ctl`, `xdg-open`, `open`)
  - **Bundled ARM64 Bionic Workstation**: `libbusybox_cli.so` (150+ UNIX applets), `libcurl_cli.so`, `libsqlite3_cli.so`, `libjq_cli.so`, `libzip_cli.so`, `libunzip_cli.so`, `libadb.so` (ADB 37.0.0)
- **4 Native Built-in Cordis Suites (`plugins/` -> wired directly into `standard`, `cordis`, `ptc` presets)**
  - **`@deepseek-ai/dsh-plugin-github`** (`gh 2.106`, `git 2.56`, OpenSSH `10.6p2` `ssh`/`ssh-keygen`/`scp`/`sftp`, direct GitHub REST API): persistent PAT & SSH auth, full Git workflows, repo CRUD & Contents API read/write, PR/Issue/Gist control, GitHub Actions dispatch/runs, and GitHub Releases + binary asset upload.
  - **`@deepseek-ai/dsh-plugin-cad3d`** (`openscad 2026.10` + CGAL/Boost/Eigen + MCAD library, Assimp 6 `dsh-cad-convert`, isolated `$DSH_SANDBOX_ROOT/cad3d`): parametric CSG modeling (`STL`/`OFF`/`AMF`/`DXF`/`SVG`), mesh volume/bounds calculation, multi-format conversion (`GLB`/`GLTF`/`OBJ`/`PLY`/`DAE`/`FBX`/`3MF`/`STP`), isometric SVG & offline interactive 3D HTML viewer.
  - **`@deepseek-ai/dsh-plugin-video`** (`ffmpeg 9.1`, `ffprobe 9.1`, H.264/HEVC/AV1/VP9/Opus/ASS, isolated `$DSH_SANDBOX_ROOT/video`): deep media probing, trim/concat/xfade transitions, crop/scale/speed, PiP overlays, audio mixing, subtitle burn-in, custom `filter_complex` pipelines, storyboards, raster `photo_edit` (resize, crop, rotate, flip, color/eq, blur/sharpen, watermark, PNG/JPG/WebP/AVIF), and sandbox management.
  - **`@deepseek-ai/dsh-plugin-re`** (`rizin 0.9.1`, `rz-bin`/`rz-asm`/`rz-diff`/`rz-ax`/`rz-find`/`rz-hash`, `yara 4.6`, isolated `$DSH_SANDBOX_ROOT/re` & `/data/local/tmp/dsh-re-sandbox` via `dsh-ctl sys`): binary/APK static triage, function/xref disassembly (`pdf`), control-flow graph (`agfj`) & call/string summary (`pdsf`), multi-arch asm/disasm, binary diffing, copy-on-sandbox patching, inline YARA scanning, optional external Ghidra `analyzeHeadless` detection, and non-root `uid=2000` sandbox execution.
- **Unrestricted Non-Root Execution & Zero-Root `uid=2000` Control**
  - Defaults `DSH_PERMISSION_MODE=danger-full-access` and patches `@deepseek-ai/dsh-sandbox-local` for smooth Android UID execution.
  - `DshControlServer` + `ShizukuBridge` + `AdbBridge` provide `dsh-ctl sys`, clipboard, notifications, TTS, telemetry, and file intents.
- **Crash-Resilient Android Shell & Authentic Upstream Branding**
  - Uses official DeepSeek Harness whale launcher icons and crisp `#FFFFFF` `HARNESS` boot card matching `@deepseek-ai/dsh-web-frontend`.
  - Uses `specialUse` foreground service lifecycle, deferred post-frame WebView startup, and `CrashActivity` diagnostic capture.

## Repository Layout

- `android/app/src/main/java/dev/dsh/android/` — Java UI (`MainActivity`, `CrashActivity`, `SettingsActivity`, `LogsActivity`, `AboutActivity`), foreground engine lifecycle, Shizuku/ADB/HTTP bridges
- `android/app/src/main/java/moe/shizuku/api/` — Parcelable Shizuku Binder carrier (`BinderContainer`)
- `android/app/src/main/cpp/` — `dsh_android_host.c`, `dsh_ctl.c`, `dsh_cad_convert.cpp`
- `plugins/` — Shared common helper + `dsh-plugin-{github,cad3d,video,re}` built-in Cordis plugins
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
