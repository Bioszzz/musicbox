#!/bin/sh
# 手工构建安卓壳 APK：aapt2 -> javac -> d8 -> 打包 -> zipalign -> apksigner
set -e
HERE=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
cd "$HERE"

SDK="${ANDROID_HOME:-$ANDROID_SDK_ROOT}"
if [ -z "$SDK" ] || [ ! -d "$SDK" ]; then
  echo "没找到 Android SDK。先设环境变量："
  echo "  export ANDROID_HOME=/path/to/sdk"
  exit 1
fi
BT="$SDK/build-tools/35.0.0"
AJ="$SDK/platforms/android-34/android.jar"

OUT=build
rm -rf "$OUT"; mkdir -p "$OUT/classes" "$OUT/dex"

echo "[1/6] aapt2 编译资源"
mkdir -p "$OUT/gen" "$OUT/res"
"$BT/aapt2.exe" compile --dir res -o "$OUT/res/compiled.zip"

echo "[2/6] aapt2 链接清单 + 资源，生成 R.java"
"$BT/aapt2.exe" link -o "$OUT/base.apk" -I "$AJ" \
  --manifest AndroidManifest.xml \
  -R "$OUT/res/compiled.zip" \
  --java "$OUT/gen" \
  --min-sdk-version 21 --target-sdk-version 34

echo "[3/6] javac 编译（含 R.java）"
javac --release 8 -cp "$AJ" -d "$OUT/classes" \
  $(find "$OUT/gen" -name '*.java') src/com/biozzz/musicbox/*.java

echo "[4/6] d8 转 dex"
"$BT/d8.bat" --lib "$AJ" --min-api 21 --output "$OUT/dex" \
  $(find "$OUT/classes" -name '*.class')

echo "[5/6] 打包 dex 进 apk + zipalign"
python - "$OUT" <<'PY'
import sys, zipfile, shutil, pathlib
out = pathlib.Path(sys.argv[1])
src, dst = out/"base.apk", out/"withdex.apk"
shutil.copy(src, dst)
with zipfile.ZipFile(dst, "a") as z:
    z.write(out/"dex/classes.dex", "classes.dex")
print("  dex 已并入")
PY
"$BT/zipalign.exe" -f 4 "$OUT/withdex.apk" "$OUT/aligned.apk"

echo "[6/6] 签名"
if [ ! -f debug.keystore ]; then
  keytool -genkeypair -keystore debug.keystore -alias dbg \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass android -keypass android \
    -dname "CN=MusicBox, O=Local, C=CN"
fi
"$BT/apksigner.bat" sign --ks debug.keystore --ks-pass pass:android \
  --key-pass pass:android --out MusicBox.apk "$OUT/aligned.apk"

echo "=== 完成 ==="
ls -lh MusicBox.apk
