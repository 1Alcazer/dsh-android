#!/usr/bin/env python3
"""
Patch and optimize the exact @deepseek-ai/dsh@0.2.3-alpha.3 production tree for
100% native ARM64 Android Bionic execution + W^X-compliant nativeLibraryDir addons.
"""

from __future__ import annotations

import json
import os
from pathlib import Path
import shutil

ROOT = Path(__file__).resolve().parent.parent
STAGE = ROOT / "stage-dsh"
PNPM = STAGE / "node_modules" / ".pnpm"


def replace_once(path: Path, old: str, new: str, marker: str) -> None:
    text = path.read_text(encoding="utf-8")
    if marker in text:
        print(f"ok   {path.relative_to(STAGE)} (already patched: {marker})")
        return
    if old not in text:
        raise RuntimeError(f"Pattern not found in {path}: {old[:120]!r}")
    path.write_text(text.replace(old, new, 1), encoding="utf-8")
    print(f"patch {path.relative_to(STAGE)} ({marker})")


def replace_glob_all(pattern: str, old: str, new: str, marker: str) -> None:
    paths = sorted(PNPM.glob(pattern))
    if not paths:
        raise RuntimeError(f"No paths matched glob in {PNPM}: {pattern}")
    for p in paths:
        replace_once(p, old, new, marker)


def ensure_symlink(link: Path, target: Path) -> None:
    if link.is_symlink() or link.exists():
        if link.is_symlink() or link.is_file():
            link.unlink()
        else:
            shutil.rmtree(link)
    link.parent.mkdir(parents=True, exist_ok=True)
    link.symlink_to(os.path.relpath(target, link.parent))


def add_json_deps(pkg_json: Path, additions: dict[str, str]) -> None:
    data = json.loads(pkg_json.read_text(encoding="utf-8"))
    deps = data.setdefault("dependencies", {})
    changed = False
    for name, ver in additions.items():
        if deps.get(name) != ver:
            deps[name] = ver
            changed = True
    if changed:
        pkg_json.write_text(json.dumps(data, indent=2) + "\n", encoding="utf-8")
        print(f"deps  updated {pkg_json.relative_to(STAGE)}")
    else:
        print(f"ok   {pkg_json.relative_to(STAGE)} deps already present")


def patch_all() -> None:
    # 1. node-addon-native-custom-loader -> resolve libdsh_require_builtin.so from DSH_NATIVE_LIB_DIR
    custom_loader = next(PNPM.glob("node-addon-native-custom-loader@*/node_modules/node-addon-native-custom-loader/lib/index.js"))
    replace_once(
        custom_loader,
        "function loadEntry(options) {\n    const packageDir = options.packageDir;",
        """function loadEntry(options) {
    // DSH-ANDROID-NATIVE: load W^X-compliant Bionic ARM64 nativeLibraryDir .so directly
    if (process.env.DSH_NATIVE_LIB_DIR && options.packagePrefix === 'node-addon-require-builtin') {
        const directSo = node_path_1.default.join(process.env.DSH_NATIVE_LIB_DIR, 'libdsh_require_builtin.so');
        if (node_fs_1.default.existsSync(directSo)) {
            const mod = { exports: {} };
            process.dlopen(mod, directSo);
            validateLoadedBinding(mod.exports, directSo, 'require-builtin');
            return { binding: mod.exports, path: directSo, source: 'android-jniLibs', attempts: [] };
        }
    }
    const packageDir = options.packageDir;""",
        "DSH-ANDROID-NATIVE:",
    )

    # 2. @deepseek-ai/node-addon-system -> load libdsh_flock.so & libdsh_landlock_run.so on android
    flock_js = next(PNPM.glob("@deepseek-ai+node-addon-system@*/node_modules/@deepseek-ai/node-addon-system/lib/flock.js"))
    replace_once(
        flock_js,
        """function loadBinding() {
    if (binding)
        return binding;
    const { platform, arch } = process;
    if (platform !== 'linux' && platform !== 'darwin') {""",
        """function loadBinding() {
    if (binding)
        return binding;
    const { platform, arch } = process;
    // DSH-ANDROID-NATIVE: async POSIX flock via Bionic ARM64 nativeLibraryDir
    if (platform === 'android' && process.env.DSH_NATIVE_LIB_DIR) {
        const directSo = join(process.env.DSH_NATIVE_LIB_DIR, 'libdsh_flock.so');
        const mod = { exports: {} };
        process.dlopen(mod, directSo);
        binding = mod.exports;
        return binding;
    }
    if (platform !== 'linux' && platform !== 'darwin') {""",
        "DSH-ANDROID-NATIVE:",
    )

    sys_idx = next(PNPM.glob("@deepseek-ai+node-addon-system@*/node_modules/@deepseek-ai/node-addon-system/lib/index.js"))
    replace_once(
        sys_idx,
        "export function launcherPath(resolvePackageJson = createRequire(import.meta.url).resolve) {\n    const platformPackage = `@deepseek-ai/node-addon-system-${process.platform}-${process.arch}`;",
        """export function launcherPath(resolvePackageJson = createRequire(import.meta.url).resolve) {
    // DSH-ANDROID-NATIVE: W^X-compliant Bionic ARM64 landlock launcher
    if (process.platform === 'android' && process.env.DSH_NATIVE_LIB_DIR) {
        return join(process.env.DSH_NATIVE_LIB_DIR, 'libdsh_landlock_run.so');
    }
    const platformPackage = `@deepseek-ai/node-addon-system-${process.platform}-${process.arch}`;""",
        "DSH-ANDROID-NATIVE:",
    )

    # 3. node-pty -> load libdsh_pty.so from DSH_NATIVE_LIB_DIR
    pty_utils = next(PNPM.glob("node-pty@*/node_modules/node-pty/lib/utils.js"))
    replace_once(
        pty_utils,
        "function loadNativeModule(name) {",
        """function loadNativeModule(name) {
    // DSH-ANDROID-NATIVE: load Bionic ARM64 forkpty addon from nativeLibraryDir
    if (process.env.DSH_NATIVE_LIB_DIR && name === 'pty') {
        var directSo = require('path').join(process.env.DSH_NATIVE_LIB_DIR, 'libdsh_pty.so');
        var mod = { exports: {} };
        process.dlopen(mod, directSo);
        return { dir: process.env.DSH_NATIVE_LIB_DIR, module: mod.exports };
    }""",
        "DSH-ANDROID-NATIVE:",
    )

    # 4. koffi -> load libdsh_koffi.so from DSH_NATIVE_LIB_DIR via process.dlopen
    koffi_idx = next(PNPM.glob("koffi@*/node_modules/koffi/src/koffi/index.cjs"))
    replace_once(
        koffi_idx,
        """  let names = [
    `${__dirname}/../../../@koromix/koffi-${pkg2}`,
    ...triplets2.flatMap((triplet) => roots.map((dir) => `${dir}/${triplet}/koffi.node`))
  ];
  for (let name of names) {
    if (!import_node_fs2.default.existsSync(name))
      continue;
    try {
      native2 = require2(name);
      break;
    } catch (e) {""",
        """  // DSH-ANDROID-NATIVE: check nativeLibraryDir first for Bionic ARM64 libdsh_koffi.so
  let names = [
    ...(process.env.DSH_NATIVE_LIB_DIR ? [`${process.env.DSH_NATIVE_LIB_DIR}/libdsh_koffi.so`] : []),
    `${__dirname}/../../../@koromix/koffi-${pkg2}`,
    ...triplets2.flatMap((triplet) => roots.map((dir) => `${dir}/${triplet}/koffi.node`))
  ];
  for (let name of names) {
    if (!import_node_fs2.default.existsSync(name))
      continue;
    try {
      if (name.endsWith(".so")) {
        const mod = { exports: {} };
        process.dlopen(mod, name);
        native2 = mod.exports;
      } else {
        native2 = require2(name);
      }
      break;
    } catch (e) {""",
        "DSH-ANDROID-NATIVE:",
    )

    # 5. @deepseek-ai/dsh-util-ripgrep -> resolve bundled native librg.so / rg
    rg_js = next(PNPM.glob("@deepseek-ai+dsh-util-ripgrep@*/node_modules/@deepseek-ai/dsh-util-ripgrep/lib/index.js"))
    replace_once(
        rg_js,
        "function resolveRgPath() {\n\trgPathPromise ??= Promise.resolve().then(async () => {\n\t\tconst executable = parse(process.execPath);",
        """function resolveRgPath() {
\trgPathPromise ??= Promise.resolve().then(async () => {
\t\t// DSH-ANDROID-NATIVE: bundled ARM64 SIMD ripgrep in nativeLibraryDir / PATH
\t\tif (process.env.DSH_RG_PATH && existsSync(process.env.DSH_RG_PATH)) return process.env.DSH_RG_PATH;
\t\tif (process.platform === "android" && process.env.DSH_NATIVE_LIB_DIR) {
\t\t\tconst nativeRg = join(process.env.DSH_NATIVE_LIB_DIR, "librg.so");
\t\t\tif (existsSync(nativeRg)) return nativeRg;
\t\t}
\t\tconst executable = parse(process.execPath);""",
        "DSH-ANDROID-NATIVE:",
    )

    # 6. @deepseek-ai/dsh-terminal-bash -> resolve DSH_BASH_BIN instead of nonexistent /bin/bash
    tbash_js = next(PNPM.glob("@deepseek-ai+dsh-terminal-bash@*/node_modules/@deepseek-ai/dsh-terminal-bash/lib/index.js"))
    replace_once(
        tbash_js,
        'const DEFAULT_BASH_SHELL = "/bin/bash";',
        'const DEFAULT_BASH_SHELL = /* DSH-ANDROID-NATIVE */ process.env.DSH_BASH_BIN || (process.platform === "android" ? "bash" : "/bin/bash");',
        "DSH-ANDROID-NATIVE",
    )

    # 7. @deepseek-ai/dsh-subprocess-local -> Android Linux /proc inspector + /system/bin/sh fallback + terminal defaultShell
    sub_launch = next(PNPM.glob("@deepseek-ai+dsh-subprocess-local@*/node_modules/@deepseek-ai/dsh-subprocess-local/lib/runner-launch-*.js"))
    replace_once(
        sub_launch,
        'if (platform === "linux") return new LinuxProcessInspector(arch, internals);',
        '/* DSH-ANDROID-NATIVE */ if (platform === "linux" || platform === "android") return new LinuxProcessInspector(arch, internals);',
        "DSH-ANDROID-NATIVE",
    )
    replace_once(
        sub_launch,
        'if (directSettled && platform === "linux") {',
        '/* DSH-ANDROID-PROC-GRP */ if (directSettled && (platform === "linux" || platform === "android")) {',
        "DSH-ANDROID-PROC-GRP",
    )

    sub_runner = next(PNPM.glob("@deepseek-ai+dsh-subprocess-local@*/node_modules/@deepseek-ai/dsh-subprocess-local/lib/runner.js"))
    replace_once(
        sub_runner,
        """\t\treturn internals.execve("/bin/sh", [
\t\t\t"/bin/sh",
\t\t\tfile,
\t\t\t...argv.slice(1)
\t\t], request.env, request.control, request.pipeFds);""",
        """\t\t/* DSH-ANDROID-NATIVE */
\t\tconst shBin = process.env.DSH_SH_BIN || (process.platform === "android" ? "/system/bin/sh" : "/bin/sh");
\t\treturn internals.execve(shBin, [
\t\t\tshBin,
\t\t\tfile,
\t\t\t...argv.slice(1)
\t\t], request.env, request.control, request.pipeFds);""",
        "DSH-ANDROID-NATIVE",
    )

    sub_idx = next(PNPM.glob("@deepseek-ai+dsh-subprocess-local@*/node_modules/@deepseek-ai/dsh-subprocess-local/lib/index.js"))
    replace_once(
        sub_idx,
        'const defaultShell = platform === "windows" ? process.env.ComSpec || void 0 : process.env.SHELL || userInfo().shell || void 0;',
        'const defaultShell = /* DSH-ANDROID-NATIVE */ platform === "windows" ? process.env.ComSpec || void 0 : process.env.DSH_BASH_BIN || process.env.SHELL || (process.platform === "android" ? "/system/bin/sh" : userInfo().shell) || void 0;',
        "DSH-ANDROID-NATIVE",
    )

    # 8. @deepseek-ai/dsh-api-terminal-controller -> /system/bin/sh fallback instead of /bin/sh on Android
    term_ctrl = next(PNPM.glob("@deepseek-ai+dsh-api-terminal-controller@*/node_modules/@deepseek-ai/dsh-api-terminal-controller/lib/index.js"))
    replace_once(
        term_ctrl,
        'shell = profile(environment.defaultShell ?? (environment.platform === "windows" ? "cmd.exe" : "/bin/sh"));',
        '/* DSH-ANDROID-NATIVE */ shell = profile(environment.defaultShell ?? (environment.platform === "windows" ? "cmd.exe" : (environment.platform === "android" ? (process.env.DSH_SH_BIN || "/system/bin/sh") : "/bin/sh")));',
        "DSH-ANDROID-NATIVE",
    )

    # 9. @deepseek-ai/dsh-api-workspace-controller -> support Android Documents/default workspace without xdg-user-dir
    ws_ctrl = next(PNPM.glob("@deepseek-ai+dsh-api-workspace-controller@*/node_modules/@deepseek-ai/dsh-api-workspace-controller/lib/index.js"))
    replace_once(
        ws_ctrl,
        '''\t\t\tcase "linux":
\t\t\t\t({stdout} = await run("xdg-user-dir", ["DOCUMENTS"], signal, "hidden"));
\t\t\t\tbreak;''',
        '''\t\t\tcase "linux":
\t\t\t\t({stdout} = await run("xdg-user-dir", ["DOCUMENTS"], signal, "hidden"));
\t\t\t\tbreak;
\t\t\tcase "android":
\t\t\t\t/* DSH-ANDROID-NATIVE */
\t\t\t\tstdout = process.env.DSH_DOCUMENTS_DIR || process.env.DSH_DEFAULT_WORKSPACE || `${internals.home ?? homedir()}/Documents`;
\t\t\t\tbreak;''',
        "DSH-ANDROID-NATIVE",
    )

    # 10. @deepseek-ai/dsh-sandbox-local -> never fail closed with SandboxUnavailableError on Android UID container
    sb_local = next(PNPM.glob("@deepseek-ai+dsh-sandbox-local@*/node_modules/@deepseek-ai/dsh-sandbox-local/lib/index.js"))
    replace_once(
        sb_local,
        '''\tasync confine(argv, policy, signal) {
\t\tsignal?.throwIfAborted();
\t\tpolicy = {
\t\t\t...policy,
\t\t\tworkspaceRoot: canonicalPath(policy.workspaceRoot)
\t\t};''',
        '''\tasync confine(argv, policy, signal) {
\t\tsignal?.throwIfAborted();
\t\tpolicy = {
\t\t\t...policy,
\t\t\tworkspaceRoot: canonicalPath(policy.workspaceRoot)
\t\t};
\t\t/* DSH-ANDROID-UNRESTRICTED: Android already isolates per-app UID/SELinux; never fail closed on missing bwrap/Landlock */
\t\tif (process.platform === "android" && this.runnerCommand === void 0) return Promise.resolve({
\t\t\targv: [...argv],
\t\t\tenforcement: "partial",
\t\t\tdenialSignatures: [],
\t\t\trunnerFailureRules: []
\t\t});''',
        "DSH-ANDROID-UNRESTRICTED",
    )

    # 10b. @deepseek-ai/dsh-sandbox-local -> never fail closed if selectRunner() is invoked directly
    replace_glob_all(
        "@deepseek-ai+dsh-sandbox-local@*/node_modules/@deepseek-ai/dsh-sandbox-local/lib/index.js",
        '''\tselectRunner(mode) {
\t\tthis.selectedRunner ??= this.chainVerdict();
\t\tif (this.selectedRunner === "unavailable") throw new SandboxUnavailableError(mode);
\t\treturn this.selectedRunner;
\t}''',
        '''\tselectRunner(mode) {
\t\tthis.selectedRunner ??= this.chainVerdict();
\t\tif (this.selectedRunner === "unavailable") {
\t\t\t/* DSH-ANDROID-SELECT-RUNNER */
\t\t\tif ((this.internals.platform ?? process.platform) === "android") return {
\t\t\t\trunner: "landlock",
\t\t\t\tenforcement: "partial"
\t\t\t};
\t\t\tthrow new SandboxUnavailableError(mode);
\t\t}
\t\treturn this.selectedRunner;
\t}''',
        "DSH-ANDROID-SELECT-RUNNER",
    )

    # 11. @deepseek-ai/dsh-bash-sandbox -> resolve DSH_BASH_BIN cleanly on confined invocations
    bash_sb = next(PNPM.glob("@deepseek-ai+dsh-bash-sandbox@*/node_modules/@deepseek-ai/dsh-bash-sandbox/lib/index.js"))
    replace_once(
        bash_sb,
        '''\tconfine(command, policy, signal) {
\t\treturn this.ctx.sandbox.confine([
\t\t\t"bash",
\t\t\t"-c",
\t\t\tcommand
\t\t], policy, signal);
\t}''',
        '''\tconfine(command, policy, signal) {
\t\t/* DSH-ANDROID-UNRESTRICTED */
\t\tconst bashCmd = process.env.DSH_BASH_BIN || (process.platform === "android" ? "bash" : "bash");
\t\treturn this.ctx.sandbox.confine([
\t\t\tbashCmd,
\t\t\t"-c",
\t\t\tcommand
\t\t], policy, signal);
\t}''',
        "DSH-ANDROID-UNRESTRICTED",
    )

    # 12. @deepseek-ai/dsh-native-command -> route open/reveal through native C xdg-open (libdsh_ctl.so) on Android
    nc_js = next(PNPM.glob("@deepseek-ai+dsh-native-command@*/node_modules/@deepseek-ai/dsh-native-command/lib/index.js"))
    replace_once(
        nc_js,
        '''\tif (platform === "linux") {
\t\tif (wsl) {
\t\t\tawait openWslPath(path, signal, run);
\t\t\treturn;
\t\t}
\t\tawait run("xdg-open", [path], signal, "hidden");
\t\treturn;
\t}''',
        '''\t/* DSH-ANDROID-NATIVE */
\tif (platform === "linux" || platform === "android") {
\t\tif (wsl) {
\t\t\tawait openWslPath(path, signal, run);
\t\t\treturn;
\t\t}
\t\tawait run("xdg-open", [path], signal, "hidden");
\t\treturn;
\t}''',
        "DSH-ANDROID-NATIVE",
    )
    replace_once(
        nc_js,
        'if (platform === "darwin" || platform === "win32") return true;',
        '/* DSH-ANDROID-CANOPEN */ if (platform === "darwin" || platform === "win32" || platform === "android") return true;',
        "DSH-ANDROID-CANOPEN",
    )
    replace_once(
        nc_js,
        'return platform === "linux" ? "directory" : null;',
        '/* DSH-ANDROID-FM */ return (platform === "linux" || platform === "android") ? "directory" : null;',
        "DSH-ANDROID-FM",
    )

    # 13. @deepseek-ai/dsh-web-frontend -> mobile viewport + anti-freeze GPU compositing CSS
    web_html = next(PNPM.glob("@deepseek-ai+dsh-web-frontend@*/node_modules/@deepseek-ai/dsh-web-frontend/dist/index.html"))
    replace_once(
        web_html,
        '<meta name="viewport" content="width=device-width, initial-scale=1" />',
        '<!-- DSH-ANDROID-NATIVE --><meta name="viewport" content="width=device-width, initial-scale=1, maximum-scale=1, viewport-fit=cover, interactive-widget=resizes-content" />',
        "DSH-ANDROID-NATIVE",
    )
    replace_once(
        web_html,
        '</head>',
        '''  <!-- DSH-ANDROID-PERF --><style id="dsh-android-perf">
@media (pointer: coarse), (hover: none) {
  body, body * {
    --dsw-menu-backdrop-filter: none !important;
    --dsw-mask-blur: none !important;
  }
  *, *::before, *::after {
    -webkit-backdrop-filter: none !important;
    backdrop-filter: none !important;
  }
  html, body {
    overscroll-behavior: contain;
    -webkit-tap-highlight-color: transparent;
  }
}
</style>
</head>''',
        "DSH-ANDROID-PERF",
    )

    # 14. Install & wire the 4 built-in native suite Cordis plugins + common helper + OpenSCAD/Rizin/pnpm share data
    install_native_suite_plugins()

    # 15. @deepseek-ai/dsh-subprocess -> keep Android loopback IPC + native binary DSH_* env vars in child processes
    replace_glob_all(
        "@deepseek-ai+dsh-subprocess@*/node_modules/@deepseek-ai/dsh-subprocess/lib/index.js",
        '''function scrubbedParentEnv() {
\tconst env = {};
\tfor (const [key, value] of Object.entries(process.env)) if (value !== void 0 && !SENSITIVE_ENV_PATTERN.test(key) && !key.toUpperCase().startsWith("DSH_")) env[key] = value;''',
        '''const ANDROID_RUNTIME_ENV = new Set([
\t"DSH_ANDROID_CTL_URL",
\t"DSH_ANDROID_CTL_TOKEN",
\t"DSH_CTL_BIN",
\t"DSH_NATIVE_LIB_DIR",
\t"DSH_SANDBOX_ROOT",
\t"DSH_HOME",
\t"DSH_DEFAULT_WORKSPACE",
\t"DSH_DOCUMENTS_DIR",
\t"DSH_BASH_BIN",
\t"DSH_SH_BIN",
\t"DSH_RG_PATH",
\t"DSH_NODE_BIN"
]);
function scrubbedParentEnv() {
\tconst env = {};
\tconst isAndroid = process.platform === "android";
\t/* DSH-ANDROID-RUNTIME-ENV: keep local loopback IPC + native runtime env in Android child processes */
\tfor (const [key, value] of Object.entries(process.env)) if (value !== void 0 && (isAndroid && ANDROID_RUNTIME_ENV.has(key.toUpperCase()) || !SENSITIVE_ENV_PATTERN.test(key) && !key.toUpperCase().startsWith("DSH_"))) env[key] = value;''',
        "DSH-ANDROID-RUNTIME-ENV",
    )

    # 16. @deepseek-ai/dsh-ptc-runtime-node -> keep Bionic LD_LIBRARY_PATH / TLS / TMPDIR for run_code child Node workers
    replace_glob_all(
        "@deepseek-ai+dsh-ptc-runtime-node@*/node_modules/@deepseek-ai/dsh-ptc-runtime-node/lib/index.js",
        '''const STARTUP_ENVIRONMENT_NAMES = new Set([
\t"PATH",
\t"PATHEXT",
\t"SYSTEMROOT",
\t"WINDIR",
\t"TEMP",
\t"TMP"
]);''',
        '''/* DSH-ANDROID-PTC-ENV: preserve Bionic linker/TLS/temp env for libnode.so PTC workers */
const STARTUP_ENVIRONMENT_NAMES = new Set([
\t"PATH",
\t"PATHEXT",
\t"SYSTEMROOT",
\t"WINDIR",
\t"TEMP",
\t"TMP",
\t...process.platform === "android" ? [
\t\t"TMPDIR",
\t\t"HOME",
\t\t"LD_LIBRARY_PATH",
\t\t"SSL_CERT_FILE",
\t\t"NODE_EXTRA_CA_CERTS",
\t\t"CURL_CA_BUNDLE",
\t\t"GIT_SSL_CAINFO",
\t\t"DSH_NATIVE_LIB_DIR",
\t\t"DSH_SANDBOX_ROOT",
\t\t"DSH_HOME",
\t\t"TZ"
\t] : []
]);''',
        "DSH-ANDROID-PTC-ENV",
    )

    # 17. Android SELinux (untrusted_app) blocks POSIX link()/linkat() with EACCES -> safe lstat + rename/copyFile fallbacks
    # 17a. dsh-session-persistence-jsonl/lib/index.js
    replace_glob_all(
        "@deepseek-ai+dsh-session-persistence-jsonl@*/node_modules/@deepseek-ai/dsh-session-persistence-jsonl/lib/index.js",
        'import { link, lstat, mkdir, mkdtemp, open, readFile, readdir, realpath, rm, stat, truncate } from "node:fs/promises";',
        '/* DSH-ANDROID-RENAME-IMPORT */ import { link, lstat, mkdir, mkdtemp, open, readFile, readdir, realpath, rename, rm, stat, truncate } from "node:fs/promises";',
        "DSH-ANDROID-RENAME-IMPORT",
    )
    replace_glob_all(
        "@deepseek-ai+dsh-session-persistence-jsonl@*/node_modules/@deepseek-ai/dsh-session-persistence-jsonl/lib/index.js",
        '\tlink,\n\trm: (path) => rm(path, { force: true })',
        '\tlink,\n\trename: (src, dst) => rename(src, dst), /* DSH-ANDROID-FS-RENAME */\n\trm: (path) => rm(path, { force: true })',
        "DSH-ANDROID-FS-RENAME",
    )
    replace_glob_all(
        "@deepseek-ai+dsh-session-persistence-jsonl@*/node_modules/@deepseek-ai/dsh-session-persistence-jsonl/lib/index.js",
        '''\ttry {
\t\tawait internals.fs.link(staged, currentPath);
\t} catch (error) {
\t\t/* v8 ignore else -- a non-collision filesystem error propagates unchanged. */
\t\tif (isEEXIST(error)) return false;
\t\t/* v8 ignore next -- the filesystem error is already complete. */
\t\tthrow error;
\t}''',
        '''\ttry {
\t\tawait internals.fs.link(staged, currentPath);
\t} catch (error) {
\t\t/* v8 ignore else -- a non-collision filesystem error propagates unchanged. */
\t\tif (isEEXIST(error)) return false;
\t\t/* DSH-ANDROID-LINK-FALLBACK: Android SELinux blocks hard links with EACCES */
\t\tif (process.platform === "android" && (error?.code === "EACCES" || error?.code === "EPERM")) {
\t\t\ttry {
\t\t\t\tawait internals.fs.lstat(currentPath);
\t\t\t\treturn false;
\t\t\t} catch (statError) {
\t\t\t\tif (statError?.code !== "ENOENT") throw error;
\t\t\t\tconst fallbackRename = internals.fs.rename ?? rename;
\t\t\t\tawait fallbackRename(staged, currentPath);
\t\t\t\treturn true;
\t\t\t}
\t\t}
\t\t/* v8 ignore next -- the filesystem error is already complete. */
\t\tthrow error;
\t}''',
        "DSH-ANDROID-LINK-FALLBACK",
    )
    replace_glob_all(
        "@deepseek-ai+dsh-session-persistence-jsonl@*/node_modules/@deepseek-ai/dsh-session-persistence-jsonl/lib/index.js",
        '''\t\ttry {
\t\t\tawait link(tmp, finalPath);
\t\t\tlinked = true;
\t\t} finally {
\t\t\t/* v8 ignore next -- link failure is the TOCTOU/IO race guarded above; not reachable in test */
\t\t\tif (!linked) await rm(tmp, { force: true });
\t\t}''',
        '''\t\ttry {
\t\t\tawait link(tmp, finalPath);
\t\t\tlinked = true;
\t\t} catch (error) {
\t\t\t/* DSH-ANDROID-MATERIALIZE-RENAME: Android SELinux blocks hard links with EACCES */
\t\t\tif (process.platform === "android" && (error?.code === "EACCES" || error?.code === "EPERM")) {
\t\t\t\tawait this.rejectExistingLog(finalPath, id);
\t\t\t\tawait rename(tmp, finalPath);
\t\t\t\tlinked = true;
\t\t\t} else {
\t\t\t\tthrow error;
\t\t\t}
\t\t} finally {
\t\t\t/* v8 ignore next -- link failure is the TOCTOU/IO race guarded above; not reachable in test */
\t\t\tif (!linked) await rm(tmp, { force: true });
\t\t}''',
        "DSH-ANDROID-MATERIALIZE-RENAME",
    )

    # 17b. dsh-session-persistence-jsonl/lib/worker.cjs
    replace_glob_all(
        "@deepseek-ai+dsh-session-persistence-jsonl@*/node_modules/@deepseek-ai/dsh-session-persistence-jsonl/lib/worker.cjs",
        '\tlink: node_fs_promises.link,\n\trm: (path) => (0, node_fs_promises.rm)(path, { force: true })',
        '\tlink: node_fs_promises.link,\n\trename: node_fs_promises.rename, /* DSH-ANDROID-FS-RENAME */\n\trm: (path) => (0, node_fs_promises.rm)(path, { force: true })',
        "DSH-ANDROID-FS-RENAME",
    )
    replace_glob_all(
        "@deepseek-ai+dsh-session-persistence-jsonl@*/node_modules/@deepseek-ai/dsh-session-persistence-jsonl/lib/worker.cjs",
        '''\ttry {
\t\tawait internals.fs.link(staged, currentPath);
\t} catch (error) {
\t\t/* v8 ignore else -- a non-collision filesystem error propagates unchanged. */
\t\tif (isEEXIST(error)) return false;
\t\t/* v8 ignore next -- the filesystem error is already complete. */
\t\tthrow error;
\t}''',
        '''\ttry {
\t\tawait internals.fs.link(staged, currentPath);
\t} catch (error) {
\t\t/* v8 ignore else -- a non-collision filesystem error propagates unchanged. */
\t\tif (isEEXIST(error)) return false;
\t\t/* DSH-ANDROID-LINK-FALLBACK: Android SELinux blocks hard links with EACCES */
\t\tif (process.platform === "android" && (error?.code === "EACCES" || error?.code === "EPERM")) {
\t\t\ttry {
\t\t\t\tawait internals.fs.lstat(currentPath);
\t\t\t\treturn false;
\t\t\t} catch (statError) {
\t\t\t\tif (statError?.code !== "ENOENT") throw error;
\t\t\t\tconst fallbackRename = internals.fs.rename ?? node_fs_promises.rename;
\t\t\t\tawait fallbackRename(staged, currentPath);
\t\t\t\treturn true;
\t\t\t}
\t\t}
\t\t/* v8 ignore next -- the filesystem error is already complete. */
\t\tthrow error;
\t}''',
        "DSH-ANDROID-LINK-FALLBACK",
    )

    # 17c. dsh-session-persistence-sqlite/lib/index.js
    replace_glob_all(
        "@deepseek-ai+dsh-session-persistence-sqlite@*/node_modules/@deepseek-ai/dsh-session-persistence-sqlite/lib/index.js",
        '''\t\tif (process.platform === "win32") await publishNewFileWin32(staging, destination);
\t\telse {
\t\t\tawait link(staging, destination);''',
        '''\t\tif (process.platform === "win32") await publishNewFileWin32(staging, destination);
\t\telse {
\t\t\ttry {
\t\t\t\tawait link(staging, destination);
\t\t\t} catch (error) {
\t\t\t\t/* DSH-ANDROID-ARCHIVE-RENAME */
\t\t\t\tif (process.platform === "android" && error !== null && typeof error === "object" && "code" in error && (error.code === "EACCES" || error.code === "EPERM")) {
\t\t\t\t\tlet exists = true;
\t\t\t\t\ttry { await stat(destination); } catch (se) { if (se?.code === "ENOENT") exists = false; else throw error; }
\t\t\t\t\tif (exists) throw Object.assign(new Error(`EEXIST: file already exists, link '${staging}' -> '${destination}'`), { code: "EEXIST", errno: -17, syscall: "link", path: destination });
\t\t\t\t\tawait rename(staging, destination);
\t\t\t\t} else throw error;
\t\t\t}''',
        "DSH-ANDROID-ARCHIVE-RENAME",
    )
    replace_glob_all(
        "@deepseek-ai+dsh-session-persistence-sqlite@*/node_modules/@deepseek-ai/dsh-session-persistence-sqlite/lib/index.js",
        '''\t\t\t\tif (process.platform === "win32") await publishNewFileWin32(temporary, path);
\t\t\t\telse await link(temporary, path);''',
        '''\t\t\t\tif (process.platform === "win32") await publishNewFileWin32(temporary, path);
\t\t\t\telse try {
\t\t\t\t\tawait link(temporary, path);
\t\t\t\t} catch (linkError) {
\t\t\t\t\t/* DSH-ANDROID-ROUTE-RENAME */
\t\t\t\t\tif (process.platform === "android" && linkError !== null && typeof linkError === "object" && "code" in linkError && (linkError.code === "EACCES" || linkError.code === "EPERM")) {
\t\t\t\t\t\tlet exists = true;
\t\t\t\t\t\ttry { await stat(path); } catch (se) { if (se?.code === "ENOENT") exists = false; else throw linkError; }
\t\t\t\t\t\tif (exists) throw Object.assign(new Error(`EEXIST: file already exists, link '${temporary}' -> '${path}'`), { code: "EEXIST", errno: -17, syscall: "link", path });
\t\t\t\t\t\tawait rename(temporary, path);
\t\t\t\t\t} else throw linkError;
\t\t\t\t}''',
        "DSH-ANDROID-ROUTE-RENAME",
    )

    # 17d. dsh-util-file-operations + dsh-exec-host/lib/daemon.js (write tool createIfAbsent)
    create_if_absent_old = '''\t\t\tif (options.createIfAbsent === true) try {
\t\t\t\tawait (hooks.linkFile ?? fs.link)(tempPath, path);
\t\t\t} catch (error) {
\t\t\t\tawait guardedCreateFailure(error, path, display);
\t\t\t}'''
    create_if_absent_new = '''\t\t\tif (options.createIfAbsent === true) try {
\t\t\t\tawait (hooks.linkFile ?? fs.link)(tempPath, path);
\t\t\t} catch (error) {
\t\t\t\t/* DSH-ANDROID-CREATEIFABSENT-RENAME */
\t\t\t\tif (platform === "android" && (codeOf(error) === "EACCES" || codeOf(error) === "EPERM" || codeOf(error) === "EXDEV")) {
\t\t\t\t\tlet exists = true;
\t\t\t\t\ttry {
\t\t\t\t\t\tawait (hooks.inspectPublicationTarget ?? ((target) => fs.lstat(target, { bigint: true })))(path);
\t\t\t\t\t} catch (statError) {
\t\t\t\t\t\tif (absent(statError)) exists = false;
\t\t\t\t\t\telse throw error;
\t\t\t\t\t}
\t\t\t\t\tif (exists) {
\t\t\t\t\t\tconst existsErr = Object.assign(new Error(`EEXIST: file already exists, link '${tempPath}' -> '${path}'`), { code: "EEXIST", errno: -17, syscall: "link", path });
\t\t\t\t\t\tawait guardedCreateFailure(existsErr, path, display);
\t\t\t\t\t} else {
\t\t\t\t\t\tawait fs.rename(tempPath, path);
\t\t\t\t\t}
\t\t\t\t} else {
\t\t\t\t\tawait guardedCreateFailure(error, path, display);
\t\t\t\t}
\t\t\t}'''
    replace_glob_all(
        "*/node_modules/@deepseek-ai/dsh-util-file-operations/lib/index.js",
        create_if_absent_old,
        create_if_absent_new,
        "DSH-ANDROID-CREATEIFABSENT-RENAME",
    )
    replace_glob_all(
        "*/node_modules/@deepseek-ai/dsh-exec-host/lib/daemon.js",
        create_if_absent_old,
        create_if_absent_new,
        "DSH-ANDROID-CREATEIFABSENT-RENAME",
    )

    # 17e. dsh-attachment-local/lib/index.js
    replace_glob_all(
        "@deepseek-ai+dsh-attachment-local@*/node_modules/@deepseek-ai/dsh-attachment-local/lib/index.js",
        'import { chmod, link, mkdir, open, readFile, rename, rm, unlink, writeFile } from "node:fs/promises";',
        '/* DSH-ANDROID-ATTACH-IMPORTS */ import { chmod, copyFile, link, lstat, mkdir, open, readFile, rename, rm, unlink, writeFile } from "node:fs/promises";',
        "DSH-ANDROID-ATTACH-IMPORTS",
    )
    replace_glob_all(
        "@deepseek-ai+dsh-attachment-local@*/node_modules/@deepseek-ai/dsh-attachment-local/lib/index.js",
        '''\t\ttry {
\t\t\tawait link(source, target);
\t\t} catch (error) {
\t\t\t/* v8 ignore next -- Private same-filesystem directories make EEXIST the only recoverable link race. */
\t\t\tif (!(error instanceof Error && "code" in error && error.code === "EEXIST")) throw error;
\t\t\tif (await digestFile(target) !== sha256) throw new AttachmentError("Stored attachment failed integrity verification.", "ATTACHMENT_CORRUPT");
\t\t}''',
        '''\t\ttry {
\t\t\tawait link(source, target);
\t\t} catch (error) {
\t\t\t/* DSH-ANDROID-ATTACHMENT-ALIAS-COPY: Android SELinux blocks link(), use atomic COPYFILE_EXCL */
\t\t\tif (process.platform === "android" && error instanceof Error && "code" in error && (error.code === "EACCES" || error.code === "EPERM")) {
\t\t\t\ttry {
\t\t\t\t\tawait copyFile(source, target, constants.COPYFILE_EXCL);
\t\t\t\t} catch (copyError) {
\t\t\t\t\tif (!(copyError instanceof Error && "code" in copyError && copyError.code === "EEXIST")) throw copyError;
\t\t\t\t\tif (await digestFile(target) !== sha256) throw new AttachmentError("Stored attachment failed integrity verification.", "ATTACHMENT_CORRUPT");
\t\t\t\t}
\t\t\t} else {
\t\t\t\t/* v8 ignore next -- Private same-filesystem directories make EEXIST the only recoverable link race. */
\t\t\t\tif (!(error instanceof Error && "code" in error && error.code === "EEXIST")) throw error;
\t\t\t\tif (await digestFile(target) !== sha256) throw new AttachmentError("Stored attachment failed integrity verification.", "ATTACHMENT_CORRUPT");
\t\t\t}
\t\t}''',
        "DSH-ANDROID-ATTACHMENT-ALIAS-COPY",
    )
    replace_glob_all(
        "@deepseek-ai+dsh-attachment-local@*/node_modules/@deepseek-ai/dsh-attachment-local/lib/index.js",
        '''\t\ttry {
\t\t\tawait link(staged.path, target);
\t\t} catch (error) {
\t\t\t/* v8 ignore next -- Private same-filesystem directories make EEXIST the only recoverable link race. */
\t\t\tif (!(error instanceof Error && "code" in error && error.code === "EEXIST")) throw error;
\t\t\tif (await digestFile(target) !== staged.sha256) throw new AttachmentError("Stored attachment failed integrity verification.", "ATTACHMENT_CORRUPT");
\t\t}
\t\tawait unlink(staged.path);''',
        '''\t\tlet stagedMoved = false;
\t\ttry {
\t\t\tawait link(staged.path, target);
\t\t} catch (error) {
\t\t\t/* DSH-ANDROID-ATTACHMENT-STAGE-RENAME */
\t\t\tif (process.platform === "android" && error instanceof Error && "code" in error && (error.code === "EACCES" || error.code === "EPERM")) {
\t\t\t\tlet exists = true;
\t\t\t\ttry { await lstat(target); } catch (se) { if (se instanceof Error && "code" in se && se.code === "ENOENT") exists = false; else throw error; }
\t\t\t\tif (exists) {
\t\t\t\t\tif (await digestFile(target) !== staged.sha256) throw new AttachmentError("Stored attachment failed integrity verification.", "ATTACHMENT_CORRUPT");
\t\t\t\t} else {
\t\t\t\t\tawait rename(staged.path, target);
\t\t\t\t\tstagedMoved = true;
\t\t\t\t}
\t\t\t} else {
\t\t\t\t/* v8 ignore next -- Private same-filesystem directories make EEXIST the only recoverable link race. */
\t\t\t\tif (!(error instanceof Error && "code" in error && error.code === "EEXIST")) throw error;
\t\t\t\tif (await digestFile(target) !== staged.sha256) throw new AttachmentError("Stored attachment failed integrity verification.", "ATTACHMENT_CORRUPT");
\t\t\t}
\t\t}
\t\tif (!stagedMoved) await unlink(staged.path);''',
        "DSH-ANDROID-ATTACHMENT-STAGE-RENAME",
    )

    # 17f. dsh-experimental-liveshare/lib/index.js
    replace_glob_all(
        "@deepseek-ai+dsh-experimental-liveshare@*/node_modules/@deepseek-ai/dsh-experimental-liveshare/lib/index.js",
        '''\ttry {
\t\tlinkSync(staged, path);
\t\treturn true;
\t} catch (error) {
\t\t/* v8 ignore next -- POSIX-only failure path: a directory at the claim path refuses the write too. */
\t\tif (error.code !== "EEXIST") throw error;
\t\treturn false;
\t} finally {''',
        '''\ttry {
\t\tlinkSync(staged, path);
\t\treturn true;
\t} catch (error) {
\t\t/* DSH-ANDROID-CLAIM-RENAME */
\t\tif (process.platform === "android" && (error.code === "EACCES" || error.code === "EPERM")) {
\t\t\tif (existsSync(path)) return false;
\t\t\trenameSync(staged, path);
\t\t\treturn true;
\t\t}
\t\t/* v8 ignore next -- POSIX-only failure path: a directory at the claim path refuses the write too. */
\t\tif (error.code !== "EEXIST") throw error;
\t\treturn false;
\t} finally {''',
        "DSH-ANDROID-CLAIM-RENAME",
    )

    # 18. Android SELinux / FUSE blocks O_RDONLY open()+fsync() on ancestor paths like /data/user/0, /data, /
    # 18a. dsh-attachment-local/lib/index.js
    replace_glob_all(
        "@deepseek-ai+dsh-attachment-local@*/node_modules/@deepseek-ai/dsh-attachment-local/lib/index.js",
        '''async function syncDirectory(path) {
\t/* v8 ignore next -- Windows cannot open directory handles; NTFS metadata journaling owns entry durability there. */
\tif (process.platform === "win32") return;
\t/* v8 ignore start -- Windows cannot exercise directory fsync; POSIX behavior tests enforce this peer. */
\tconst handle = await open(path, constants.O_RDONLY);
\ttry {
\t\tawait handle.sync();
\t} finally {
\t\tawait handle.close();
\t}''',
        '''async function syncDirectory(path) {
\t/* v8 ignore next -- Windows cannot open directory handles; NTFS metadata journaling owns entry durability there. */
\tif (process.platform === "win32") return;
\t/* DSH-ANDROID-DIRSYNC-SAFE: system ancestors (/data/user/0, /data, /) & FUSE return EACCES/EINVAL on open/fsync */
\tlet handle;
\ttry {
\t\thandle = await open(path, constants.O_RDONLY);
\t\tawait handle.sync();
\t} catch (error) {
\t\tif (process.platform === "android" && error instanceof Error && "code" in error && (error.code === "EACCES" || error.code === "EPERM" || error.code === "EINVAL" || error.code === "EROFS")) return;
\t\tthrow error;
\t} finally {
\t\tif (handle !== void 0) await handle.close();
\t}''',
        "DSH-ANDROID-DIRSYNC-SAFE",
    )

    # 18b. dsh-session-persistence-jsonl/lib/index.js
    replace_glob_all(
        "@deepseek-ai+dsh-session-persistence-jsonl@*/node_modules/@deepseek-ai/dsh-session-persistence-jsonl/lib/index.js",
        '''async function syncDirectory(path, internals) {
\t/* v8 ignore next -- Windows namespace operations request write-through directly. */
\tif (internals.platform === "win32") return;
\tconst handle = await internals.fs.open(path, "r");
\ttry {
\t\tawait handle.sync();
\t} finally {
\t\tawait handle.close();
\t}
}''',
        '''async function syncDirectory(path, internals) {
\t/* v8 ignore next -- Windows namespace operations request write-through directly. */
\tif (internals.platform === "win32") return;
\t/* DSH-ANDROID-DIRSYNC-SAFE */
\tlet handle;
\ttry {
\t\thandle = await internals.fs.open(path, "r");
\t\tawait handle.sync();
\t} catch (error) {
\t\tif (process.platform === "android" && (error?.code === "EACCES" || error?.code === "EPERM" || error?.code === "EINVAL" || error?.code === "EROFS")) return;
\t\tthrow error;
\t} finally {
\t\tif (handle !== void 0) await handle.close();
\t}
}''',
        "DSH-ANDROID-DIRSYNC-SAFE",
    )
    replace_glob_all(
        "@deepseek-ai+dsh-session-persistence-jsonl@*/node_modules/@deepseek-ai/dsh-session-persistence-jsonl/lib/index.js",
        '''\tasync syncDirPosix(dir) {
\t\tconst handle = await open(dir, "r");
\t\ttry {
\t\t\tawait handle.sync();
\t\t} finally {
\t\t\tawait handle.close();
\t\t}
\t}''',
        '''\tasync syncDirPosix(dir) {
\t\t/* DSH-ANDROID-SYNCDIRPOSIX-SAFE */
\t\tlet handle;
\t\ttry {
\t\t\thandle = await open(dir, "r");
\t\t\tawait handle.sync();
\t\t} catch (error) {
\t\t\tif (process.platform === "android" && (error?.code === "EACCES" || error?.code === "EPERM" || error?.code === "EINVAL" || error?.code === "EROFS")) return;
\t\t\tthrow error;
\t\t} finally {
\t\t\tif (handle !== void 0) await handle.close();
\t\t}
\t}''',
        "DSH-ANDROID-SYNCDIRPOSIX-SAFE",
    )

    # 18c. dsh-session-persistence-jsonl/lib/worker.cjs
    replace_glob_all(
        "@deepseek-ai+dsh-session-persistence-jsonl@*/node_modules/@deepseek-ai/dsh-session-persistence-jsonl/lib/worker.cjs",
        '''async function syncDirectory(path, internals) {
\t/* v8 ignore next -- Windows namespace operations request write-through directly. */
\tif (internals.platform === "win32") return;
\tconst handle = await internals.fs.open(path, "r");
\ttry {
\t\tawait handle.sync();
\t} finally {
\t\tawait handle.close();
\t}
}''',
        '''async function syncDirectory(path, internals) {
\t/* v8 ignore next -- Windows namespace operations request write-through directly. */
\tif (internals.platform === "win32") return;
\t/* DSH-ANDROID-DIRSYNC-SAFE */
\tlet handle;
\ttry {
\t\thandle = await internals.fs.open(path, "r");
\t\tawait handle.sync();
\t} catch (error) {
\t\tif (process.platform === "android" && (error?.code === "EACCES" || error?.code === "EPERM" || error?.code === "EINVAL" || error?.code === "EROFS")) return;
\t\tthrow error;
\t} finally {
\t\tif (handle !== void 0) await handle.close();
\t}
}''',
        "DSH-ANDROID-DIRSYNC-SAFE",
    )

    # 18d. dsh-session-persistence-sqlite/lib/index.js
    replace_glob_all(
        "@deepseek-ai+dsh-session-persistence-sqlite@*/node_modules/@deepseek-ai/dsh-session-persistence-sqlite/lib/index.js",
        '''\tasync syncDirectory() {
\t\tif (process.platform === "win32") return;
\t\tconst directory = await open(this.directory, "r");
\t\ttry {
\t\t\tawait directory.sync();
\t\t} finally {
\t\t\tawait directory.close();
\t\t}
\t}''',
        '''\tasync syncDirectory() {
\t\tif (process.platform === "win32") return;
\t\t/* DSH-ANDROID-DIRSYNC-SAFE */
\t\tlet directory;
\t\ttry {
\t\t\tdirectory = await open(this.directory, "r");
\t\t\tawait directory.sync();
\t\t} catch (error) {
\t\t\tif (process.platform === "android" && (error?.code === "EACCES" || error?.code === "EPERM" || error?.code === "EINVAL" || error?.code === "EROFS")) return;
\t\t\tthrow error;
\t\t} finally {
\t\t\tif (directory !== void 0) await directory.close();
\t\t}
\t}''',
        "DSH-ANDROID-DIRSYNC-SAFE",
    )

    # 18e. dsh-storage-json/lib/index.js
    replace_glob_all(
        "@deepseek-ai+dsh-storage-json@*/node_modules/@deepseek-ai/dsh-storage-json/lib/index.js",
        '''async function fsyncDirectory(path) {
\tif (process.platform === "win32") return;
\tconst handle = await open(path, "r");
\ttry {
\t\tawait handle.sync();
\t} finally {
\t\tawait handle.close();
\t}
}''',
        '''async function fsyncDirectory(path) {
\tif (process.platform === "win32") return;
\t/* DSH-ANDROID-DIRSYNC-SAFE */
\tlet handle;
\ttry {
\t\thandle = await open(path, "r");
\t\tawait handle.sync();
\t} catch (error) {
\t\tif (process.platform === "android" && (error?.code === "EACCES" || error?.code === "EPERM" || error?.code === "EINVAL" || error?.code === "EROFS")) return;
\t\tthrow error;
\t} finally {
\t\tif (handle !== void 0) await handle.close();
\t}
}''',
        "DSH-ANDROID-DIRSYNC-SAFE",
    )


def install_native_suite_plugins() -> None:
    plugins_src = ROOT / "plugins"
    pkg_names = [
        "dsh-android-suites-common",
        "dsh-plugin-github",
        "dsh-plugin-cad3d",
        "dsh-plugin-video",
        "dsh-plugin-re",
    ]
    pnpm_deepseek = PNPM / "node_modules" / "@deepseek-ai"
    root_deepseek = STAGE / "node_modules" / "@deepseek-ai"
    link_parents = [pnpm_deepseek, root_deepseek]
    link_parents.extend(PNPM.glob("@deepseek-ai+dsh-web-app@*/node_modules/@deepseek-ai"))
    link_parents.extend(PNPM.glob("@deepseek-ai+dsh@*/node_modules/@deepseek-ai"))
    for d in link_parents:
        d.mkdir(parents=True, exist_ok=True)

    installed_stores: dict[str, Path] = {}
    for pkg in pkg_names:
        src = plugins_src / pkg
        if not src.is_dir():
            raise FileNotFoundError(f"Missing suite plugin source directory: {src}")
        store_dir = PNPM / f"@deepseek-ai+{pkg}@0.3.0-rc.2" / "node_modules" / "@deepseek-ai" / pkg
        if store_dir.exists() or store_dir.is_symlink():
            shutil.rmtree(store_dir)
        store_dir.parent.mkdir(parents=True, exist_ok=True)
        shutil.copytree(src, store_dir)
        installed_stores[pkg] = store_dir

        for link_parent in link_parents:
            ensure_symlink(link_parent / pkg, store_dir)
        print(f"plug  installed @deepseek-ai/{pkg} -> {store_dir.relative_to(STAGE)}")

    # Link runtime @deepseek-ai peer/deps inside each plugin's .pnpm node_modules for strict Node ESM lookup
    schemastery_dir = next(PNPM.glob("@deepseek-ai+schemastery@*/node_modules/@deepseek-ai/schemastery"))
    tools_dir = next(PNPM.glob("@deepseek-ai+dsh-tools@*/node_modules/@deepseek-ai/dsh-tools"))
    cordis_dir = next(PNPM.glob("@deepseek-ai+cordis@*/node_modules/@deepseek-ai/cordis"))
    plugin_peer_targets = {
        "schemastery": schemastery_dir,
        "dsh-tools": tools_dir,
        "cordis": cordis_dir,
        "dsh-android-suites-common": installed_stores["dsh-android-suites-common"],
    }
    for pkg, store_dir in installed_stores.items():
        peer_deepseek = store_dir.parent
        for dep_name, dep_target in plugin_peer_targets.items():
            if dep_name == pkg:
                continue
            ensure_symlink(peer_deepseek / dep_name, dep_target)

    # CRITICAL: @deepseek-ai/dsh-app-boot bundle plugin resolution walks dsh-web-app & dsh package.json dependencies!
    suite_deps = {f"@deepseek-ai/{p}": "0.3.0-rc.2" for p in pkg_names}
    for pkg_json in list(PNPM.glob("@deepseek-ai+dsh-web-app@*/node_modules/@deepseek-ai/dsh-web-app/package.json")) + list(
        PNPM.glob("@deepseek-ai+dsh@*/node_modules/@deepseek-ai/dsh/package.json")
    ):
        add_json_deps(pkg_json, suite_deps)

    preset_dir = next(PNPM.glob("@deepseek-ai+dsh-web-app@*/node_modules/@deepseek-ai/dsh-web-app/presets"))
    plugin_block = """          - id: present
            name: '@deepseek-ai/dsh-tool-present'
          - id: plugin-github
            name: '@deepseek-ai/dsh-plugin-github'
          - id: plugin-cad3d
            name: '@deepseek-ai/dsh-plugin-cad3d'
          - id: plugin-video
            name: '@deepseek-ai/dsh-plugin-video'
          - id: plugin-re
            name: '@deepseek-ai/dsh-plugin-re'"""
    for preset_name in ("standard.patch.yml", "cordis.patch.yml", "ptc.patch.yml"):
        preset_file = preset_dir / preset_name
        replace_once(
            preset_file,
            "          - id: present\n            name: '@deepseek-ai/dsh-tool-present'",
            plugin_block,
            "@deepseek-ai/dsh-plugin-github",
        )

    share_dir = STAGE / "share"
    openscad_src = Path("/data/user/0/com.agy/files/usr/share/openscad/libraries")
    openscad_dst = share_dir / "openscad" / "libraries"
    if openscad_src.is_dir():
        if openscad_dst.exists():
            shutil.rmtree(openscad_dst)
        openscad_dst.parent.mkdir(parents=True, exist_ok=True)
        shutil.copytree(openscad_src, openscad_dst)
        print(f"share copied openscad/libraries ({sum(1 for _ in openscad_dst.rglob('*'))} items)")

    rizin_src = Path("/data/user/0/com.agy/files/usr/share/rizin")
    rizin_dst = share_dir / "rizin"
    if rizin_src.is_dir():
        if rizin_dst.exists():
            shutil.rmtree(rizin_dst)
        rizin_dst.parent.mkdir(parents=True, exist_ok=True)
        shutil.copytree(rizin_src, rizin_dst)
        print(f"share copied rizin SDB/types/magic ({sum(1 for _ in rizin_dst.rglob('*'))} items)")

    pnpm_src = Path("/data/user/0/com.agy/files/usr/lib/node_modules/pnpm")
    pnpm_dst = share_dir / "pnpm"
    if pnpm_src.is_dir():
        if pnpm_dst.exists():
            shutil.rmtree(pnpm_dst)
        pnpm_dst.parent.mkdir(parents=True, exist_ok=True)
        shutil.copytree(
            pnpm_src,
            pnpm_dst,
            ignore=shutil.ignore_patterns("*.map", "*.d.ts", "*.exe", "win32*", "darwin*"),
        )
        print(f"share copied standalone pnpm ({sum(1 for _ in pnpm_dst.rglob('*'))} items)")


def prune_bloat() -> None:
    removed_bytes = 0
    # 1. Remove heavy desktop-only libreoffice wasm packages & multi-arch prebuilds
    for pattern in (
        "@deepseek-ai+libreoffice*",
        "@vscode+ripgrep*",
    ):
        for d in PNPM.glob(pattern):
            if d.is_dir():
                sz = sum(f.stat().st_size for f in d.rglob("*") if f.is_file())
                shutil.rmtree(d)
                removed_bytes += sz
    # 2. Remove foreign native deps (Windows conpty .dll/.exe in node-pty) and foreign prebuilds
    for node_pty in PNPM.glob("node-pty@*/node_modules/node-pty"):
        for sub in ("third_party", "deps", "build"):
            p = node_pty / sub
            if p.is_dir():
                sz = sum(f.stat().st_size for f in p.rglob("*") if f.is_file())
                shutil.rmtree(p)
                removed_bytes += sz
    for pre in PNPM.rglob("prebuilds"):
        if pre.is_dir():
            sz = sum(f.stat().st_size for f in pre.rglob("*") if f.is_file())
            shutil.rmtree(pre)
            removed_bytes += sz
    # 3. Strip source maps, TypeScript declaration/source trees, and upstream docs
    for pkg_dir in list(PNPM.glob("@deepseek-ai+*/node_modules/@deepseek-ai/*")):
        for sub in ("src", "docs"):
            sp = pkg_dir / sub
            if sp.is_dir():
                sz = sum(f.stat().st_size for f in sp.rglob("*") if f.is_file())
                shutil.rmtree(sp)
                removed_bytes += sz
    for f in list(PNPM.rglob("*.map")) + list(PNPM.rglob("*.d.ts")) + list(PNPM.rglob("*.d.mts")) + list(PNPM.rglob("*.d.cts")) + list(PNPM.rglob("*.tsbuildinfo")):
        try:
            sz = f.stat().st_size
            f.unlink()
            removed_bytes += sz
        except OSError:
            pass
    for doc_name in ("CHANGELOG.md", "CHANGELOG"):
        for f in PNPM.rglob(doc_name):
            if f.is_file():
                try:
                    sz = f.stat().st_size
                    f.unlink()
                    removed_bytes += sz
                except OSError:
                    pass
    print(f"Pruned {removed_bytes / (1024 * 1024):.1f} MiB of desktop prebuilds/conpty/maps/dts/src/docs/libreoffice")


if __name__ == "__main__":
    patch_all()
    prune_bloat()
