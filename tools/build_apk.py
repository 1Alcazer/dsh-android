#!/usr/bin/env python3
"""
Compile, DEX, package, 16KB-align, sign, and verify DSH Android ARM64 APK
for DeepSeek Harness 0.2.3-alpha.3.
"""

from __future__ import annotations

import os
from pathlib import Path
import shutil
import struct
import subprocess
import time
import zipfile
import zlib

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


def write_aligned_apk(res_apk: Path, dex_files: list[Path], out_apk: Path) -> None:
    entries: list[tuple[str, bytes, bool, int]] = []

    # 1. Resources from aapt2 link
    with zipfile.ZipFile(res_apk, "r") as zin:
        for info in zin.infolist():
            raw = zin.read(info.filename)
            stored = info.filename == "resources.arsc" or info.compress_type == zipfile.ZIP_STORED
            align = 4 if stored else 1
            entries.append((info.filename, raw, stored, align))

    # 2. DEX files
    for dex in sorted(dex_files):
        entries.append((dex.name, dex.read_bytes(), False, 1))

    # 3. Assets (skip temporary files; store already-compressed .tar.gz uncompressed + 4-aligned)
    for f in sorted(ASSETS_DIR.rglob("*")):
        if not f.is_file() or f.name.endswith(".tmp"):
            continue
        rel = f"assets/{f.relative_to(ASSETS_DIR).as_posix()}"
        already_compressed = f.suffix in (".gz", ".png", ".jpg", ".woff2")
        entries.append((rel, f.read_bytes(), already_compressed, 4 if already_compressed else 1))

    # 4. Native ARM64 shared libraries (16 KB page-aligned, stored uncompressed for extractNativeLibs)
    for so in sorted(JNI_ARM64.glob("*.so")):
        rel = f"lib/arm64-v8a/{so.name}"
        entries.append((rel, so.read_bytes(), True, 16384))

    cd_records: list[tuple[bytes, int, int, int, int, int]] = []
    with open(out_apk, "wb") as fh:
        for name, raw, store_uncompressed, align in entries:
            if store_uncompressed:
                comp_method = 0
                payload = raw
            else:
                comp_method = 8
                co = zlib.compressobj(9, zlib.DEFLATED, -zlib.MAX_WBITS)
                payload = co.compress(raw) + co.flush()
                if len(payload) >= len(raw):
                    comp_method = 0
                    payload = raw
                    align = max(align, 4)

            crc = zlib.crc32(raw) & 0xFFFFFFFF
            name_b = name.encode("utf-8")
            offset = fh.tell()

            pad_len = 0
            if align > 1:
                data_pos = offset + 30 + len(name_b)
                rem = data_pos % align
                if rem != 0:
                    pad_len = align - rem
                if 0 < pad_len < 6:
                    pad_len += align

            if pad_len >= 6:
                extra = struct.pack("<HHH", 0xD935, pad_len - 4, align) + b"\x00" * (pad_len - 6)
            else:
                extra = b""

            lh = struct.pack(
                "<IHHHHHIIIHH",
                0x04034B50, 20, 0x0800, comp_method, 0, 0x5421,
                crc, len(payload), len(raw), len(name_b), len(extra),
            )
            fh.write(lh)
            fh.write(name_b)
            fh.write(extra)
            fh.write(payload)

            cd_records.append((name_b, comp_method, crc, len(payload), len(raw), offset))

        cd_offset = fh.tell()
        for name_b, comp_method, crc, csz, rsz, offset in cd_records:
            cd = struct.pack(
                "<IHHHHHHIIIHHHHHII",
                0x02014B50, 20, 20, 0x0800, comp_method, 0, 0x5421,
                crc, csz, rsz, len(name_b), 0, 0, 0, 0, 0, offset,
            )
            fh.write(cd)
            fh.write(name_b)

        cd_size = fh.tell() - cd_offset
        eocd = struct.pack(
            "<IHHHHIIH",
            0x06054B50, 0, 0, len(cd_records), len(cd_records), cd_size, cd_offset, 0,
        )
        fh.write(eocd)


def verify_alignment(apk_path: Path) -> None:
    bad: list[str] = []
    so_count = 0
    with open(apk_path, "rb") as fh, zipfile.ZipFile(fh, "r") as zf:
        for info in zf.infolist():
            if info.filename.startswith("lib/") and info.filename.endswith(".so"):
                so_count += 1
                fh.seek(info.header_offset)
                sig, _, _, _, _, _, _, _, _, nlen, xlen = struct.unpack("<IHHHHHIIIHH", fh.read(30))
                assert sig == 0x04034B50
                data_off = info.header_offset + 30 + nlen + xlen
                if info.compress_type != zipfile.ZIP_STORED or (data_off % 16384) != 0:
                    bad.append(f"{info.filename}: method={info.compress_type}, data_off={data_off} (%16384={data_off % 16384})")
            elif info.filename == "resources.arsc":
                fh.seek(info.header_offset)
                _, _, _, _, _, _, _, _, _, nlen, xlen = struct.unpack("<IHHHHHIIIHH", fh.read(30))
                data_off = info.header_offset + 30 + nlen + xlen
                if info.compress_type != zipfile.ZIP_STORED or (data_off % 4) != 0:
                    bad.append(f"resources.arsc: method={info.compress_type}, data_off={data_off}")
    if bad:
        raise RuntimeError("Alignment verification failed:\n" + "\n".join(bad))
    print(f"Verified 16KB (.so) + 4B (resources.arsc) alignment across {so_count} shared libs cleanly.")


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

    # 6. Sign with apksigner v2+v3 (keep v1 disabled? wait: enable v1+v2+v3 or v2+v3 cleanly for minSdk 26 -> v2+v3 is smaller and faster!)
    tmp_signed = OUTPUT_APK.with_suffix(".apk.tmp")
    run(
        [
            "apksigner", "sign",
            "--ks", str(KEYSTORE),
            "--ks-key-alias", "androiddebugkey",
            "--ks-pass", "pass:android",
            "--key-pass", "pass:android",
            "--v1-signing-enabled", "false",
            "--v2-signing-enabled", "true",
            "--v3-signing-enabled", "true",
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
