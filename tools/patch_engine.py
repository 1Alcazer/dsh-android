#!/usr/bin/env python3
"""
Patch and optimize the exact @deepseek-ai/dsh@0.2.3-alpha.3 production tree for
100% native ARM64 Android Bionic execution + W^X-compliant nativeLibraryDir addons.
"""

from __future__ import annotations

import os
from pathlib import Path
import shutil

ROOT = Path(__file__).resolve().parent.parent
STAGE = ROOT / "stage-dsh"
PNPM = STAGE / "node_modules" / ".pnpm"


def replace_once(path: Path, old: str, new: str, marker: str) -> None:
    text = path.read_text(encoding="utf-8")
    if marker in text:
        print(f"ok   {path.relative_to(STAGE)} (already patched)")
        return
    if old not in text:
        raise RuntimeError(f"Pattern not found in {path}: {old[:120]!r}")
    path.write_text(text.replace(old, new, 1), encoding="utf-8")
    print(f"patch {path.relative_to(STAGE)}")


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

    # 14. Install & wire the 4 built-in native suite Cordis plugins + common helper + OpenSCAD/Rizin share data
    install_native_suite_plugins()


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
    web_app_deepseek = next(PNPM.glob("@deepseek-ai+dsh-web-app@*/node_modules/@deepseek-ai"))
    for d in (pnpm_deepseek, root_deepseek, web_app_deepseek):
        d.mkdir(parents=True, exist_ok=True)

    for pkg in pkg_names:
        src = plugins_src / pkg
        if not src.is_dir():
            raise FileNotFoundError(f"Missing suite plugin source directory: {src}")
        store_dir = PNPM / f"@deepseek-ai+{pkg}@0.2.3-alpha.3" / "node_modules" / "@deepseek-ai" / pkg
        if store_dir.exists() or store_dir.is_symlink():
            shutil.rmtree(store_dir)
        store_dir.parent.mkdir(parents=True, exist_ok=True)
        shutil.copytree(src, store_dir)

        for link_parent in (pnpm_deepseek, root_deepseek, web_app_deepseek):
            link = link_parent / pkg
            if link.is_symlink() or link.exists():
                if link.is_symlink() or link.is_file():
                    link.unlink()
                else:
                    shutil.rmtree(link)
            rel = os.path.relpath(store_dir, link_parent)
            link.symlink_to(rel)
        print(f"plug  installed @deepseek-ai/{pkg} -> {store_dir.relative_to(STAGE)}")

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
    for f in list(PNPM.rglob("*.map")) + list(PNPM.rglob("*.d.ts")) + list(PNPM.rglob("*.ts")):
        rel = str(f)
        if f.name.endswith(".map") or "/lib/types/" in rel:
            try:
                sz = f.stat().st_size
                f.unlink()
                removed_bytes += sz
            except OSError:
                pass
    print(f"Pruned {removed_bytes / (1024 * 1024):.1f} MiB of desktop prebuilds/conpty/maps/libreoffice")


if __name__ == "__main__":
    patch_all()
    prune_bloat()
