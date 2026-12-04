#!/data/user/0/com.agy/files/usr/bin/env bash
set -euo pipefail

export JAVA_HOME="${JAVA_HOME:-/data/user/0/com.agy/files/usr/lib/jvm/java-17-openjdk}"
export PATH="${JAVA_HOME}/bin:/data/user/0/com.agy/files/usr/bin:${PATH}"

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
BUILD_DIR="${SCRIPT_DIR}/build"
APP_VERSION="0.1.3"
MIN_API=26

MANIFEST_FILE="${SCRIPT_DIR}/app/src/main/AndroidManifest.xml"
RES_DIR="${SCRIPT_DIR}/app/src/main/res"
SRC_DIR="${SCRIPT_DIR}/app/src/main/java"
CPP_DIR="${SCRIPT_DIR}/app/src/main/cpp"
JNI_LIBS_DIR="${SCRIPT_DIR}/app/src/main/jniLibs"
ASSETS_DIR="${SCRIPT_DIR}/app/src/main/assets"
LIBS_DIR="${SCRIPT_DIR}/app/libs"
ANDROID_JAR="${LIBS_DIR}/android.jar"
KEYSTORE_FILE="${SCRIPT_DIR}/keystore/debug.keystore"
OUTPUT_APK="${BUILD_DIR}/dsh-native-${APP_VERSION}-arm64.apk"

D8_MODE="--release"
for arg in "$@"; do
  case "$arg" in
    --clean) rm -rf "$BUILD_DIR" ;;
    --debug) D8_MODE="--debug" ;;
  esac
done

rm -rf "${BUILD_DIR}/compiled_res" "${BUILD_DIR}/gen" "${BUILD_DIR}/classes" "${BUILD_DIR}/dex"
mkdir -p "${BUILD_DIR}/compiled_res" "${BUILD_DIR}/gen" "${BUILD_DIR}/classes" "${BUILD_DIR}/dex" "${JNI_LIBS_DIR}/arm64-v8a"

T0=$(date +%s%3N)

echo "[1/7] Compiling Hybrid Zig + C11 + C++20 + Rust ARM64 engine (16KB page-aligned)..."
CORE_DIR="${SCRIPT_DIR}/core"
CORE_BUILD="${CORE_DIR}/build"
mkdir -p "$CORE_BUILD" "${JNI_LIBS_DIR}/arm64-v8a"

# 1a. Zig 0.17.1 SIMD, SHA256 & WebAssembly JIT VM
zig build-obj -O ReleaseFast -target aarch64-linux-android -fPIC \
  -femit-bin="${CORE_BUILD}/dsh_zig.o" "${CORE_DIR}/zig/dsh_zig.zig"

# 1b. C11 JNI shell/pty core + C++20 CoW VFS, warm shell pool, JNI HTTP/CoW trampoline
clang -c -fPIC -O3 -flto=thin -march=armv8.1-a -Wall -Wextra \
  "${CPP_DIR}/dsh_native.c" -o "${CORE_BUILD}/dsh_native.o"
clang++ -c -O3 -std=c++20 -fno-exceptions -fno-rtti -fPIC -march=armv8.1-a -Wall -Wextra \
  "${CORE_DIR}/cpp/cow_vfs.cpp" -o "${CORE_BUILD}/cow_vfs.o"
clang++ -c -O3 -std=c++20 -fno-exceptions -fno-rtti -fPIC -march=armv8.1-a -Wall -Wextra \
  "${CORE_DIR}/cpp/sys_shell.cpp" -o "${CORE_BUILD}/sys_shell.o"
clang++ -c -O3 -std=c++20 -fno-exceptions -fno-rtti -fPIC -march=armv8.1-a -Wall -Wextra \
  "${CORE_DIR}/cpp/jni_bridge.cpp" -o "${CORE_BUILD}/jni_bridge.o"
clang++ -c -O3 -std=c++20 -fno-exceptions -fno-rtti -fPIC -march=armv8.1-a -Wall -Wextra \
  "${CORE_DIR}/cpp/extras_ptc_sqlite.cpp" -o "${CORE_BUILD}/extras_ptc_sqlite.o"

# 1b-2. Stage ARM64 developer workstation tools (bash, git, rg, curl, qjs, sqlite3, libssl, certs, fonts)
echo "[1b/7] Staging ARM64 native workstation binaries & assets..."
python3 "${SCRIPT_DIR}/tools/stage_workstation.py"

# 1c. Archive C/C++/Zig objects and build standalone dshd CLI binary
llvm-ar rcs "${CORE_BUILD}/libdsh_native_czig.a" \
  "${CORE_BUILD}/dsh_native.o" "${CORE_BUILD}/cow_vfs.o" \
  "${CORE_BUILD}/sys_shell.o" "${CORE_BUILD}/jni_bridge.o" \
  "${CORE_BUILD}/extras_ptc_sqlite.o" "${CORE_BUILD}/dsh_zig.o"

rustc --crate-name dsh_core --crate-type rlib --edition 2021 -O -C opt-level=3 -C lto=thin \
  "${CORE_DIR}/rust/src/lib.rs" -o "${CORE_BUILD}/libdsh_core.rlib"

rustc --crate-name dshd --crate-type bin --edition 2021 -O -C opt-level=3 -C lto=thin \
  "${CORE_DIR}/rust/src/main.rs" --extern "dsh_core=${CORE_BUILD}/libdsh_core.rlib" \
  -L "${CORE_BUILD}" -l static=dsh_native_czig -l log -l dl -o "${CORE_BUILD}/dshd"
llvm-strip --strip-unneeded "${CORE_BUILD}/dshd"

# 1d. Link unified libdshnative.so via staticlib + clang -shared so ALL C/C++ JNIEXPORT + Rust/Zig symbols export cleanly!
rustc --crate-name dsh_core_static --crate-type staticlib --edition 2021 -O -C opt-level=3 -C lto=thin \
  "${CORE_DIR}/rust/src/lib.rs" -o "${CORE_BUILD}/libdsh_core_static.a"

clang -shared -fPIC -Wl,-z,max-page-size=16384 -Wl,--gc-sections \
  "${CORE_BUILD}/dsh_native.o" \
  "${CORE_BUILD}/jni_bridge.o" \
  "${CORE_BUILD}/cow_vfs.o" \
  "${CORE_BUILD}/sys_shell.o" \
  "${CORE_BUILD}/extras_ptc_sqlite.o" \
  "${CORE_BUILD}/dsh_zig.o" \
  "${CORE_BUILD}/libdsh_core_static.a" \
  -llog -ldl -lm -o "${JNI_LIBS_DIR}/arm64-v8a/libdshnative.so"
llvm-strip --strip-unneeded "${JNI_LIBS_DIR}/arm64-v8a/libdshnative.so"

echo "[2/7] Checking debug keystore..."
mkdir -p "${SCRIPT_DIR}/keystore"
if [[ ! -f "$KEYSTORE_FILE" ]]; then
  keytool -genkeypair -v -keystore "$KEYSTORE_FILE" -storepass android \
    -alias androiddebugkey -keypass android -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=DSH Native,O=DSH,C=US"
fi

echo "[3/7] Compiling & linking resources (aapt2)..."
mapfile -t RES_FILES < <(find "$RES_DIR" -type f | sort)
aapt2 compile -o "${BUILD_DIR}/compiled_res/" "${RES_FILES[@]}"
aapt2 link -o "${BUILD_DIR}/app.res.apk" -I "$ANDROID_JAR" --manifest "$MANIFEST_FILE" \
  --auto-add-overlay -R "${BUILD_DIR}/compiled_res/"*.flat --java "${BUILD_DIR}/gen/"

echo "[4/7] Compiling Java R + Kotlin sources..."
mapfile -t JAVA_FILES < <(find "${BUILD_DIR}/gen" "$SRC_DIR" -type f -name "*.java" | sort)
mapfile -t KT_FILES < <(find "$SRC_DIR" -type f -name "*.kt" | sort)

KOTLIN_LIB_DIR="/data/user/0/com.agy/files/usr/opt/kotlin/lib"
CP="${ANDROID_JAR}:${BUILD_DIR}/classes"
for j in "${KOTLIN_LIB_DIR}/kotlin-stdlib.jar" "${KOTLIN_LIB_DIR}/kotlin-stdlib-jdk7.jar" "${KOTLIN_LIB_DIR}/kotlin-stdlib-jdk8.jar"; do
  [[ -f "$j" ]] && CP="${CP}:${j}"
done

javac -source 11 -target 11 -cp "$CP" -d "${BUILD_DIR}/classes" "${JAVA_FILES[@]}"
kotlinc -jvm-target 11 -cp "$CP" -d "${BUILD_DIR}/classes" "${KT_FILES[@]}"

echo "[5/7] Compiling bytecode to DEX (d8 ${D8_MODE})..."
mapfile -t CLASS_FILES < <(find "${BUILD_DIR}/classes" -type f -name "*.class" | sort)
DEX_INPUTS=("${CLASS_FILES[@]}")
for j in "${KOTLIN_LIB_DIR}/kotlin-stdlib.jar" "${KOTLIN_LIB_DIR}/kotlin-stdlib-jdk7.jar" "${KOTLIN_LIB_DIR}/kotlin-stdlib-jdk8.jar"; do
  [[ -f "$j" ]] && DEX_INPUTS+=("$j")
done
d8 "$D8_MODE" --min-api "$MIN_API" --lib "$ANDROID_JAR" --output "${BUILD_DIR}/dex" "${DEX_INPUTS[@]}"

echo "[6/7] Packaging & 16KB-aligning APK..."
WORK_APK="${BUILD_DIR}/app.work.apk"
cp "${BUILD_DIR}/app.res.apk" "$WORK_APK"
zip -jq "$WORK_APK" "${BUILD_DIR}/dex/"*.dex
(cd "${SCRIPT_DIR}/app/src/main" && zip -rq "$WORK_APK" assets)
(cd "${JNI_LIBS_DIR}/.." && zip -rq -0 "$WORK_APK" jniLibs/arm64-v8a) || true

# Repack cleanly in Python: rename jniLibs/ -> lib/, store resources.arsc & .so & already-stored assets UNCOMPRESSED,
# align .so to 16384-byte data boundaries and ALL stored entries to 4-byte boundaries using Android's 0xD935 tag
# so apksigner preserves exact 16KB .so alignment after signing!
ALIGNED_APK="${BUILD_DIR}/app.aligned.apk"
python3 - "$WORK_APK" "$ALIGNED_APK" <<'PYEOF'
import struct, sys, zipfile, zlib

src_apk, dst_apk = sys.argv[1], sys.argv[2]

entries = []
with zipfile.ZipFile(src_apk, "r") as zin:
    for info in zin.infolist():
        name = info.filename
        if name.startswith("jniLibs/"):
            name = "lib/" + name[len("jniLibs/"):]
        data = zin.read(info.filename)
        entries.append((name, data, info.compress_type))

with open(dst_apk, "wb") as f:
    cd_records = []
    for name, raw, orig_method in entries:
        is_so = name.endswith(".so")
        is_arsc = name == "resources.arsc"
        # Preserve uncompressed storage for .so, resources.arsc, and PNGs stored by aapt2
        store_uncompressed = is_so or is_arsc or (orig_method == 0)
        align = 16384 if is_so else (4 if store_uncompressed else 1)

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
        offset = f.tell()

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
            crc, len(payload), len(raw), len(name_b), len(extra)
        )
        f.write(lh + name_b + extra + payload)

        cd_records.append((name_b, comp_method, crc, len(payload), len(raw), offset))

    cd_offset = f.tell()
    for name_b, comp_method, crc, csz, rsz, offset in cd_records:
        cd = struct.pack(
            "<IHHHHHHIIIHHHHHII",
            0x02014B50, 20, 20, 0x0800, comp_method, 0, 0x5421,
            crc, csz, rsz, len(name_b), 0, 0, 0, 0, 0, offset
        )
        f.write(cd + name_b)
    cd_size = f.tell() - cd_offset
    eocd = struct.pack("<IHHHHIIH", 0x06054B50, 0, 0, len(cd_records), len(cd_records), cd_size, cd_offset, 0)
    f.write(eocd)
PYEOF

echo "[7/7] Signing APK (apksigner v2+v3)..."
apksigner sign --ks "$KEYSTORE_FILE" --ks-pass pass:android --key-pass pass:android \
  --v2-signing-enabled true --v3-signing-enabled true --out "$OUTPUT_APK" "$ALIGNED_APK"
apksigner verify --verbose "$OUTPUT_APK" | grep -E "Verifies|Verified using"

T1=$(date +%s%3N)
echo "SUCCESS: $OUTPUT_APK ($(du -h "$OUTPUT_APK" | cut -f1)) in $((T1 - T0))ms"
