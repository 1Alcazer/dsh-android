#!/usr/bin/env python3
"""
Compile, DEX, package, align, sign, and verify DeepSeek Harness Android ARM64 APK
matching @deepseek-ai/dsh@0.2.3-alpha.3 with authentic launcher/boot assets and
full native Bionic suites.
"""

from __future__ import annotations

import os
from pathlib import Path
import shutil
import struct
import subprocess
import time
import zipfile

ROOT = Path(__file__).resolve().parent.parent
ANDROID = ROOT / "android"
APP_MAIN = ANDROID / "app" / "src" / "main"
RES_DIR = APP_MAIN / "res"
SRC_DIR = APP_MAIN / "java"
ASSETS_DIR = APP_MAIN / "assets"
JNI_ARM64 = APP_MAIN / "jniLibs" / "arm64-v8a"
MANIFEST = APP_MAIN / "AndroidManifest.xml"

BUILD_DIR = ROOT / "build" / "apk"
DIST_DIR = ROOT / "dist"
OUTPUT_APK = DIST_DIR / "DSH-Android-0.2.3-alpha.3-arm64.apk"

ANDROID_JAR = Path("/data/user/0/com.agy/files/.gemini/antigravity-app/scratch/dsh-native/app/libs/android-35/android.jar")
KEYSTORE = Path("/data/user/0/com.agy/files/.gemini/antigravity-app/scratch/android-debug.keystore")
MIN_API = "26"

DEFAULT_TIME = (2020, 1, 1, 0, 0, 0)
PADDING_ID = 0xD935


def run(cmd: list[str], env: dict[str, str] | None = None) -> None:
    print("+", " ".join(str(x) for x in cmd))
    subprocess.run([str(x) for x in cmd], check=True, env=env)


def load_env() -> dict[str, str]:
    env = os.environ.copy()
    java_home = env.get("JAVA_HOME") or "/data/user/0/com.agy/files/usr/lib/jvm/java-21-openjdk"
    prefix_bin = "/data/user/0/com.agy/files/usr/bin"
    env["JAVA_HOME"] = java_home
    env["PATH"] = f"{java_home}/bin:{prefix_bin}:{env.get('PATH', '')}"
    return env


def pad_for(zf: zipfile.ZipFile, name: str, align: int) -> bytes:
    """Return an Android 0xD935 extra field aligning entry data to `align` bytes."""
    name_len = len(name.encode("utf-8"))
    base = zf.fp.tell() + 30 + name_len + 4
    padding = (align - (base % align)) % align
    return struct.pack("<HH", PADDING_ID, padding) + b"\x00" * padding


def add_entry(zf: zipfile.ZipFile, name: str, data: bytes, compress: bool, align: int = 4) -> None:
    info = zipfile.ZipInfo(name, date_time=DEFAULT_TIME)
    info.compress_type = zipfile.ZIP_DEFLATED if compress else zipfile.ZIP_STORED
    info.external_attr = 0o644 << 16
    info.create_system = 3
    if not compress:
        info.extra = pad_for(zf, name, align)
    zf.writestr(info, data)


def write_aligned_apk(res_apk: Path, dex_files: list[Path], out_apk: Path) -> None:
    with zipfile.ZipFile(res_apk, "r") as base:
        base_entries = {
            info.filename: base.read(info.filename)
            for info in base.infolist()
            if not info.is_dir()
        }

    if out_apk.exists():
        out_apk.unlink()

    with zipfile.ZipFile(out_apk, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=6) as out:
        # AndroidManifest.xml and resources.arsc MUST come first, stored uncompressed and 4-byte aligned.
        for name in ("AndroidManifest.xml", "resources.arsc"):
            if name not in base_entries:
                raise SystemExit(f"Missing required entry {name} in {res_apk}")
            add_entry(out, name, base_entries[name], compress=False, align=4)

        for name in sorted(base_entries):
            if name in ("AndroidManifest.xml", "resources.arsc"):
                continue
            add_entry(out, name, base_entries[name], compress=True)

        for dex in sorted(dex_files):
            add_entry(out, dex.name, dex.read_bytes(), compress=True)

        for f in sorted(ASSETS_DIR.rglob("*")):
            if not f.is_file() or f.name.endswith(".tmp"):
                continue
            rel = f"assets/{f.relative_to(ASSETS_DIR).as_posix()}"
            already_compressed = f.suffix in (".gz", ".png", ".jpg", ".woff2")
            add_entry(out, rel, f.read_bytes(), compress=not already_compressed, align=4)

        # android:extractNativeLibs="true" extracts .so files onto nativeLibraryDir at install time,
        # so DEFLATED .so entries shrink the APK by ~3x while keeping on-disk 16 KB ELF LOAD alignment.
        for so in sorted(JNI_ARM64.glob("*.so")):
            rel = f"lib/arm64-v8a/{so.name}"
            add_entry(out, rel, so.read_bytes(), compress=True)


def verify_alignment(apk_path: Path) -> None:
    bad: list[str] = []
    with open(apk_path, "rb") as fh, zipfile.ZipFile(fh, "r") as zf:
        for info in zf.infolist():
            if info.filename in ("AndroidManifest.xml", "resources.arsc") or info.filename.endswith(".tar.gz"):
                fh.seek(info.header_offset)
                _, _, _, _, _, _, _, _, _, nlen, xlen = struct.unpack("<IHHHHHIIIHH", fh.read(30))
                data_off = info.header_offset + 30 + nlen + xlen
                if info.compress_type != zipfile.ZIP_STORED or (data_off % 4) != 0:
                    bad.append(f"{info.filename}: method={info.compress_type}, data_off={data_off}")

    # Verify all on-disk ELF LOAD segments are >= 16 KB aligned
    so_count = 0
    for so in sorted(JNI_ARM64.glob("*.so")):
        so_count += 1
        ph = subprocess.check_output(["llvm-readelf", "-lW", str(so)], text=True)
        for line in ph.splitlines():
            if line.strip().startswith("LOAD"):
                align = int(line.split()[-1], 16)
                if align < 0x4000:
                    bad.append(f"{so.name}: ELF LOAD p_align={hex(align)} < 0x4000")

    if bad:
        raise RuntimeError("Alignment verification failed:\n" + "\n".join(bad))
    print(f"Verified 4B STORED (Manifest/resources/.tar.gz) + 16KB ELF p_align across {so_count} shared libs cleanly.")


def build() -> None:
    t0 = time.monotonic()
    env = load_env()

    if not ANDROID_JAR.is_file():
        raise FileNotFoundError(f"Missing android.jar: {ANDROID_JAR}")
    if not KEYSTORE.is_file():
        raise FileNotFoundError(f"Missing keystore: {KEYSTORE}")

    if BUILD_DIR.exists():
        shutil.rmtree(BUILD_DIR)
    compiled_res = BUILD_DIR / "compiled_res"
    gen_dir = BUILD_DIR / "gen"
    classes_dir = BUILD_DIR / "classes"
    dex_dir = BUILD_DIR / "dex"
    for d in (compiled_res, gen_dir, classes_dir, dex_dir, DIST_DIR):
        d.mkdir(parents=True, exist_ok=True)

    # 1. aapt2 compile
    res_files = sorted(str(p) for p in RES_DIR.rglob("*") if p.is_file())
    run(["aapt2", "compile", "-o", str(compiled_res), *res_files], env=env)

    # 2. aapt2 link
    flats = sorted(str(p) for p in compiled_res.glob("*.flat"))
    res_apk = BUILD_DIR / "app.res.apk"
    run(
        [
            "aapt2", "link",
            "-o", str(res_apk),
            "-I", str(ANDROID_JAR),
            "--manifest", str(MANIFEST),
            "--auto-add-overlay",
            "--min-sdk-version", MIN_API,
            "--target-sdk-version", "35",
            "-R", *flats,
            "--java", str(gen_dir),
        ],
        env=env,
    )

    # 3. javac
    java_files = sorted(str(p) for p in gen_dir.rglob("*.java")) + sorted(str(p) for p in SRC_DIR.rglob("*.java"))
    run(
        [
            "javac",
            "-source", "11",
            "-target", "11",
            "-encoding", "UTF-8",
            "-Xlint:unchecked",
            "-cp", str(ANDROID_JAR),
            "-d", str(classes_dir),
            *java_files,
        ],
        env=env,
    )

    # 4. d8
    class_files = sorted(str(p) for p in classes_dir.rglob("*.class"))
    run(
        [
            "d8", "--release",
            "--min-api", MIN_API,
            "--lib", str(ANDROID_JAR),
            "--output", str(dex_dir),
            *class_files,
        ],
        env=env,
    )

    # 5. Pack aligned APK
    aligned_apk = BUILD_DIR / "app.aligned.apk"
    dex_files = list(dex_dir.glob("*.dex"))
    write_aligned_apk(res_apk, dex_files, aligned_apk)

    # 6. Sign with apksigner v2+v3
    tmp_signed = OUTPUT_APK.with_suffix(".apk.tmp")
    if tmp_signed.exists():
        tmp_signed.unlink()
    run(
        [
            "apksigner", "sign",
            "--ks", str(KEYSTORE),
            "--ks-key-alias", "androiddebugkey",
            "--ks-pass", "pass:android",
            "--key-pass", "pass:android",
            "--min-sdk-version", MIN_API,
            "--v1-signing-enabled", "false",
            "--v2-signing-enabled", "true",
            "--v3-signing-enabled", "true",
            "--v4-signing-enabled", "false",
            "--out", str(tmp_signed),
            str(aligned_apk),
        ],
        env=env,
    )
    os.replace(tmp_signed, OUTPUT_APK)

    # 7. Verify ZIP CRC + alignment + apksigner
    with zipfile.ZipFile(OUTPUT_APK, "r") as zf:
        bad_crc = zf.testzip()
        if bad_crc is not None:
            raise RuntimeError(f"ZIP CRC error on member: {bad_crc}")
    print("Verified full ZIP CRC integrity via zipfile.testzip()")
    verify_alignment(OUTPUT_APK)
    run(["apksigner", "verify", "--verbose", "--print-certs", str(OUTPUT_APK)], env=env)

    elapsed = time.monotonic() - t0
    sz_mib = OUTPUT_APK.stat().st_size / (1024 * 1024)
    print(f"SUCCESS: {OUTPUT_APK} ({sz_mib:.2f} MiB) built & verified in {elapsed:.1f}s")


if __name__ == "__main__":
    build()
