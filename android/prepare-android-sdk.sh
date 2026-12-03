#!/usr/bin/env bash
set -euo pipefail

work=$(cd "$(dirname "$0")" && pwd)
sdk="$work/sdk"
downloads="$work/downloads"
mkdir -p "$downloads" "$sdk/jdk" "$sdk/platform"

download() {
    local url=$1 name=$2
    curl --fail --silent --show-error --location --retry 2 --retry-all-errors \
        --connect-timeout 12 --max-time 240 --output "$downloads/$name" "$url"
}

download https://dl.google.com/android/repository/platform-28_r06.zip platform.zip
download https://dl.google.com/android/repository/build-tools_r34-linux.zip tools.zip
download https://cdn.azul.com/zulu/bin/zulu17.70.201-ca-jdk17.0.21.1-linux_x64.tar.gz jdk.tar.gz
(
    cd "$downloads"
    sha1sum --check <<'CHECKSUMS'
9a4e52b1d55bd2e24216b150aafae2503d3efba6  platform.zip
d6d58e0c6925a9e4d9a541e84cd1f405c2f9d2a9  tools.zip
CHECKSUMS
    sha256sum --check <<'CHECKSUMS'
2837aee74267e02106ee6006809bb0de23ccfa43bf5005621517194b79975695  jdk.tar.gz
CHECKSUMS
)

unzip -q -j "$downloads/platform.zip" '*/android.jar' -d "$sdk/platform"
unzip -q "$downloads/tools.zip" -d "$sdk"
mv "$sdk/android-14" "$sdk/tools"
tar -xzf "$downloads/jdk.tar.gz" --strip-components=1 -C "$sdk/jdk"

export JAVA_HOME="$sdk/jdk"
export PATH="$JAVA_HOME/bin:$PATH"
{
    javac -version
    "$sdk/tools/aapt" version
    "$sdk/tools/d8" --version
} | tee "$sdk/versions.txt"
