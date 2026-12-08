#!/usr/bin/env bash
# Build an isolated instrumentation APK from the production Judge, TinyBert and assets.
set -euo pipefail
if [[ $# != 3 ]]; then
    echo "Usage: $0 <short-text-100.csv> <emulator-serial> <fresh-report.json>" >&2
    exit 2
fi
input=$1
serial=$2
report=$3
root=$(cd "$(dirname "$0")/.." && pwd)
app=$root/app
sdk=${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}
bt=$sdk/build-tools/${ANDROID_BUILD_TOOLS:-35.0.0}
platform=$sdk/platforms/${ANDROID_PLATFORM:-android-34}/android.jar
adb=("$sdk/platform-tools/adb" -s "$serial")
pkg=com.yindun.tinybertbench
tmp=$(mktemp -d)
installed=
cleanup() {
    if [[ -n $installed ]]; then
        "${adb[@]}" uninstall "$pkg" >/dev/null 2>&1 || true
    fi
    rm -rf "$tmp"
}
trap cleanup EXIT
[[ ! -e "$report" ]]
[[ $serial == emulator-* ]] || { echo "Select an Android emulator" >&2; exit 2; }
if "${adb[@]}" shell pm path "$pkg" | grep -q '^package:'; then
    echo "Benchmark package already installed on this emulator" >&2
    exit 2
fi
mkdir -p "$tmp"/{assets,classes,dex,lib/arm64-v8a,lib/armeabi-v7a}
cp "$app"/assets/{rules.json,tinybert_cls.ms,tinybert_vocab.txt} "$tmp/assets/"
cp "$app"/jniLibs/arm64-v8a/*.so "$tmp/lib/arm64-v8a/"
cp "$app"/jniLibs/armeabi-v7a/*.so "$tmp/lib/armeabi-v7a/"
python3 - "$input" "$tmp/assets/benchmark.jsonl" <<'PY'
from collections import Counter
import csv
import json
import sys

with open(sys.argv[1], encoding="utf-8-sig", newline="") as source:
    rows = list(csv.DictReader(source))
if (Counter(row["分组"] for row in rows) != {"诈骗": 50, "正常": 50}
        or {row["编号"] for row in rows} != {f"{g}{i:02d}" for g in "AB" for i in range(1, 51)}
        or any(not row["正文"].strip() or (row["编号"][0] == "A") != (row["分组"] == "诈骗")
               for row in rows)):
    sys.exit("需要包含 A01～A50、B01～B50 的冻结短文本-100 完整 CSV")
with open(sys.argv[2], "w", encoding="utf-8") as out:
    for row in rows:
        out.write(json.dumps({"text": row["正文"], "fraud": row["分组"] == "诈骗"},
                             ensure_ascii=False) + "\n")
PY
cat > "$tmp/AndroidManifest.xml" <<'XML'
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.yindun.tinybertbench">
  <uses-sdk android:minSdkVersion="24" android:targetSdkVersion="34"/>
  <application android:extractNativeLibs="true"/>
  <instrumentation android:name="com.yindun.guard.TinyBertBenchmark"
                   android:targetPackage="com.yindun.tinybertbench"/>
</manifest>
XML
"$bt/aapt2" link -I "$platform" --manifest "$tmp/AndroidManifest.xml" -A "$tmp/assets" -o "$tmp/base.apk"
javac -encoding UTF-8 -source 8 -target 8 -bootclasspath "$platform" \
    -cp "$app/libs/mindspore-lite-java.jar" -d "$tmp/classes" \
    "$app/src/com/yindun/guard/Judge.java" "$app/src/com/yindun/guard/TinyBert.java" \
    "$root/tools/android/TinyBertBenchmark.java"
jar cf "$tmp/classes.jar" -C "$tmp/classes" .
"$bt/d8" --lib "$platform" --min-api 24 --output "$tmp/dex" \
    "$tmp/classes.jar" "$app/libs/mindspore-lite-java.jar"
mv "$tmp/dex/classes.dex" "$tmp/"
(cd "$tmp" && zip -q -r base.apk classes.dex lib)
"$bt/zipalign" -f 4 "$tmp/base.apk" "$tmp/aligned.apk"
keytool -genkeypair -keystore "$tmp/bench.jks" -storepass benchmark -keypass benchmark \
    -alias bench -keyalg RSA -validity 1 -dname "CN=Yindun Android Benchmark" >/dev/null 2>&1
"$bt/apksigner" sign --ks "$tmp/bench.jks" --ks-pass pass:benchmark --out "$tmp/benchmark.apk" "$tmp/aligned.apk"
"${adb[@]}" install --no-streaming "$tmp/benchmark.apk"
installed=yes
"${adb[@]}" shell am instrument -w "$pkg/com.yindun.guard.TinyBertBenchmark" | tee "$tmp/result.txt"
python3 - "$tmp/result.txt" "$input" "$report" <<'PY'
import hashlib
import json
from pathlib import Path
import sys

output = Path(sys.argv[1]).read_text().splitlines()
summary = next((line.split("=", 1)[1] for line in output
                if line.startswith("INSTRUMENTATION_RESULT: summary=")), None)
if summary is None:
    sys.exit("Android instrumentation did not return metrics")
data = json.loads(summary)
data["inputMd5"] = hashlib.md5(Path(sys.argv[2]).read_bytes()).hexdigest()
with open(sys.argv[3], "x", encoding="utf-8") as out:
    json.dump(data, out, ensure_ascii=False, indent=2)
    out.write("\n")
PY
