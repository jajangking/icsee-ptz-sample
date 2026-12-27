#!/bin/bash
# Build APK sampel PTZ iCSee/FunSDK di device ini (tanpa Gradle).
# Output: build/ptz-sample.apk
# Install: adb install -r build/ptz-sample.apk
set -e
cd "$(dirname "$0")"
ROOT="$PWD"
ICSEE="${ICSEE_DIR:-/root/icsee}"
AJAR="${ANDROID_JAR:-/data/data/com.termux/files/home/android-sdk/platforms/android-36/android.jar}"
[ -f "$ROOT/src/sample/ptzsample/CloudConfig.java" ] || {
  echo "CloudConfig.java tidak ada — salin dari CloudConfig.java.example dulu"; exit 1; }
BUILD="$ROOT/build"
STAGE="$BUILD/stage"

rm -rf "$BUILD"
mkdir -p "$BUILD/stub-classes" "$BUILD/sample-classes" "$BUILD/dex" \
         "$STAGE/assets" "$STAGE/lib/arm64-v8a"

echo "== assets + libs dari iCSee =="
unzip -qo "$ICSEE/apk/base.apk" 'assets/language/*' 'assets/key/*' -d "$BUILD/assets_extract"
unzip -qo "$ICSEE/apk/base.apk" 'assets/banner_res/*' -d "$BUILD/assets_extract" || echo "(banner_res tidak ada di base.apk ini, dilewati)"
cp -r "$BUILD/assets_extract/assets/"* "$STAGE/assets/"
cp "$ICSEE/native/arm64/lib/arm64-v8a/libFunSDK.so" \
   "$ICSEE/native/arm64/lib/arm64-v8a/libvrsoft.so" \
   "$ICSEE/native/arm64/lib/arm64-v8a/libfisheye.so" \
   "$STAGE/lib/arm64-v8a/"
# Runtime + model deteksi AI di sisi HP (vendor di third_party/)
cp "$ROOT/third_party/onnxruntime/libonnxruntime.so" \
   "$ROOT/third_party/onnxruntime/libonnxruntime4j_jni.so" \
   "$STAGE/lib/arm64-v8a/"
cp "$ROOT/third_party/mediapipe/libmediapipe_tasks_jni.so" \
   "$ROOT/third_party/mediapipe/libLiteRt.so" "$STAGE/lib/arm64-v8a/"
mkdir -p "$STAGE/assets/models"
cp "$ROOT/third_party/onnx/yolo11_bayi.onnx" "$STAGE/assets/models/"
cp "$ROOT/third_party/face/det_2.5g.onnx" "$ROOT/third_party/face/w600k_mbf.onnx" "$STAGE/assets/models/"
cp "$ROOT"/third_party/mediapipe/models/* "$STAGE/assets/models/"

echo "== compile stub (hanya untuk javac/d8 --lib) =="
find src/stub -name '*.java' > "$BUILD/stub.list"
javac --release 17 -cp "$AJAR" -d "$BUILD/stub-classes" @"$BUILD/stub.list"
jar cf "$BUILD/stub.jar" -C "$BUILD/stub-classes" .

echo "== compile sampel =="
find src/sample -name '*.java' > "$BUILD/sample.list"
javac --release 17 -cp "$AJAR:$BUILD/stub.jar:$ROOT/third_party/onnxruntime/classes.jar:$ROOT/third_party/mediapipe/tasks-vision.jar:$ROOT/third_party/mediapipe/tasks-core.jar:$ROOT/third_party/mediapipe/guava.jar:$ROOT/third_party/mediapipe/annotation.jar:$ROOT/third_party/mediapipe/protobuf.jar" -d "$BUILD/sample-classes" @"$BUILD/sample.list"
jar cf "$BUILD/sample.jar" -C "$BUILD/sample-classes" .

# Nomor dex sampel harus RUNTUT setelah dex asli: loader berhenti di
# nomor yang hilang (7.9.5_G hanya 7 dex -> sampel classes8.dex, bukan 9).
NEXT_DEX=$(( $(ls "$ICSEE/dex_extract"/classes*.dex | wc -l) + 1 ))
echo "== d8 sampel -> classes${NEXT_DEX}.dex =="
d8 --lib "$AJAR" --lib "$BUILD/stub.jar" --lib "$ROOT/third_party/onnxruntime/classes.jar" --lib "$ROOT/third_party/mediapipe/annotation.jar" --min-api 24 --output "$BUILD/dex" "$BUILD/sample.jar" "$ROOT/third_party/mediapipe/tasks-vision.jar" "$ROOT/third_party/mediapipe/tasks-core.jar" "$ROOT/third_party/mediapipe/protobuf.jar" "$ROOT/third_party/mediapipe/flogger-0.6.jar" "$ROOT/third_party/mediapipe/flogger-system-backend-0.6.jar" "$ROOT/third_party/mediapipe/guava.jar"
cp "$BUILD/dex/classes.dex" "$STAGE/classes${NEXT_DEX}.dex"

echo "== dex asli iCSee =="
cp "$ICSEE/dex_extract/"classes*.dex "$STAGE/"

echo "== aapt2 link manifest+assets =="
aapt2 link -o "$BUILD/base.apk" -I "$AJAR" \
  --manifest AndroidManifest.xml \
  -A "$STAGE/assets" \
  --min-sdk-version 24 --target-sdk-version 36

echo "== masukkan dex + .so ke APK =="
python3 - "$BUILD/base.apk" "$STAGE" <<'PYEOF'
import sys, zipfile, glob, os
apk, stage = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(apk, 'a', zipfile.ZIP_DEFLATED) as z:
    for f in sorted(glob.glob(os.path.join(stage, 'classes*.dex'))):
        z.write(f, os.path.basename(f))
    for f in sorted(glob.glob(os.path.join(stage, 'lib/arm64-v8a/*.so'))):
        z.write(f, 'lib/arm64-v8a/' + os.path.basename(f))
PYEOF

echo "== zipalign + sign =="
KS="$ROOT/sample.keystore"
if [ ! -f "$KS" ]; then
  keytool -genkeypair -keystore "$KS" -storepass sample123 -keypass sample123 \
    -alias sample -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=PTZ Sample" >/dev/null 2>&1
fi
ZA=$(ls /data/data/com.termux/files/home/android-sdk/build-tools/*/zipalign 2>/dev/null | sort -V | tail -1 || true)
[ -n "$ZA" ] || ZA=$(command -v zipalign || true)
if [ -n "$ZA" ]; then
  # best-effort saja: extractNativeLibs=true, jadi .so tidak wajib page-aligned di APK
  "$ZA" -f 4 "$BUILD/base.apk" "$BUILD/aligned.apk" && mv "$BUILD/aligned.apk" "$BUILD/base.apk" || echo "zipalign dilewati"
fi
apksigner sign --ks "$KS" --ks-pass pass:sample123 --key-pass pass:sample123 \
  --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled false \
  --out "$BUILD/ptz-sample.apk" "$BUILD/base.apk"
apksigner verify --print-certs "$BUILD/ptz-sample.apk" | head -3
ls -lh "$BUILD/ptz-sample.apk"
echo "Install: adb install -r $BUILD/ptz-sample.apk"
