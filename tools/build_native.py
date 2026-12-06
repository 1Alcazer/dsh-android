#!/usr/bin/env python3
"""Compile native ARM64 Bionic N-API addons and stage W^X-compliant jniLibs for DSH v0.2.3-alpha.3."""

from __future__ import annotations

import os
from pathlib import Path
import re
import shutil
import struct
import subprocess

ROOT = Path(__file__).resolve().parent.parent
SCRATCH = ROOT.parent
UPSTREAM = SCRATCH / "deepseek-harness"
STAGE = ROOT / "stage-dsh"
NATIVE_SRC = ROOT / "native-src"
NATIVE_BUILD = ROOT / "native-build"
JNI_DIR = ROOT / "android" / "app" / "src" / "main" / "jniLibs" / "arm64-v8a"
PREFIX = Path("/data/user/0/com.agy/files/usr")

SONAME_RENAMES: list[tuple[bytes, bytes]] = [
    (b"libz.so.1", b"libz-1.so"),
    (b"libcrypto.so.3", b"libcrypto-3.so"),
    (b"libssl.so.3", b"libssl-3.so"),
    (b"libicudata.so.79", b"libicudata-79.so"),
    (b"libicui18n.so.79", b"libicui18n-79.so"),
    (b"libicuuc.so.79", b"libicuuc-79.so"),
    (b"libreadline.so.8", b"libreadline-8.so"),
    (b"libncursesw.so.6", b"libncursesw-6.so"),
]

for old_s, new_s in SONAME_RENAMES:
    assert len(old_s) == len(new_s), f"length mismatch: {old_s!r} vs {new_s!r}"

RUNPATH_PAT = re.compile(
    rb"(?:\$ORIGIN(?:/\.\./lib)?:?|/data/(?:data|user/0)/com\.(?:termux|agy)/+files/[^\x00:]+:?)+"
)


def run(cmd: list[str], cwd: Path | None = None, env: dict[str, str] | None = None) -> None:
    print("+", " ".join(cmd), flush=True)
    subprocess.run(cmd, cwd=cwd, env=env, check=True)


def patch_elf(path: Path) -> None:
    """Strip debug symbols and patch .dynstr SONAME/NEEDED/RUNPATH entries in-place."""
    subprocess.run(["llvm-strip", "--strip-unneeded", str(path)], check=False)
    data = bytearray(path.read_bytes())
    if data[:4] != b"\x7fELF" or data[4] != 2:
        raise RuntimeError(f"{path} is not ELF64")

    e_phoff = struct.unpack_from("<Q", data, 32)[0]
    e_phentsize, e_phnum = struct.unpack_from("<HH", data, 54)
    loads: list[tuple[int, int, int]] = []
    dyn_off = dyn_sz = 0
    for i in range(e_phnum):
        off = e_phoff + i * e_phentsize
        p_type, _flags, p_offset, p_vaddr, _paddr, p_filesz, _memsz, _align = struct.unpack_from(
            "<IIQQQQQQ", data, off
        )
        if p_type == 1:
            loads.append((p_vaddr, p_offset, p_filesz))
        elif p_type == 2:
            dyn_off, dyn_sz = p_offset, p_filesz

    def vaddr_to_off(vaddr: int) -> int | None:
        for va, fo, fs in loads:
            if va <= vaddr < va + fs:
                return fo + (vaddr - va)
        return None

    dynstr_off = dynstr_sz = None
    if dyn_off and dyn_sz:
        strtab_va = strsz = 0
        for pos in range(dyn_off, dyn_off + dyn_sz, 16):
            d_tag, d_val = struct.unpack_from("<qQ", data, pos)
            if d_tag == 0:
                break
            if d_tag == 5:
                strtab_va = d_val
            elif d_tag == 10:
                strsz = d_val
        if strtab_va and strsz:
            dynstr_off = vaddr_to_off(strtab_va)
            dynstr_sz = strsz

    if dynstr_off is None or dynstr_sz is None:
        return

    blob = bytes(data[dynstr_off : dynstr_off + dynstr_sz])
    out = bytearray()
    idx = 0
    while idx < len(blob):
        nul = blob.find(b"\x00", idx)
        if nul == -1:
            out.extend(blob[idx:])
            break
        entry = blob[idx:nul]
        replaced = entry
        for old_s, new_s in SONAME_RENAMES:
            if replaced == old_s:
                replaced = new_s
                break
        if b"/data/" in replaced and RUNPATH_PAT.fullmatch(replaced):
            replaced = b"$ORIGIN" + b"\x00" * (len(replaced) - len(b"$ORIGIN"))
        if len(replaced) != len(entry):
            raise RuntimeError(f"ELF .dynstr size changed for {path}: {entry!r} -> {replaced!r}")
        out.extend(replaced)
        out.append(0)
        idx = nul + 1

    assert len(out) == len(blob)
    data[dynstr_off : dynstr_off + dynstr_sz] = out
    path.write_bytes(data)


def compile_addons() -> None:
    NATIVE_BUILD.mkdir(parents=True, exist_ok=True)
    JNI_DIR.mkdir(parents=True, exist_ok=True)
    node_inc = str(PREFIX / "include" / "node")
    napi_inc = str(NATIVE_BUILD / "napi-inc")
    if not (Path(napi_inc) / "napi.h").is_file():
        raise RuntimeError(f"missing node-addon-api headers in {napi_inc}")

    common_link = ["-Wl,-z,max-page-size=16384"]

    # 1. @deepseek-ai/node-addon-system async flock (N-API v8)
    flock_c = UPSTREAM / "native" / "system" / "packages" / "entry" / "src" / "flock.c"
    flock_so = JNI_DIR / "libdsh_flock.so"
    run(
        [
            "clang",
            "-std=c11",
            "-O3",
            "-march=armv8.1-a",
            "-fPIC",
            "-shared",
            "-Wall",
            "-Wextra",
            "-DNAPI_VERSION=8",
            "-I",
            node_inc,
            *common_link,
            "-o",
            str(flock_so),
            str(flock_c),
        ]
    )

    # 2. @deepseek-ai/node-addon-system landlock-run executable
    ll_c = UPSTREAM / "native" / "system" / "packages" / "entry" / "src" / "main.c"
    ll_so = JNI_DIR / "libdsh_landlock_run.so"
    run(
        [
            "clang",
            "-std=c11",
            "-O3",
            "-march=armv8.1-a",
            "-fPIE",
            "-pie",
            "-Wall",
            "-Wextra",
            *common_link,
            "-o",
            str(ll_so),
            str(ll_c),
        ]
    )

    # 3. node-pty 1.2.0-beta.15 forkpty C++20 N-API addon
    pty_cc = next((STAGE / "node_modules" / ".pnpm").glob("node-pty@*/node_modules/node-pty/src/unix/pty.cc"))
    pty_so = JNI_DIR / "libdsh_pty.so"
    run(
        [
            "clang++",
            "-std=c++20",
            "-O3",
            "-march=armv8.1-a",
            "-fPIC",
            "-shared",
            "-fexceptions",
            "-DNAPI_VERSION=8",
            "-Wno-deprecated-declarations",
            "-I",
            node_inc,
            "-I",
            napi_inc,
            *common_link,
            "-o",
            str(pty_so),
            str(pty_cc),
        ]
    )

    # 4. node-addon-require-builtin N-API v9 (precompiled into native-build)
    rb_src = NATIVE_BUILD / "libdsh_require_builtin.so"
    if not rb_src.is_file():
        raise RuntimeError(f"missing compiled {rb_src}")
    shutil.copy2(rb_src, JNI_DIR / "libdsh_require_builtin.so")

    # 5. koffi 3.1.1 C/ARM64-asm dynamic FFI addon
    koffi_src = NATIVE_SRC / "koffi-src" / "build" / "koffi" / "android_arm64" / "v26.14.0_native" / "Release" / "Output" / "koffi.node"
    if not koffi_src.is_file():
        raise RuntimeError(f"missing compiled {koffi_src}")
    shutil.copy2(koffi_src, JNI_DIR / "libdsh_koffi.so")

    for p in (flock_so, ll_so, pty_so, JNI_DIR / "libdsh_require_builtin.so", JNI_DIR / "libdsh_koffi.so"):
        subprocess.run(["llvm-strip", "--strip-unneeded", str(p)], check=False)
        p.chmod(0o755)


def stage_bionic_runtime() -> None:
    JNI_DIR.mkdir(parents=True, exist_ok=True)
    execs = {
        PREFIX / "bin" / "node": "libnode.so",
        PREFIX / "bin" / "bash": "libbash.so",
        PREFIX / "bin" / "git": "libgit.so",
        PREFIX / "libexec" / "git-core" / "git-remote-http": "libgit-remote-http.so",
        PREFIX / "bin" / "rg": "librg.so",
        PREFIX / "bin" / "qjs": "libqjs_cli.so",
    }
    sys_libs = {"libc.so", "libm.so", "libdl.so", "liblog.so", "libandroid.so", "libz.so"}
    rename_map = {old.decode(): new.decode() for old, new in SONAME_RENAMES}

    # Resolve full DT_NEEDED closure automatically
    queue: list[Path] = [Path(os.path.realpath(p)) for p in execs]
    seen_libs: set[str] = set()
    lib_files: dict[str, Path] = {}
    while queue:
        cur = queue.pop(0)
        out = subprocess.check_output(["llvm-readelf", "-d", str(cur)], text=True, stderr=subprocess.DEVNULL)
        for m in re.finditer(r"\(NEEDED\)\s+Shared library: \[([^\]]+)\]", out):
            lib = m.group(1)
            if lib in sys_libs or lib in seen_libs:
                continue
            seen_libs.add(lib)
            src = PREFIX / "lib" / lib
            if not src.exists():
                raise RuntimeError(f"missing shared library dependency {src} required by {cur}")
            real = Path(os.path.realpath(src))
            target_name = rename_map.get(lib, lib)
            lib_files[target_name] = real
            queue.append(real)

    for src, dst_name in execs.items():
        dst = JNI_DIR / dst_name
        shutil.copy2(Path(os.path.realpath(src)), dst)
        patch_elf(dst)
        dst.chmod(0o755)

    for dst_name, src in sorted(lib_files.items()):
        dst = JNI_DIR / dst_name
        shutil.copy2(src, dst)
        patch_elf(dst)
        dst.chmod(0o755)

    # Also copy git templates
    tpl_src = PREFIX / "share" / "git-core" / "templates"
    tpl_dst = ROOT / "android" / "app" / "src" / "main" / "assets" / "git-templates"
    if tpl_src.is_dir():
        if tpl_dst.exists():
            shutil.rmtree(tpl_dst)
        shutil.copytree(tpl_src, tpl_dst)

    print(f"Staged {len(execs)} binaries, 5 N-API/native addons, and {len(lib_files)} shared libs into {JNI_DIR}")


def verify_jni_tree() -> None:
    available = {p.name for p in JNI_DIR.glob("*.so")}
    sys_libs = {"libc.so", "libm.so", "libdl.so", "liblog.so", "libandroid.so", "libz.so"}
    for p in sorted(JNI_DIR.glob("*.so")):
        out = subprocess.check_output(["llvm-readelf", "-d", str(p)], text=True, stderr=subprocess.DEVNULL)
        for m in re.finditer(r"\(NEEDED\)\s+Shared library: \[([^\]]+)\]", out):
            need = m.group(1)
            if need not in sys_libs and need not in available:
                raise RuntimeError(f"Unresolved DT_NEEDED {need} in {p.name}")
    # Smoke-test patched libnode.so loading ALL 4 N-API addons directly from JNI_DIR!
    env = os.environ.copy()
    env["LD_LIBRARY_PATH"] = str(JNI_DIR)
    env["DSH_NATIVE_LIB_DIR"] = str(JNI_DIR)
    probe_js = r"""
    const fs = require('fs');
    const dir = process.env.DSH_NATIVE_LIB_DIR;
    const load = (name) => {
      const m = { exports: {} };
      process.dlopen(m, dir + '/' + name);
      return m.exports;
    };
    const rb = load('libdsh_require_builtin.so');
    console.log('rb esm:', typeof rb.requireBuiltin('internal/modules/esm/loader'), 'realm:', typeof rb.requireBuiltin('internal/bootstrap/realm')?.internalBinding('modules'));
    const fl = load('libdsh_flock.so');
    console.log('flock:', Object.keys(fl));
    const pty = load('libdsh_pty.so');
    console.log('pty:', Object.keys(pty));
    const kf = load('libdsh_koffi.so');
    console.log('koffi:', kf.version, typeof kf.load);
    """
    res = subprocess.run([str(JNI_DIR / "libnode.so"), "--input-type=commonjs", "-e", probe_js], env=env, text=True, capture_output=True)
    print(res.stdout.strip())
    if res.returncode != 0:
        print(res.stderr)
        raise RuntimeError(f"libnode.so smoke check failed (rc={res.returncode})")
    ll_res = subprocess.run([str(JNI_DIR / "libdsh_landlock_run.so"), "--probe"], env=env, text=True, capture_output=True)
    print(f"landlock-run probe rc={ll_res.returncode}: {ll_res.stderr.strip()}")
    rg_res = subprocess.run([str(JNI_DIR / "librg.so"), "--version"], env=env, text=True, capture_output=True)
    print("rg:", rg_res.stdout.splitlines()[0] if rg_res.stdout else rg_res.stderr)
    git_res = subprocess.run([str(JNI_DIR / "libgit.so"), "--version"], env=env, text=True, capture_output=True)
    print("git:", git_res.stdout.strip())
    bash_res = subprocess.run([str(JNI_DIR / "libbash.so"), "-c", "echo BASH_OK:$BASH_VERSION"], env=env, text=True, capture_output=True)
    print("bash:", bash_res.stdout.strip())


if __name__ == "__main__":
    compile_addons()
    stage_bionic_runtime()
    verify_jni_tree()
