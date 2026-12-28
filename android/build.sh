#!/usr/bin/env bash
set -euo pipefail

: "${PREFIX:=$HOME/usr}"
export JAVA_HOME="${JAVA_HOME:-$PREFIX/lib/jvm/java-21-openjdk}"
export PATH="$JAVA_HOME/bin:$PREFIX/bin:$PATH"
export CC=clang
export CFLAGS_aarch64_linux_android="--target=aarch64-linux-android26 -march=armv8.1-a -Os -fno-asynchronous-unwind-tables -ffunction-sections -fdata-sections"

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
RUST_DIR="$ROOT_DIR/rust"
ANDROID_DIR="$SCRIPT_DIR"
BUILD_DIR="$ANDROID_DIR/build"
DEPS_DIR="$ANDROID_DIR/deps"
ANDROID_JAR="$ANDROID_DIR/sdk/android.jar"
APP_ID="org.quell.browser"

mkdir -p "$BUILD_DIR"/{gen,obj,classes,dex,res_flat,lib/arm64-v8a,apk_stage}

echo "=== [1/7] Build Rust staticlib (ffi-bridge release) ==="
(cd "$RUST_DIR" && RUSTFLAGS="-C force-unwind-tables=no" cargo build --locked --release -p ffi-bridge)

echo "=== [2/7] Link 16KB-page-aligned libquell_core.so ==="
JNI_INC="$JAVA_HOME/include"
STATIC_LIB="$RUST_DIR/target/release/libquell_core.a"
OUT_SO="$BUILD_DIR/lib/arm64-v8a/libquell_core.so"

clang \
  --target=aarch64-linux-android26 \
  -march=armv8.1-a \
  -O2 -fPIC -shared \
  -ffunction-sections -fdata-sections \
  -I"$JNI_INC" -I"$JNI_INC/linux" \
  -Wl,-z,max-page-size=16384 \
  -Wl,--gc-sections -Wl,--as-needed \
  -Wl,--exclude-libs,ALL \
  -Wl,--version-script,"$ANDROID_DIR/native/jni_exports.map" \
  "$ANDROID_DIR/native/jni_bridge.c" \
  "$STATIC_LIB" \
  -llog -ldl -lm \
  -o "$OUT_SO"

if command -v llvm-strip >/dev/null 2>&1; then
  llvm-strip --strip-unneeded "$OUT_SO"
fi
ls -lh "$OUT_SO"

python3 "$ANDROID_DIR/prepare_fido.py"

echo "=== [3/7] Merge GeckoView + AndroidX manifest components ==="
MERGED_MANIFEST="$BUILD_DIR/AndroidManifest.merged.xml"
python3 - "$ANDROID_DIR/AndroidManifest.xml" "$DEPS_DIR/extracted" "$MERGED_MANIFEST" "$APP_ID" <<'PY'
import os, sys, xml.etree.ElementTree as ET

ANDROID_NS = "http://schemas.android.com/apk/res/android"
TOOLS_NS = "http://schemas.android.com/tools"
ET.register_namespace("android", ANDROID_NS)

base_path, extracted_dir, out_path, app_id = sys.argv[1:5]
base_tree = ET.parse(base_path)
base_root = base_tree.getroot()
base_app = base_root.find("application")

def clean_elem(elem):
    for k in list(elem.attrib.keys()):
        if k.startswith(f"{{{TOOLS_NS}}}"):
            del elem.attrib[k]
        else:
            elem.attrib[k] = elem.attrib[k].replace("${applicationId}", app_id)
    for child in elem:
        clean_elem(child)

existing_providers = {}
existing_services = set()
existing_receivers = set()

for child in list(base_app):
    name = child.attrib.get(f"{{{ANDROID_NS}}}name")
    if child.tag == "provider" and name:
        existing_providers[name] = child
    elif child.tag == "service" and name:
        existing_services.add(name)
    elif child.tag == "receiver" and name:
        existing_receivers.add(name)

merged_count = 0
for lib_name in sorted(os.listdir(extracted_dir)):
    mf = os.path.join(extracted_dir, lib_name, "AndroidManifest.xml")
    if not os.path.isfile(mf):
        continue
    lib_root = ET.parse(mf).getroot()
    lib_app = lib_root.find("application")
    if lib_app is None:
        continue
    merged_count += 1
    for child in list(lib_app):
        clean_elem(child)
        name = child.attrib.get(f"{{{ANDROID_NS}}}name")
        if child.tag == "provider" and name:
            if name in existing_providers:
                # Merge <meta-data> children (e.g. androidx.startup.InitializationProvider)
                target = existing_providers[name]
                existing_meta = {
                    m.attrib.get(f"{{{ANDROID_NS}}}name")
                    for m in target.findall("meta-data")
                }
                for m in list(child.findall("meta-data")):
                    mname = m.attrib.get(f"{{{ANDROID_NS}}}name")
                    if mname and mname not in existing_meta:
                        target.append(m)
                        existing_meta.add(mname)
            else:
                existing_providers[name] = child
                base_app.append(child)
        elif child.tag == "service" and name:
            # CrashHelper spawns an unused OS process (~5-8 MiB PSS) for Mozilla minidump uploads.
            if name == "org.mozilla.gecko.crashhelper.CrashHelper":
                continue
            if name not in existing_services:
                existing_services.add(name)
                base_app.append(child)
        elif child.tag == "receiver" and name:
            if name not in existing_receivers:
                existing_receivers.add(name)
                base_app.append(child)
        elif child.tag == "activity" and name == "com.google.android.gms.common.api.GoogleApiActivity":
            base_app.append(child)
        elif child.tag in ("meta-data", "uses-library"):
            base_app.append(child)

base_tree.write(out_path, encoding="utf-8", xml_declaration=True)
print(f"Merged {merged_count} library manifests -> {out_path} (services={len(existing_services)}, providers={len(existing_providers)}, receivers={len(existing_receivers)})")
PY

echo "=== [4/7] Compile & link Android resources with aapt2 ==="
rm -rf "$BUILD_DIR/res_flat" "$BUILD_DIR/gen"
mkdir -p "$BUILD_DIR/res_flat" "$BUILD_DIR/gen"

# Compile app resources
aapt2 compile --dir "$ANDROID_DIR/res" -o "$BUILD_DIR/res_flat/app_res.zip"

# Compile non-empty AAR res directories (skipping empty or incompatible res dirs)
EXTRA_RES_ZIPS=()
EXTRA_PACKAGES=()
for aar_dir in "$DEPS_DIR/extracted"/*; do
  [ -d "$aar_dir" ] || continue
  res_dir="$aar_dir/res"
  if [ -d "$res_dir" ] && [ -n "$(find "$res_dir" -type f | head -n 1)" ]; then
    base_name="$(basename "$aar_dir")"
    out_zip="$BUILD_DIR/res_flat/${base_name}.zip"
    if aapt2 compile --dir "$res_dir" -o "$out_zip"; then
      EXTRA_RES_ZIPS+=("$out_zip")
      pkg_name="$(python3 -c 'import re,sys; m=re.search(r"package=\"([^\"]+)\"", open(sys.argv[1]).read()); print(m.group(1) if m else "")' "$aar_dir/AndroidManifest.xml" 2>/dev/null || true)"
      if [ -n "$pkg_name" ] && [ "$pkg_name" != "$APP_ID" ]; then
        EXTRA_PACKAGES+=("--extra-packages" "$pkg_name")
      fi
    fi
  fi
done

RES_APK="$BUILD_DIR/resources.apk"
AAPT_PRO="$BUILD_DIR/aapt_rules.pro"
AAPT_LINK_ARGS=(
  -I "$ANDROID_JAR"
  --manifest "$MERGED_MANIFEST"
  --java "$BUILD_DIR/gen"
  --proguard "$AAPT_PRO"
  --auto-add-overlay
  --min-sdk-version 26
  --target-sdk-version 34
  -o "$RES_APK"
  "$BUILD_DIR/res_flat/app_res.zip"
)
for z in "${EXTRA_RES_ZIPS[@]}"; do
  AAPT_LINK_ARGS+=(-R "$z")
done
for p in "${EXTRA_PACKAGES[@]}"; do
  AAPT_LINK_ARGS+=("$p")
done

aapt2 link "${AAPT_LINK_ARGS[@]}"

echo "=== [5/7] Compile R.java and Kotlin sources ==="
rm -rf "$BUILD_DIR/classes"
mkdir -p "$BUILD_DIR/classes"

# Collect all dependency JARs (cache *.jar + extracted */classes.jar + */libs/*.jar)
DEP_JARS=()
while IFS= read -r -d '' j; do
  DEP_JARS+=("$j")
done < <(find "$DEPS_DIR/cache" -maxdepth 1 -name '*.jar' -print0)

while IFS= read -r -d '' j; do
  DEP_JARS+=("$j")
done < <(find "$DEPS_DIR/extracted" -name 'classes.jar' -print0)

while IFS= read -r -d '' j; do
  DEP_JARS+=("$j")
done < <(find "$DEPS_DIR/extracted" -path '*/libs/*.jar' -print0)

CLASSPATH="$ANDROID_JAR"
for j in "${DEP_JARS[@]}"; do
  CLASSPATH="$CLASSPATH:$j"
done

# Compile generated R.java files
R_FILES=()
while IFS= read -r -d '' f; do
  R_FILES+=("$f")
done < <(find "$BUILD_DIR/gen" -name '*.java' -print0)

javac --release 17 -cp "$CLASSPATH" -d "$BUILD_DIR/classes" "${R_FILES[@]}"

# Compile Kotlin sources
KT_FILES=()
while IFS= read -r -d '' f; do
  KT_FILES+=("$f")
done < <(find "$ANDROID_DIR/src" -name '*.kt' -print0)

kotlinc -jvm-target 17 \
  -cp "$CLASSPATH:$BUILD_DIR/classes" \
  -d "$BUILD_DIR/classes" \
  "${KT_FILES[@]}"

echo "=== [6/7] Convert classes + deps to DEX with d8 ==="
rm -rf "$BUILD_DIR/dex"
mkdir -p "$BUILD_DIR/dex"

# Locate Kotlin stdlib shipped with kotlinc
KOTLIN_STDLIB=""
for candidate in \
  "$PREFIX/opt/kotlin/lib/kotlin-stdlib.jar" \
  "$PREFIX/share/kotlin/lib/kotlin-stdlib.jar" \
  "$(dirname "$(readlink -f "$(command -v kotlinc)")")/../lib/kotlin-stdlib.jar"; do
  if [ -f "$candidate" ]; then
    KOTLIN_STDLIB="$candidate"
    break
  fi
done

D8_INPUTS=("$BUILD_DIR/classes")
if [ -n "$KOTLIN_STDLIB" ]; then
  D8_INPUTS+=("$KOTLIN_STDLIB")
fi
for j in "${DEP_JARS[@]}"; do
  # Skip pure kotlin-stdlib duplicates if we already have kotlinc's stdlib
  # and skip listenablefuture-1.0.jar (already bundled inside guava-android)
  base_j="$(basename "$j")"
  if [[ "$base_j" == kotlin-stdlib* ]] && [ -n "$KOTLIN_STDLIB" ]; then
    continue
  fi
  if [[ "$base_j" == com.google.guava_listenablefuture_* ]]; then
    continue
  fi
  D8_INPUTS+=("$j")
done

# Pack app classes into a single jar for d8
jar cf "$BUILD_DIR/app_classes.jar" -C "$BUILD_DIR/classes" .
D8_INPUTS[0]="$BUILD_DIR/app_classes.jar"

# Kotlin 2.5 metadata requires a newer D8 than the Android shell currently ships.
R8_JAR="$ANDROID_DIR/sdk/r8-9.6.3.jar"
R8_SHA256=1b6a1ae2e088c7821256c71e1e5df7b0d0b1e4ed397bede779bfe116754895ac
if [[ ! -f "$R8_JAR" ]]; then
  curl -fsSL "https://dl.google.com/dl/android/maven2/com/android/tools/r8/9.6.3/r8-9.6.3.jar" -o "$R8_JAR.tmp"
  echo "$R8_SHA256  $R8_JAR.tmp" | sha256sum -c -
  mv "$R8_JAR.tmp" "$R8_JAR"
fi
echo "$R8_SHA256  $R8_JAR" | sha256sum -c -
R8_PG_ARGS=(--pg-conf "$ANDROID_DIR/proguard-rules.pro" --pg-conf "$AAPT_PRO")
while IFS= read -r -d '' pg; do
  R8_PG_ARGS+=(--pg-conf "$pg")
done < <(find "$DEPS_DIR/extracted" -name 'proguard.txt' -print0)

echo "=== [6/7] Shrink & convert classes + deps to DEX with R8 ==="
java -Xmx1024m -cp "$R8_JAR" com.android.tools.r8.R8 \
  --min-api 26 --release \
  --lib "$ANDROID_JAR" \
  "${R8_PG_ARGS[@]}" \
  --output "$BUILD_DIR/dex" \
  "${D8_INPUTS[@]}"
ls -lh "$BUILD_DIR/dex"

echo "=== [7/7] Strip omni.ja bloat, package, 16KB zipalign, and sign Quell.apk ==="
UNALIGNED_APK="$BUILD_DIR/Quell-unaligned.apk"
ALIGNED_APK="$BUILD_DIR/Quell-aligned.apk"
FINAL_APK="$BUILD_DIR/Quell.apk"
STRIPPED_OMNI="$BUILD_DIR/omni.ja"
SRC_OMNI="$DEPS_DIR/extracted/org.mozilla.geckoview_geckoview-arm64-v8a/assets/omni.ja"
if [ -f "$SRC_OMNI" ]; then
  python3 "$ANDROID_DIR/strip_omni.py" "$SRC_OMNI" "$STRIPPED_OMNI"
fi

python3 - "$RES_APK" "$BUILD_DIR/dex" "$BUILD_DIR/lib" "$DEPS_DIR/extracted" "$ANDROID_DIR/assets" "$UNALIGNED_APK" "$STRIPPED_OMNI" <<'PY'
import os, sys, zipfile

res_apk, dex_dir, our_lib_dir, extracted_dir, app_assets_dir, out_apk, stripped_omni = sys.argv[1:8]
SKIP_NATIVE_LIBS = {"libcrashhelper.so", "libcrashtools.so"}

with zipfile.ZipFile(res_apk, "r") as zin, zipfile.ZipFile(out_apk, "w", compresslevel=9) as zout:
    seen = set()
    # 1. Copy compiled resources & AndroidManifest.xml preserving storage method
    for info in zin.infolist():
        data = zin.read(info.filename)
        compress = info.compress_type
        if info.filename == "resources.arsc":
            compress = zipfile.ZIP_STORED
        zout.writestr(info.filename, data, compress_type=compress, compresslevel=9)
        seen.add(info.filename)

    # 2. Add classes*.dex
    for fn in sorted(os.listdir(dex_dir)):
        if fn.endswith(".dex"):
            zout.write(os.path.join(dex_dir, fn), fn, compress_type=zipfile.ZIP_DEFLATED, compresslevel=9)
            seen.add(fn)

    # 3. Add our libquell_core.so (UNCOMPRESSED for extractNativeLibs=false + 16KB alignment)
    for root, _, files in os.walk(our_lib_dir):
        for fn in sorted(files):
            if fn.endswith(".so"):
                full = os.path.join(root, fn)
                rel = os.path.relpath(full, our_lib_dir)
                arc = f"lib/{rel}"
                if arc not in seen:
                    zout.write(full, arc, compress_type=zipfile.ZIP_STORED)
                    seen.add(arc)

    # 3b. Add app assets (built-in extensions like quell_shield)
    if os.path.isdir(app_assets_dir):
        for root, _, files in os.walk(app_assets_dir):
            for fn in sorted(files):
                full = os.path.join(root, fn)
                rel = os.path.relpath(full, app_assets_dir)
                arc = f"assets/{rel}"
                if arc not in seen:
                    zout.write(full, arc, compress_type=zipfile.ZIP_DEFLATED, compresslevel=9)
                    seen.add(arc)

    # 4. Add GeckoView & AAR native libs (arm64-v8a, UNCOMPRESSED) and assets (omni.ja UNCOMPRESSED)
    for name in sorted(os.listdir(extracted_dir)):
        aar = os.path.join(extracted_dir, name)
        jni_arm64 = os.path.join(aar, "jni", "arm64-v8a")
        if os.path.isdir(jni_arm64):
            for fn in sorted(os.listdir(jni_arm64)):
                if fn.endswith(".so") and fn not in SKIP_NATIVE_LIBS:
                    arc = f"lib/arm64-v8a/{fn}"
                    if arc not in seen:
                        zout.write(os.path.join(jni_arm64, fn), arc, compress_type=zipfile.ZIP_STORED)
                        seen.add(arc)
        assets_dir = os.path.join(aar, "assets")
        if os.path.isdir(assets_dir):
            for root, _, files in os.walk(assets_dir):
                for fn in sorted(files):
                    full = os.path.join(root, fn)
                    rel = os.path.relpath(full, assets_dir)
                    arc = f"assets/{rel}"
                    if arc == "assets/omni.ja" and os.path.isfile(stripped_omni):
                        full = stripped_omni
                    if arc not in seen:
                        # omni.ja MUST be stored uncompressed so GeckoView can mmap it directly
                        ctype = zipfile.ZIP_STORED if fn.endswith(".ja") else zipfile.ZIP_DEFLATED
                        zout.write(full, arc, compress_type=ctype, compresslevel=9)
                        seen.add(arc)

print(f"Packaged {len(seen)} entries -> {out_apk}")
PY

zipalign -f -P 16 4 "$UNALIGNED_APK" "$ALIGNED_APK"

KEYSTORE="$BUILD_DIR/quell-debug.jks"
if [ ! -f "$KEYSTORE" ]; then
  keytool -genkeypair -v \
    -keystore "$KEYSTORE" \
    -storepass quell123 \
    -alias quell \
    -keypass quell123 \
    -keyalg RSA \
    -keysize 2048 \
    -validity 10000 \
    -dname "CN=Quell Debug,O=Quell,C=XX"
fi

apksigner sign \
  --ks "$KEYSTORE" \
  --ks-pass pass:quell123 \
  --key-pass pass:quell123 \
  --out "$FINAL_APK" \
  "$ALIGNED_APK"

apksigner verify --verbose "$FINAL_APK"
python3 "$ANDROID_DIR/tests/check_webauthn.py" "$FINAL_APK"
ls -lh "$FINAL_APK"
echo "=== BUILD COMPLETE: $FINAL_APK ==="
