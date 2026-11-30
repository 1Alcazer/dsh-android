# DSH Native Android 0.1.3 — Full Native Architecture & Optimization Report

## 1. Executive Summary
DSH Native Android 0.1.3 replaces the container/`proot` + Node.js web-process architecture identified in the DSHA diagnostics and session logs with a **100% standalone, pure ARM64 C/JNI + Kotlin APK (`862 KB`)** running directly on the Android Linux kernel.

### Bottlenecks Diagnosed from Your Files & Eliminated
From `DSHA-diagnostics-20261111-*.tar.gz` and `dsh-session-session-6a8ef91e-14df-4e78-84f6-8ff1b61439ee.zip`:
- **`proot` syscall interception (`prootNoSeccomp=false`) & `HARDLINK_PROBE_UNAVAILABLE`** -> Replaced by direct native POSIX execution via `libdshnative.so` (`pipe2`, `fork`, `setpgid`, `poll()`, `forkpty()`).
- **22-second web launcher startup (`Loading DSH and enabled plugins`) & `WebStopException`** -> Replaced by synchronous APK asset WebView (`<100ms` UI ready) + process-group `kill(-pgid, SIGTERM/SIGKILL)` in C so child trees never orphan or fail to stop.
- **`WEB_SESSION_RESTORE_FAILURE` (`WEB_SESSION_RECORD_MISSING_FOR_EXISTING_PID`)** -> Replaced by direct file-locked append-only JSONL `SessionManager` (`session.json` + `messages.jsonl`).
- **High LLM tool-call round trips** -> Added `batch_exec`, `project_recon`, `smart_read`, `patch_file`, `fast_search`, and `workspace_checkpoint` in `TurboTools`.

---

## 2. Core Speed & Tool-Call Optimizations Implemented

| Layer | Optimization | Implementation |
|---|---|---|
| **C/JNI Shell Core** | Zero-polling `poll()` I/O + persistent pipe shell | [dsh_native.c](file:///data/user/0/com.agy/files/.gemini/antigravity-app/scratch/dsh-native/app/src/main/cpp/dsh_native.c) |
| **Pre-Warmed Shell Pool** | 4 pre-forked persistent shells with priority queue | [ShellPool.kt](file:///data/user/0/com.agy/files/.gemini/antigravity-app/scratch/dsh-native/app/src/main/java/com/dsh/native_/shell/ShellPool.kt) |
| **Zero-Alloc SSE + Reasoner** | Incremental UTF-8/char scanner + `reasoning_content` + TLS pre-warm + loop guard + head/tail compaction | [AgentEngine.kt](file:///data/user/0/com.agy/files/.gemini/antigravity-app/scratch/dsh-native/app/src/main/java/com/dsh/native_/engine/AgentEngine.kt) |
| **Low-Round-Trip Tools** | `batch_exec` (up to 16 parallel/sequential ops), `project_recon`, `smart_read`, `patch_file`, `fast_search`, `workspace_checkpoint` | [TurboTools.kt](file:///data/user/0/com.agy/files/.gemini/antigravity-app/scratch/dsh-native/app/src/main/java/com/dsh/native_/tools/TurboTools.kt) |
| **Interactive Native PTY** | Real `forkpty()` + `TIOCSWINSZ` resize terminal tab | [PtySession.kt](file:///data/user/0/com.agy/files/.gemini/antigravity-app/scratch/dsh-native/app/src/main/java/com/dsh/native_/shell/PtySession.kt) |
| **60fps Batched Web IDE** | 5-tab UI (`Agent`, `Shell`, `Control`, `Files`, `Config`) with `requestAnimationFrame` token batching | [index.html](file:///data/user/0/com.agy/files/.gemini/antigravity-app/scratch/dsh-native/app/src/main/assets/web/index.html) |

---

## 3. Near-Root Control Architecture (Without Root)

Implemented in [ElevationManager.kt](file:///data/user/0/com.agy/files/.gemini/antigravity-app/scratch/dsh-native/app/src/main/java/com/dsh/native_/shell/ElevationManager.kt):
1. **Root (`su`)** — `uid=0` if device is rooted.
2. **Direct Shizuku & Stellar Binder IPC** ([ShizukuBridge.kt](file:///data/user/0/com.agy/files/.gemini/antigravity-app/scratch/dsh-native/app/src/main/java/com/dsh/native_/shell/ShizukuBridge.kt) + [DshShizukuProvider.kt](file:///data/user/0/com.agy/files/.gemini/antigravity-app/scratch/dsh-native/app/src/main/java/com/dsh/native_/service/DshShizukuProvider.kt)) — Connects directly to `moe.shizuku.privileged.api` / `roro.stellar.manager.shizuku` via `IBinder.transact()` without requiring external `rish` or third-party app paths (`uid=2000`).
3. **Pure-Kotlin Local ADB TCP Client** ([AdbLoopbackClient.kt](file:///data/user/0/com.agy/files/.gemini/antigravity-app/scratch/dsh-native/app/src/main/java/com/dsh/native_/shell/AdbLoopbackClient.kt)) — Connects directly to `127.0.0.1:5555` using RSA-2048 ADB key auth (`CNXN`/`AUTH`/`OPEN`/`WRTE`/`OKAY`/`CLSE`). Can be bootstrapped with 1 tap once Shizuku/Stellar is connected.
4. **ScreenSense Accessibility Service** ([DshAccessibilityService.kt](file:///data/user/0/com.agy/files/.gemini/antigravity-app/scratch/dsh-native/app/src/main/java/com/dsh/native_/service/DshAccessibilityService.kt)) — Cross-app UI tree dump, click by text/node, scroll, Unicode text input, gestures, global actions, and Android 11+ `takeScreenshot` with **zero ADB/root**.
5. **Device Admin / Device Owner + SAF + Native PackageInstaller** ([DeviceAdminAndSaf.kt](file:///data/user/0/com.agy/files/.gemini/antigravity-app/scratch/dsh-native/app/src/main/java/com/dsh/native_/service/DeviceAdminAndSaf.kt)) — Lock screen, silent Device-Owner installs/permission grants/reboot, and persistent Storage Access Framework tree access for `/Android/data`.
6. **Boot-Persistent Daemon Cron + Quick Settings Tile** ([DaemonService.kt](file:///data/user/0/com.agy/files/.gemini/antigravity-app/scratch/dsh-native/app/src/main/java/com/dsh/native_/service/DaemonService.kt), [DshQuickTileService.kt](file:///data/user/0/com.agy/files/.gemini/antigravity-app/scratch/dsh-native/app/src/main/java/com/dsh/native_/service/DshQuickTileService.kt)).

---

## 4. Verification Results

- **Native C Shell & `forkpty()` Test**: `20` persistent commands averaged **`0.489 ms/cmd`**; `forkpty()` returned `24 90` (`TIOCSWINSZ`).
- **APK Build & Alignment**: Built `dsh-native-0.1.3-arm64.apk` (`862 KB`), `lib/arm64-v8a/libdshnative.so` verified stored uncompressed (`method=0`) at **`0x0d0000` (exact 16KB aligned)** and `resources.arsc` at **`0x0023f0` (4-byte aligned)**.
- **APK Signature**: Verified with `apksigner` **Scheme v2 + v3**.
- **Deliverable APK Path**: `/storage/emulated/0/Download/DSH/DSH-Native-0.1.3-arm64.apk` (and `/storage/emulated/0/Download/DSH-Native-0.1.3-arm64.apk`), SHA-256 `d203c6544198c7c733632e818ce7a149ded9aa138dc030b636312047ccd596c8`.
