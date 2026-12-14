#!/bin/bash
# Mac 版打包（build2.sh 是 Windows 版）：用本机 debug 签名。不加 --debug-mode：可调试包会强制开 CheckJNI，MindSpore Lite 的 JNI 会被判错直接闪退（12-13 模拟器实测）。
# 用法：bash app/build_mac.sh            产物 app/build_mac/Yindun-debug.apk
set -e
APP="$(cd "$(dirname "$0")" && pwd)"; OUT="$APP/build_mac"
SDK=~/Library/Android/sdk
BT=$SDK/build-tools/35.0.0
PLATFORM=$SDK/platforms/android-34/android.jar
rm -rf "$OUT"; mkdir -p "$OUT"/{compiled,classes,gen,dex}
$BT/aapt2 compile --dir "$APP/res" -o "$OUT/compiled"
$BT/aapt2 link -o "$OUT/base.apk" -I "$PLATFORM" --manifest "$APP/AndroidManifest.xml" -A "$APP/assets" \
  --java "$OUT/gen" --min-sdk-version 24 --target-sdk-version 34 "$OUT"/compiled/*.flat
find "$APP/src" "$OUT/gen" -name "*.java" > "$OUT/sources.txt"
javac -encoding UTF-8 -source 8 -target 8 -bootclasspath "$PLATFORM" -classpath "$APP/libs/mindspore-lite-java.jar" -nowarn -Xlint:none -d "$OUT/classes" @"$OUT/sources.txt" 2>&1 | grep -v "^warning\|^注\|^Note\|bootstrap" || true
[ -n "$(find "$OUT/classes" -name '*.class' | head -1)" ] || { echo "javac failed"; exit 1; }
find "$OUT/classes" -name "*.class" > "$OUT/classlist.txt"
$BT/d8 --lib "$PLATFORM" --min-api 24 --output "$OUT/dex" @"$OUT/classlist.txt" "$APP/libs/mindspore-lite-java.jar"
cp "$OUT/base.apk" "$OUT/unsigned.apk"
(cd "$OUT/dex" && zip -q -j ../unsigned.apk classes.dex)
# 端侧模型的原生库（MindSpore Lite），放在 lib/<abi>/ 下，与 build2.sh 一致
(cd "$APP/jniLibs" && for abi in arm64-v8a armeabi-v7a; do [ -d "$abi" ] && mkdir -p "$OUT/lib/$abi" && cp "$abi"/*.so "$OUT/lib/$abi/"; done)
(cd "$OUT" && zip -q -r unsigned.apk lib)
$BT/zipalign -f 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"
KS=~/.android/debug.keystore
[ -f $KS ] || keytool -genkeypair -keystore $KS -storepass android -keypass android -alias androiddebugkey -keyalg RSA -validity 10000 -dname "CN=Android Debug" >/dev/null 2>&1
$BT/apksigner sign --ks $KS --ks-pass pass:android --key-pass pass:android --out "$OUT/Yindun-debug.apk" "$OUT/aligned.apk"
ls -lh "$OUT/Yindun-debug.apk"
