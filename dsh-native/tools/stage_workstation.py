#!/usr/bin/env python3
"""
Stage self-contained ARM64 native workstation binaries (`jniLibs/arm64-v8a/lib*.so`)
and compressed runtime support assets (`assets/workstation.tar.gz`, `assets/web/`)
for Android W^X (`targetSdkVersion >= 29`) compliance.
"""
import os
import re
import shutil
import struct
import subprocess
import tarfile
import tempfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
USR = "/data/user/0/com.agy/files/usr"
JNI_DIR = os.path.join(ROOT, "app", "src", "main", "jniLibs", "arm64-v8a")
ASSETS_DIR = os.path.join(ROOT, "app", "src", "main", "assets")
WEB_SRC = "/data/user/0/com.agy/files/.gemini/antigravity-app/brain/ceb7f9b0-394f-41d6-9d61-bc0d0380a29e/scratch/dsh-pkgs/dsh-web-frontend/package/dist"

SONAME_RENAMES = {
    b"libz.so.1": b"libz-1.so",
    b"libcrypto.so.3": b"libcrypto-3.so",
    b"libssl.so.3": b"libssl-3.so",
    b"libreadline.so.8": b"libreadline-8.so",
    b"libncursesw.so.6": b"libncursesw-6.so",
    b"libc++_shared.so": b"libcpp_shared.so",
}

EXECUTABLES = {
    f"{USR}/bin/bash": "libbash.so",
    f"{USR}/bin/git": "libgit.so",
    f"{USR}/libexec/git-core/git-remote-http": "libgit-remote-http.so",
    f"{USR}/bin/rg": "librg.so",
    f"{USR}/bin/curl": "libcurl_cli.so",
    f"{USR}/bin/qjs": "libqjs_cli.so",
}

SHARED_LIBS = [
    "libsqlite3.so",
    "libqjs.so",
    "libssl.so.3",
    "libcrypto.so.3",
    "libcurl.so",
    "libreadline.so.8",
    "libncursesw.so.6",
    "libiconv.so",
    "libpcre2-8.so",
    "libssh2.so",
    "libnghttp2.so",
    "libnghttp3.so",
    "libngtcp2.so",
    "libngtcp2_crypto_ossl.so",
    "libandroid-support.so",
    "libz.so.1",
]

RUNPATH_RE = re.compile(
    rb"^/data/(?:data|user/0)/com\.(?:termux|agy)/+files/usr/lib"
    rb"(?::/data/(?:data|user/0)/com\.(?:termux|agy)/+files/usr/lib)*$"
)


def android_lib_name(orig: str) -> str:
    renamed = SONAME_RENAMES.get(orig.encode("ascii"))
    if renamed:
        return renamed.decode("ascii")
    return orig


def patch_elf_file(path: str) -> tuple[int, int]:
    """Strip debug sections cleanly, then patch ELF64 .dynstr SONAME/NEEDED/RUNPATH entries."""
    subprocess.run(["llvm-strip", "--strip-unneeded", path], check=False)
    data = bytearray(open(path, "rb").read())
    if data[:4] != b"\x7fELF" or data[4] != 2:
        raise RuntimeError(f"{path} is not ELF64")

    # Locate section headers to find SHT_STRTAB (.dynstr)
    e_shoff = struct.unpack_from("<Q", data, 40)[0]
    e_shentsize, e_shnum, e_shstrndx = struct.unpack_from("<HHH", data, 58)

    # Also find PT_DYNAMIC -> DT_STRTAB / DT_STRSZ as primary authority
    e_phoff = struct.unpack_from("<Q", data, 32)[0]
    e_phentsize, e_phnum = struct.unpack_from("<HH", data, 54)

    loads = []
    dyn_off = dyn_sz = 0
    for i in range(e_phnum):
        off = e_phoff + i * e_phentsize
        p_type, p_flags, p_offset, p_vaddr, _, p_filesz, p_memsz, _ = struct.unpack_from("<IIQQQQQQ", data, off)
        if p_type == 1:  # PT_LOAD
            loads.append((p_vaddr, p_offset, p_filesz))
        elif p_type == 2:  # PT_DYNAMIC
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
            if d_tag == 5:  # DT_STRTAB
                strtab_va = d_val
            elif d_tag == 10:  # DT_STRSZ
                strsz = d_val
        if strtab_va and strsz:
            dynstr_off = vaddr_to_off(strtab_va)
            dynstr_sz = strsz

    if dynstr_off is None:
        # Fallback to section table named .dynstr
        shstr_off = struct.unpack_from("<Q", data, e_shoff + e_shstrndx * e_shentsize + 24)[0]
        for i in range(e_shnum):
            sh = e_shoff + i * e_shentsize
            sh_name, sh_type, _, _, sh_offset, sh_size = struct.unpack_from("<IIQQQQ", data, sh)
            if sh_type == 3:
                end = data.find(b"\x00", shstr_off + sh_name)
                if data[shstr_off + sh_name:end] == b".dynstr":
                    dynstr_off, dynstr_sz = sh_offset, sh_size
                    break

    if dynstr_off is None or dynstr_sz is None:
        raise RuntimeError(f"Could not find .dynstr in {path}")

    table = bytearray(data[dynstr_off : dynstr_off + dynstr_sz])
    soname_patches = 0
    runpath_patches = 0

    pos = 0
    while pos < len(table):
        nul = table.find(b"\x00", pos)
        if nul == -1:
            break
        entry = bytes(table[pos:nul])
        if entry in SONAME_RENAMES:
            repl = SONAME_RENAMES[entry]
            assert len(repl) <= len(entry)
            table[pos : pos + len(repl)] = repl
            table[pos + len(repl) : nul] = b"\x00" * (len(entry) - len(repl))
            soname_patches += 1
        elif RUNPATH_RE.match(entry):
            repl = b"$ORIGIN"
            assert len(repl) <= len(entry)
            table[pos : pos + len(repl)] = repl
            table[pos + len(repl) : nul] = b"\x00" * (len(entry) - len(repl))
            runpath_patches += 1
        pos = nul + 1

    data[dynstr_off : dynstr_off + dynstr_sz] = table
    with open(path, "wb") as fp:
        fp.write(data)
    os.chmod(path, 0o755)
    return soname_patches, runpath_patches


def build_ca_bundle() -> bytes:
    certs = []
    seen = set()
    cert_dirs = [
        "/apex/com.android.conscrypt/cacerts",
        "/system/etc/security/cacerts",
    ]
    for d in cert_dirs:
        if not os.path.isdir(d):
            continue
        for fn in sorted(os.listdir(d)):
            p = os.path.join(d, fn)
            if not os.path.isfile(p):
                continue
            try:
                raw = open(p, "rb").read()
                m = re.search(
                    rb"-----BEGIN CERTIFICATE-----.*?-----END CERTIFICATE-----",
                    raw,
                    re.DOTALL,
                )
                if m:
                    pem = m.group(0).strip() + b"\n"
                    if pem not in seen:
                        seen.add(pem)
                        certs.append(pem)
            except OSError:
                pass
    termux_pem = f"{USR}/etc/tls/cert.pem"
    if not certs and os.path.isfile(termux_pem):
        return open(termux_pem, "rb").read()
    print(f"Merged {len(certs)} unique root CA certs into workstation bundle")
    return b"\n".join(certs)


def build_workstation_tar(out_tar: str) -> None:
    os.makedirs(os.path.dirname(out_tar), exist_ok=True)
    ca_bytes = build_ca_bundle()
    git_tpl_dir = f"{USR}/share/git-core/templates"
    git_core_dir = f"{USR}/libexec/git-core"

    with tarfile.open(out_tar, "w:gz") as tf:
        # 1. Unified CA cert bundle
        ti = tarfile.TarInfo("etc/tls/cert.pem")
        ti.size = len(ca_bytes)
        ti.mode = 0o644
        tf.addfile(ti, fileobj=__import__("io").BytesIO(ca_bytes))

        # 2. Git templates
        if os.path.isdir(git_tpl_dir):
            for dirpath, _, filenames in os.walk(git_tpl_dir):
                for fn in sorted(filenames):
                    src = os.path.join(dirpath, fn)
                    rel = os.path.relpath(src, USR)
                    tf.add(src, arcname=rel)

        # 3. Git shell helper scripts (tiny, non-ELF)
        if os.path.isdir(git_core_dir):
            for fn in sorted(os.listdir(git_core_dir)):
                p = os.path.join(git_core_dir, fn)
                if not os.path.isfile(p) or os.path.islink(p):
                    continue
                with open(p, "rb") as fp:
                    head = fp.read(4)
                if head != b"\x7fELF":
                    tf.add(p, arcname=f"libexec/git-core/{fn}")


def copy_web_assets() -> None:
    web_out = os.path.join(ASSETS_DIR, "web")
    if os.path.isdir(web_out):
        shutil.rmtree(web_out)
    fonts_out = os.path.join(web_out, "assets", "fonts")
    os.makedirs(fonts_out, exist_ok=True)

    fonts_in = os.path.join(WEB_SRC, "assets", "fonts")
    if os.path.isdir(fonts_in):
        for fn in sorted(os.listdir(fonts_in)):
            if fn.endswith(".woff2"):
                shutil.copy2(os.path.join(fonts_in, fn), os.path.join(fonts_out, fn))

    for icon in ("favicon-dark.svg", "favicon.svg", "icon-192.png", "icon-512.png", "apple-touch-icon.png"):
        src = os.path.join(WEB_SRC, icon)
        if os.path.isfile(src):
            shutil.copy2(src, os.path.join(web_out, icon))

    # Sync Android launcher icon from official DSH icon if present
    res_dir = os.path.join(ROOT, "app", "src", "main", "res")
    icon512 = os.path.join(WEB_SRC, "icon-512.png")
    if os.path.isfile(icon512):
        for mip in ("mipmap-hdpi", "mipmap-xhdpi", "mipmap-xxhdpi", "mipmap-xxxhdpi"):
            d = os.path.join(res_dir, mip)
            if os.path.isdir(d):
                dst = os.path.join(d, "ic_launcher.png")
                if os.path.isfile(dst):
                    shutil.copy2(os.path.join(WEB_SRC, "icon-192.png") if mip != "mipmap-xxxhdpi" else icon512, dst)


def verify_isolated_exec() -> None:
    """Verify patched ELFs run with env -i LD_LIBRARY_PATH=$JNI_DIR (zero Termux/AGY dependency)."""
    checks = [
        ("libbash.so", ["--version"], "GNU bash"),
        ("libgit.so", ["--version"], "git version"),
        ("librg.so", ["--version"], "ripgrep"),
        ("libcurl_cli.so", ["--version"], "curl "),
        ("libqjs_cli.so", ["-e", "print('QJS_OK_' + (21*2))"], "QJS_OK_42"),
    ]
    with tempfile.TemporaryDirectory() as tmp:
        # Copy patched files into neutral /tmp path so RUNPATH=$ORIGIN is genuinely tested
        for fn in os.listdir(JNI_DIR):
            if fn.endswith(".so") and fn != "libdshnative.so":
                shutil.copy2(os.path.join(JNI_DIR, fn), os.path.join(tmp, fn))
        clean_env = {"PATH": "/system/bin", "LD_LIBRARY_PATH": tmp}
        for bin_name, args, expect in checks:
            res = subprocess.run(
                [os.path.join(tmp, bin_name), *args],
                env=clean_env,
                capture_output=True,
                text=True,
                timeout=5,
            )
            out = (res.stdout or "") + (res.stderr or "")
            if res.returncode != 0 or expect not in out:
                raise RuntimeError(f"Isolated exec FAILED for {bin_name}: rc={res.returncode} out={out[:240]}")
            print(f"ISOLATED_OK {bin_name}: {out.splitlines()[0]}")


def main() -> None:
    os.makedirs(JNI_DIR, exist_ok=True)
    os.makedirs(ASSETS_DIR, exist_ok=True)

    # Remove stale staged workstation libs (keep libdshnative.so if already built)
    expected_so = set(EXECUTABLES.values()) | {android_lib_name(l) for l in SHARED_LIBS}
    total_bytes = 0

    for src, dst_name in EXECUTABLES.items():
        if not os.path.isfile(src):
            raise FileNotFoundError(f"Missing binary: {src}")
        dst = os.path.join(JNI_DIR, dst_name)
        shutil.copy2(os.path.realpath(src), dst)
        sp, rp = patch_elf_file(dst)
        sz = os.path.getsize(dst)
        total_bytes += sz
        print(f"BIN {dst_name:24s} {sz:8d}B  soname_fixes={sp} runpath_fixes={rp}")

    for lib in SHARED_LIBS:
        src = os.path.join(USR, "lib", lib)
        if not os.path.exists(src):
            raise FileNotFoundError(f"Missing shared lib: {src}")
        dst_name = android_lib_name(lib)
        dst = os.path.join(JNI_DIR, dst_name)
        shutil.copy2(os.path.realpath(src), dst)
        sp, rp = patch_elf_file(dst)
        sz = os.path.getsize(dst)
        total_bytes += sz
        print(f"LIB {dst_name:24s} {sz:8d}B  soname_fixes={sp} runpath_fixes={rp}")

    # Verify zero leftover non-.so NEEDED entries
    for fn in sorted(expected_so):
        p = os.path.join(JNI_DIR, fn)
        d_out = subprocess.check_output(["llvm-readelf", "-d", p], text=True)
        for line in d_out.splitlines():
            if "(NEEDED)" in line and "[" in line:
                dep = line.split("[")[1].split("]")[0]
                if not dep.endswith(".so"):
                    raise RuntimeError(f"{fn} still depends on non-.so: {dep}")
            if ("(RUNPATH)" in line or "(RPATH)" in line) and "[" in line:
                rp = line.split("[")[1].split("]")[0]
                if "$ORIGIN" not in rp:
                    raise RuntimeError(f"{fn} still has non-$ORIGIN RUNPATH: {rp}")

    build_workstation_tar(os.path.join(ASSETS_DIR, "workstation.tar.gz"))
    copy_web_assets()
    verify_isolated_exec()
    print(f"STAGE_WORKSTATION_OK total_elf_bytes={total_bytes} ({total_bytes / (1024*1024):.2f} MB)")


if __name__ == "__main__":
    main()
