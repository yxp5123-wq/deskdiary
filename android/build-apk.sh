#!/usr/bin/env bash
set -euo pipefail

source_dir=$(cd "$(dirname "$0")" && pwd)
sdk="${DESKDIARY_ANDROID_SDK:-$source_dir/sdk}"
export JAVA_HOME="$sdk/jdk"
export PATH="$JAVA_HOME/bin:$PATH"
tools="$sdk/tools"
platform="$sdk/platform/android.jar"
src="$source_dir"
out="$source_dir/build"
artifacts="${ARTIFACTS_DIR:-$out/artifacts}"
apk="$artifacts/deskdiary-unsigned.apk"

mkdir -p "$out/classes" "$out/dex" "$artifacts"
onnx_version=1.21.1
onnx_url="https://repo.maven.apache.org/maven2/com/microsoft/onnxruntime/onnxruntime-android/${onnx_version}/onnxruntime-android-${onnx_version}.aar"
if [ -n "${DESKDIARY_ONNX_AAR:-}" ]; then
    cp "$DESKDIARY_ONNX_AAR" "$out/onnxruntime.aar"
elif [ -s "$out/onnxruntime.aar" ]; then
    :
else
    curl -fsSL --retry 3 --max-time 360 "$onnx_url" -o "$out/onnxruntime.aar"
fi
printf '%s  %s\n' 30e594a4b9246fe3ca25768570e90f71e6d33ceb7b7dd72f92dcd7c267611d3f "$out/onnxruntime.aar" | sha256sum -c -
unzip -p "$out/onnxruntime.aar" classes.jar > "$out/onnxruntime.jar"
sha256sum "$out/onnxruntime.aar" > "$artifacts/onnxruntime.sha256"
test -s "$out/onnxruntime.jar"
javac -encoding UTF-8 -source 8 -target 8 -bootclasspath "$platform:$tools/core-lambda-stubs.jar" \
    -classpath "$out/onnxruntime.jar" -d "$out/classes" "$src"/*.java
mapfile -d '' -t classes < <(find "$out/classes" -name '*.class' -print0 | sort -z)
"$tools/d8" --release --min-api 28 --lib "$platform" --output "$out/dex" "${classes[@]}" "$out/onnxruntime.jar"

"$tools/aapt" package -f -M "$src/AndroidManifest.xml" -I "$platform" \
    -S "$src/res" -A "$src/assets" -F "$out/unsigned.apk"
python3 - "$out" <<'PY'
from pathlib import Path
import sys
from zipfile import ZIP_DEFLATED, ZIP_STORED, ZipFile

out = Path(sys.argv[1])
with ZipFile(out / "unsigned.apk", "a", compression=ZIP_DEFLATED) as apk, ZipFile(out / "onnxruntime.aar") as onnx:
    for dex in sorted((out / "dex").glob("classes*.dex")):
        apk.write(dex, dex.name)
    libraries = [name for name in onnx.namelist() if name.startswith("jni/arm64-v8a/") and name.endswith(".so")]
    if not any(name.endswith("libonnxruntime4j_jni.so") for name in libraries):
        raise RuntimeError("Missing arm64 ONNX Runtime libraries")
    for name in libraries:
        apk.writestr(name.replace("jni/", "lib/", 1), onnx.read(name), compress_type=ZIP_STORED)
PY
"$tools/zipalign" -p -f 4 "$out/unsigned.apk" "$apk"
"$tools/zipalign" -c 4 "$apk"
"$tools/aapt" dump badging "$apk"
"$tools/aapt" dump permissions "$apk"
(
    cd "$artifacts"
    sha256sum deskdiary-unsigned.apk > SHA256SUMS
)
