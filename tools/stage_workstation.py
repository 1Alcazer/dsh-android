#!/usr/bin/env python3
"""
Stage extra native ARM64 Bionic workstation CLI tools, compile C++ host/CAD tools,
stage full GitHub / 3D CAD / Video Editing / Reverse Engineering binary closures,
and verify W^X-compliant lib*.so names, equal-length SONAME/NEEDED/.dynstr patching,
16 KB ELF LOAD alignment, and live execution under LD_LIBRARY_PATH.
"""

from __future__ import annotations

import os
from pathlib import Path
import re
import shutil
import struct
import subprocess

ROOT = Path(__file__).resolve().parent.parent
APP_MAIN = ROOT / "android" / "app" / "src" / "main"
JNI_DIR = APP_MAIN / "jniLibs" / "arm64-v8a"
CPP_DIR = APP_MAIN / "cpp"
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
    (b"libbusybox.so.1.38.0", b"libbusybox_1_38_0.so"),
    (b"libbz2.so.1.0", b"libbz2_1_0.so"),
    (b"libzstd.so.1", b"libzstd_1.so"),
    (b"libavcodec.so.63", b"libavcodec_63.so"),
    (b"libavdevice.so.63", b"libavdevice_63.so"),
    (b"libavfilter.so.12", b"libavfilter_12.so"),
    (b"libavformat.so.63", b"libavformat_63.so"),
    (b"libavutil.so.61", b"libavutil_61.so"),
    (b"libbluray.so.4", b"libbluray_4.so"),
    (b"libcairo.so.2", b"libcairo_2.so"),
    (b"libcom_err.so.3", b"libcom_err_3.so"),
    (b"libdvdnav.so.4", b"libdvdnav_4.so"),
    (b"libdvdread.so.8", b"libdvdread_8.so"),
    (b"libexpat.so.1", b"libexpat_1.so"),
    (b"libglib-2.0.so.0", b"libglib-2.0_0.so"),
    (b"libgssapi_krb5.so.2", b"libgssapi_krb5_2.so"),
    (b"libk5crypto.so.3", b"libk5crypto_3.so"),
    (b"libkrb5.so.3", b"libkrb5_3.so"),
    (b"libkrb5support.so.0", b"libkrb5support_0.so"),
    (b"liblzma.so.5", b"liblzma_5.so"),
    (b"libplacebo.so.387", b"libplacebo_387.so"),
    (b"libswresample.so.7", b"libswresample_7.so"),
    (b"libswscale.so.10", b"libswscale_10.so"),
    (b"libudfread.so.3", b"libudfread_3.so"),
    (b"libvo-amrwbenc.so.0", b"libvo-amrwbenc_0.so"),
    (b"libvpx.so.12", b"libvpx_12.so"),
    (b"libx264.so.164", b"libx264_164.so"),
    (b"libxml2.so.16", b"libxml2_16.so"),
    (b"libxvidcore.so.4", b"libxvidcore_4.so"),
    (b"libxxhash.so.0", b"libxxhash_0.so"),
]

for old_s, new_s in SONAME_RENAMES:
    assert len(old_s) == len(new_s), f"SONAME length mismatch: {old_s!r} vs {new_s!r}"

RUNPATH_PAT = re.compile(
    rb"(?:\$ORIGIN(?:/\.\./lib)?:?|/data/(?:data|user/0)/com\.(?:termux|agy)/+files/[^\x00:]+:?)+"
)


def patch_elf(path: Path) -> None:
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


def compile_native_binaries() -> None:
    JNI_DIR.mkdir(parents=True, exist_ok=True)
    host_src = CPP_DIR / "dsh_android_host.c"
    host_dst = JNI_DIR / "libdsh_android_host.so"
    subprocess.run(
        [
            "clang",
            "-shared",
            "-fPIC",
            "-O2",
            "-march=armv8.1-a",
            "-Wl,-z,max-page-size=16384",
            "-Wl,-rpath,$ORIGIN",
            str(host_src),
            "-llog",
            "-o",
            str(host_dst),
        ],
        check=True,
    )
    patch_elf(host_dst)
    host_dst.chmod(0o755)
    print(f"Compiled & patched {host_dst.name}")

    cad_src = CPP_DIR / "dsh_cad_convert.cpp"
    cad_dst = JNI_DIR / "libdsh_cad_convert.so"
    subprocess.run(
        [
            "clang++",
            "-std=c++17",
            "-O2",
            "-march=armv8.1-a",
            f"-I{PREFIX / 'include'}",
            f"-L{PREFIX / 'lib'}",
            "-lassimp",
            "-Wl,-z,max-page-size=16384",
            "-Wl,-rpath,$ORIGIN",
            str(cad_src),
            "-o",
            str(cad_dst),
        ],
        check=True,
    )
    patch_elf(cad_dst)
    cad_dst.chmod(0o755)
    print(f"Compiled & patched {cad_dst.name}")

    ctl_src = CPP_DIR / "dsh_ctl.c"
    ctl_dst = JNI_DIR / "libdsh_ctl.so"
    subprocess.run(
        [
            "clang",
            "-std=c11",
            "-O2",
            "-march=armv8.1-a",
            "-fPIE",
            "-pie",
            "-Wl,-z,max-page-size=16384",
            str(ctl_src),
            "-o",
            str(ctl_dst),
        ],
        check=True,
    )
    patch_elf(ctl_dst)
    ctl_dst.chmod(0o755)
    print(f"Compiled & patched {ctl_dst.name}")


def stage_workstation() -> None:
    JNI_DIR.mkdir(parents=True, exist_ok=True)
    execs = {
        # Base UNIX workstation
        PREFIX / "bin" / "busybox": "libbusybox_cli.so",
        PREFIX / "bin" / "curl": "libcurl_cli.so",
        PREFIX / "bin" / "sqlite3": "libsqlite3_cli.so",
        PREFIX / "bin" / "jq": "libjq_cli.so",
        PREFIX / "bin" / "zip": "libzip_cli.so",
        PREFIX / "bin" / "unzip": "libunzip_cli.so",
        PREFIX / "bin" / "adb": "libadb.so",
        # GitHub & SSH native suite
        PREFIX / "bin" / "gh": "libgh_cli.so",
        PREFIX / "bin" / "ssh": "libssh_cli.so",
        PREFIX / "bin" / "ssh-keygen": "libssh_keygen.so",
        PREFIX / "bin" / "scp": "libscp_cli.so",
        PREFIX / "bin" / "sftp": "libsftp_cli.so",
        # Video editing suite
        PREFIX / "bin" / "ffmpeg": "libffmpeg_cli.so",
        PREFIX / "bin" / "ffprobe": "libffprobe_cli.so",
        # 3D CAD suite
        PREFIX / "bin" / "openscad": "libopenscad_cli.so",
        # Reverse engineering suite
        PREFIX / "bin" / "rizin": "librizin_cli.so",
        PREFIX / "bin" / "rz-bin": "librz_bin_cli.so",
        PREFIX / "bin" / "rz-asm": "librz_asm_cli.so",
        PREFIX / "bin" / "rz-diff": "librz_diff_cli.so",
        PREFIX / "bin" / "rz-ax": "librz_ax_cli.so",
        PREFIX / "bin" / "rz-find": "librz_find_cli.so",
        PREFIX / "bin" / "rz-hash": "librz_hash_cli.so",
        PREFIX / "bin" / "yara": "libyara_cli.so",
    }
    for src in execs:
        if not src.exists():
            raise FileNotFoundError(f"Missing workstation/suite binary: {src}")

    sys_libs = {"libc.so", "libm.so", "libdl.so", "liblog.so", "libandroid.so", "libz.so", "libvulkan.so", "libmediandk.so", "libjnigraphics.so", "libaaudio.so", "libOpenSLES.so"}
    rename_map = {old.decode(): new.decode() for old, new in SONAME_RENAMES}

    queue: list[Path] = [Path(os.path.realpath(p)) for p in execs]
    queue.append(JNI_DIR / "libdsh_cad_convert.so")
    seen: set[str] = set()
    lib_files: dict[str, Path] = {}
    while queue:
        cur = queue.pop(0)
        out = subprocess.check_output(["llvm-readelf", "-d", str(cur)], text=True, stderr=subprocess.DEVNULL)
        for m in re.finditer(r"\(NEEDED\)\s+Shared library: \[([^\]]+)\]", out):
            lib = m.group(1)
            if lib in sys_libs or lib in seen:
                continue
            seen.add(lib)
            src = PREFIX / "lib" / lib
            if not src.exists():
                raise RuntimeError(f"Missing shared library {src} required by {cur}")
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

    print(
        f"Staged {len(execs)} workstation/suite binaries + compiled native tools "
        f"and verified {len(lib_files)} shared libs into {JNI_DIR}"
    )


def verify_all() -> None:
    available = {p.name for p in JNI_DIR.glob("*.so")}
    sys_libs = {"libc.so", "libm.so", "libdl.so", "liblog.so", "libandroid.so", "libz.so", "libvulkan.so", "libmediandk.so", "libjnigraphics.so", "libaaudio.so", "libOpenSLES.so"}
    bad_align: list[str] = []
    for p in sorted(JNI_DIR.glob("*.so")):
        out = subprocess.check_output(["llvm-readelf", "-d", str(p)], text=True, stderr=subprocess.DEVNULL)
        for m in re.finditer(r"\(NEEDED\)\s+Shared library: \[([^\]]+)\]", out):
            need = m.group(1)
            if need not in sys_libs and need not in available:
                raise RuntimeError(f"Unresolved DT_NEEDED {need} in {p.name}")
        ph = subprocess.check_output(["llvm-readelf", "-lW", str(p)], text=True, stderr=subprocess.DEVNULL)
        for line in ph.splitlines():
            if line.strip().startswith("LOAD"):
                align = int(line.split()[-1], 16)
                if align < 0x4000:
                    bad_align.append(f"{p.name}: LOAD p_align={hex(align)}")
    if bad_align:
        raise RuntimeError("16KB ELF alignment failure:\n" + "\n".join(bad_align))

    env = os.environ.copy()
    env["LD_LIBRARY_PATH"] = str(JNI_DIR)
    checks = (
        (["libcurl_cli.so", "--version"], 0),
        (["libsqlite3_cli.so", "--version"], 0),
        (["libjq_cli.so", "--version"], 0),
        (["libzip_cli.so", "-v"], 0),
        (["libunzip_cli.so", "-v"], 0),
        (["libadb.so", "--version"], 0),
        (["libgh_cli.so", "--version"], 0),
        (["libssh_cli.so", "-V"], 0),
        (["libffmpeg_cli.so", "-version"], 0),
        (["libffprobe_cli.so", "-version"], 0),
        (["libopenscad_cli.so", "--version"], 0),
        (["libdsh_cad_convert.so", "formats"], 0),
        (["librizin_cli.so", "-v"], 0),
        (["librz_bin_cli.so", "-v"], 0),
        (["libyara_cli.so", "-v"], 0),
    )
    for args, expected_rc in checks:
        res = subprocess.run([str(JNI_DIR / args[0]), *args[1:]], env=env, text=True, capture_output=True)
        first = (res.stdout or res.stderr).splitlines()[0] if (res.stdout or res.stderr) else ""
        if res.returncode != expected_rc:
            raise RuntimeError(f"{args} failed rc={res.returncode}: {res.stdout}\n{res.stderr}")
        print(f"PASS {args[0]}: {first}")

    tmp_bb = ROOT / "tmp-bb-verify"
    if tmp_bb.exists():
        shutil.rmtree(tmp_bb)
    tmp_bb.mkdir()
    try:
        (tmp_bb / "busybox").symlink_to(JNI_DIR / "libbusybox_cli.so")
        (tmp_bb / "awk").symlink_to(JNI_DIR / "libbusybox_cli.so")
        res1 = subprocess.run([str(tmp_bb / "busybox"), "--help"], env=env, text=True, capture_output=True)
        res2 = subprocess.run([str(tmp_bb / "awk"), 'BEGIN{print "BB_AWK_OK"}'], env=env, text=True, capture_output=True)
        if res1.returncode != 0 or "BB_AWK_OK" not in res2.stdout:
            raise RuntimeError(f"busybox dispatch failed: {res1.stderr} / {res2.stdout} {res2.stderr}")
        print(f"PASS libbusybox_cli.so: {res1.stdout.splitlines()[0]} + {res2.stdout.strip()}")
    finally:
        shutil.rmtree(tmp_bb, ignore_errors=True)


if __name__ == "__main__":
    compile_native_binaries()
    stage_workstation()
    verify_all()
