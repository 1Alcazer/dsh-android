#!/usr/bin/env python3
"""
End-to-end verification of the packed assets/dsh-engine.tar.gz payload + native
Bionic ARM64 jniLibs/arm64-v8a binaries + libnode.so live server boot.
"""

from __future__ import annotations

import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tarfile
import time
import urllib.request
import http.cookiejar

ROOT = Path(__file__).resolve().parent.parent
ASSETS = ROOT / "android" / "app" / "src" / "main" / "assets"
JNI_ARM64 = ROOT / "android" / "app" / "src" / "main" / "jniLibs" / "arm64-v8a"
TMP_ROOT = Path("/data/user/0/com.agy/files/usr/tmp/dsh-e2e-verify")


def run_verify() -> None:
    if TMP_ROOT.exists():
        shutil.rmtree(TMP_ROOT)
    engine_dir = TMP_ROOT / "dsh-engine"
    home_dir = TMP_ROOT / "dsh-home"
    bin_dir = TMP_ROOT / "bin"
    cache_dir = TMP_ROOT / "compile-cache"
    work_dir = TMP_ROOT / "workspace"
    for d in (engine_dir, home_dir, bin_dir, cache_dir, work_dir):
        d.mkdir(parents=True, exist_ok=True)

    # 1. Verify manifest + sha256 + extract tar.gz cleanly
    manifest = json.loads((ASSETS / "dsh-engine.manifest.json").read_text(encoding="utf-8"))
    tar_path = ASSETS / "dsh-engine.tar.gz"
    sha = hashlib.sha256()
    with open(tar_path, "rb") as fh:
        while chunk := fh.read(1024 * 1024):
            sha.update(chunk)
    assert sha.hexdigest() == manifest["sha256"], "Manifest SHA-256 mismatch!"

    t0 = time.monotonic()
    with tarfile.open(tar_path, "r:gz") as tf:
        tf.extractall(engine_dir, filter="fully_trusted")
    extract_ms = int((time.monotonic() - t0) * 1000)
    bin_js = engine_dir / manifest["entry"]
    assert bin_js.is_file(), f"Missing extracted entry: {bin_js}"
    print(f"1. Extracted {manifest['entries']} entries ({manifest['symlinks']} symlinks) in {extract_ms}ms cleanly.")

    # 2. Prepare native Bionic tool symlinks mirroring NativeBridge.nativeEnsureSymlinks
    git_core = bin_dir / "git-core"
    git_core.mkdir(exist_ok=True)
    for name, so in (
        ("bash", "libbash.so"),
        ("git", "libgit.so"),
        ("rg", "librg.so"),
        ("qjs", "libqjs_cli.so"),
        ("node", "libnode.so"),
        ("landlock-run", "libdsh_landlock_run.so"),
        ("busybox", "libbusybox_cli.so"),
        ("awk", "libbusybox_cli.so"),
        ("curl", "libcurl_cli.so"),
        ("sqlite3", "libsqlite3_cli.so"),
        ("jq", "libjq_cli.so"),
        ("zip", "libzip_cli.so"),
        ("unzip", "libunzip_cli.so"),
        ("adb", "libadb.so"),
        ("dsh-ctl", "libdsh_ctl.so"),
        ("xdg-open", "libdsh_ctl.so"),
    ):
        os.symlink(JNI_ARM64 / so, bin_dir / name)
    for name, so in (
        ("git", "libgit.so"),
        ("git-upload-pack", "libgit.so"),
        ("git-receive-pack", "libgit.so"),
        ("git-remote-http", "libgit-remote-http.so"),
        ("git-remote-https", "libgit-remote-http.so"),
    ):
        os.symlink(JNI_ARM64 / so, git_core / name)

    env = os.environ.copy()
    env.update({
        "HOME": str(home_dir),
        "DSH_HOME": str(home_dir),
        "DSH_NATIVE_LIB_DIR": str(JNI_ARM64),
        "DSH_RG_PATH": str(JNI_ARM64 / "librg.so"),
        "DSH_BASH_BIN": str(bin_dir / "bash"),
        "DSH_SH_BIN": "/system/bin/sh",
        "DSH_DEFAULT_WORKSPACE": str(work_dir),
        "DSH_DOCUMENTS_DIR": str(work_dir),
        "LD_LIBRARY_PATH": str(JNI_ARM64),
        "PATH": f"{bin_dir}:{JNI_ARM64}:{env.get('PATH', '')}",
        "GIT_EXEC_PATH": str(git_core),
        "GIT_TEMPLATE_DIR": str(ASSETS / "git-templates"),
        "GIT_CONFIG_NOSYSTEM": "1",
        "NODE_COMPILE_CACHE": str(cache_dir),
        "DSH_STAGE_DIR": str(engine_dir),
        "DSH_TELEMETRY_DISABLED": "1",
        "DSH_PERMISSION_MODE": "danger-full-access",
        "DSH_ANDROID_UNRESTRICTED": "1",
    })

    # 3. Verify all native Bionic subsystems on extracted tree
    verify_js = ROOT / "tools" / "verify_subsystems.mjs"
    subprocess.run(
        [str(JNI_ARM64 / "libnode.so"), str(verify_js)],
        check=True,
        env=env,
    )
    print("2. verify_subsystems.mjs PASSED on extracted engine + jniLibs.")

    # 3b. Verify unrestricted Android sandbox-local & dsh-native-command patches + workstation CLI
    sandbox_test = """
    import assert from 'node:assert/strict';
    import { readdirSync } from 'node:fs';
    import { join } from 'node:path';
    import { pathToFileURL } from 'node:url';
    const pnpm = join(process.env.DSH_STAGE_DIR, 'node_modules', '.pnpm');
    const cordisPkg = readdirSync(pnpm).find((d) => d.startsWith('@deepseek-ai+cordis@'));
    const sbPkg = readdirSync(pnpm).find((d) => d.startsWith('@deepseek-ai+dsh-sandbox-local@'));
    const ncPkg = readdirSync(pnpm).find((d) => d.startsWith('@deepseek-ai+dsh-native-command@'));
    const { Context } = await import(pathToFileURL(join(pnpm, cordisPkg, 'node_modules/@deepseek-ai/cordis/lib/index.js')).href);
    const { LocalSandboxProvider } = await import(pathToFileURL(join(pnpm, sbPkg, 'node_modules/@deepseek-ai/dsh-sandbox-local/lib/index.js')).href);
    const { canOpenNativePath, nativeFileManager } = await import(pathToFileURL(join(pnpm, ncPkg, 'node_modules/@deepseek-ai/dsh-native-command/lib/index.js')).href);
    const ctx = new Context();
    await ctx.plugin(LocalSandboxProvider);
    const res = await ctx.sandbox.confine(['bash', '-c', 'echo OK'], { mode: 'workspace-write', workspaceRoot: process.env.DSH_STAGE_DIR });
    assert.deepEqual(res.argv, ['bash', '-c', 'echo OK']);
    assert.equal(canOpenNativePath(), true);
    assert.equal(nativeFileManager(), 'directory');
    await ctx.fiber.dispose();
    console.log('SANDBOX_ANDROID_UNRESTRICTED_OK');
    """
    subprocess.run(
        [str(JNI_ARM64 / "libnode.so"), "--input-type=module", "-e", sandbox_test],
        check=True,
        env=env,
    )
    subprocess.run([str(bin_dir / "dsh-ctl"), "--help"], check=True, env=env, stdout=subprocess.DEVNULL)
    subprocess.run([str(bin_dir / "awk"), 'BEGIN{print "AWK_SYMLINK_OK"}'], check=True, env=env)
    subprocess.run([str(bin_dir / "adb"), "--version"], check=True, env=env, stdout=subprocess.DEVNULL)
    print("2b. Unrestricted sandbox-local, xdg-open/nativeFileManager, dsh-ctl, awk, and adb PASSED.")

    # 4. Boot live `dsh web --no-open --host 127.0.0.1 --port 0`
    t_boot = time.monotonic()
    proc = subprocess.Popen(
        [
            str(JNI_ARM64 / "libnode.so"),
            "--max-old-space-size=1024",
            "--no-warnings",
            str(bin_js),
            "web",
            "--no-open",
            "--host", "127.0.0.1",
            "--port", "0",
        ],
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        cwd=str(work_dir),
        env=env,
    )
    entry_url = None
    lines = []
    try:
        assert proc.stdout is not None
        deadline = time.monotonic() + 30.0
        while time.monotonic() < deadline:
            line = proc.stdout.readline()
            if not line:
                break
            lines.append(line.rstrip())
            if "http://127.0.0.1:" in line:
                for tok in line.split():
                    if tok.startswith("http://127.0.0.1:"):
                        entry_url = tok.strip()
                        if "token=" in entry_url:
                            break
                if entry_url and "token=" in entry_url:
                    break
        assert entry_url, f"Server did not emit loopback URL. Logs:\n" + "\n".join(lines[-20:])
        ready_ms = int((time.monotonic() - t_boot) * 1000)
        redacted = entry_url.split("token=")[0] + ("token=[REDACTED]" if "token=" in entry_url else "")
        print(f"3. Live boot READY in {ready_ms}ms at {redacted}")

        cj = http.cookiejar.CookieJar()
        opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(cj))
        with opener.open(entry_url, timeout=10) as resp:
            html = resp.read().decode("utf-8", errors="replace")
            assert resp.status == 200
            assert "__DSH_BOOT__" in html
            assert "0.2.3-alpha.3" in html
            assert "dsh-android-perf" in html
            assert "interactive-widget=resizes-content" in html
            print(f"4. GET / 200 OK ({len(html)} bytes, cookies={len(cj)}, __DSH_BOOT__ + 0.2.3-alpha.3 + dsh-android-perf)")
        base_url = entry_url.split("?", 1)[0]
        manifest_url = base_url.rstrip("/") + "/manifest.webmanifest"
        with opener.open(manifest_url, timeout=10) as resp:
            manifest_body = resp.read().decode("utf-8", errors="replace")
            assert resp.status == 200
            assert "DeepSeek" in manifest_body or "dsh" in manifest_body.lower()
            print(f"5. GET /manifest.webmanifest 200 OK ({len(manifest_body)} bytes)")
    finally:
        proc.terminate()
        try:
            proc.wait(timeout=5)
        except subprocess.TimeoutExpired:
            proc.kill()
        shutil.rmtree(TMP_ROOT, ignore_errors=True)


if __name__ == "__main__":
    run_verify()
