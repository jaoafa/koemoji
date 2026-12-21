#!/usr/bin/env bash
# sherpa-onnx は Maven Central にないので、token score を有効にした Java と JNI の API をビルドする。
set -euo pipefail
cd "$(dirname "$0")/.."
V=$(grep -oP '<sherpa.version>\K[^<]+' pom.xml)
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT

curl -fsSL -o "$tmp/source.tar.gz" "https://github.com/k2-fsa/sherpa-onnx/archive/refs/tags/v$V.tar.gz"
mkdir "$tmp/source"
tar -xzf "$tmp/source.tar.gz" --strip-components=1 -C "$tmp/source"
git -C "$tmp/source" apply --check "$PWD/patches/sherpa-confidence.patch"
git -C "$tmp/source" apply "$PWD/patches/sherpa-confidence.patch"

# kaldi_native_io は Python バインディングを無効にしても find_package(Python3) を無条件に実行する。
# 値は Python 側のターゲット (ビルドしない) でしか使われないので、インタプリタを入れずダミーを渡して回避する。
cmake -S "$tmp/source" -B "$tmp/build" \
  -DCMAKE_BUILD_TYPE=Release \
  -DCMAKE_INSTALL_PREFIX="$tmp/install" \
  -DBUILD_SHARED_LIBS=ON \
  -DPYTHON_EXECUTABLE=/bin/false \
  -DSHERPA_ONNX_ENABLE_BINARY=OFF \
  -DSHERPA_ONNX_ENABLE_C_API=OFF \
  -DSHERPA_ONNX_ENABLE_JNI=ON \
  -DSHERPA_ONNX_ENABLE_PORTAUDIO=OFF \
  -DSHERPA_ONNX_ENABLE_SPEAKER_DIARIZATION=OFF \
  -DSHERPA_ONNX_ENABLE_TTS=OFF \
  -DSHERPA_ONNX_BUILD_C_API_EXAMPLES=OFF
cmake --build "$tmp/build" --parallel 2
cmake --install "$tmp/build"

mvn -q -B -f "$tmp/source/sherpa-onnx/java-api/pom.xml" -DskipTests package
# install-file はリポジトリの pom を読まないよう $tmp で実行する (Docker のこの層には app/pom.xml がなく、ルートの pom が宣言する app モジュールを解決できない)。
(cd "$tmp" && mvn -q -B install:install-file \
  -Dfile="$tmp/source/sherpa-onnx/java-api/target/sherpa-onnx-jvm-$V.jar" \
  -DgroupId=com.k2fsa.sherpa.onnx -DartifactId=sherpa-onnx-jvm -Dversion="$V" -Dpackaging=jar)

curl -fsSL -o "$tmp/native.jar" "https://github.com/k2-fsa/sherpa-onnx/releases/download/v$V/sherpa-onnx-native-lib-linux-x64-$V.jar"
mkdir "$tmp/native"
jar xf "$tmp/native.jar" -C "$tmp/native"
install -m 0644 "$tmp/install/lib/libsherpa-onnx-jni.so" \
  "$tmp/native/sherpa-onnx/native/linux-x64/libsherpa-onnx-jni.so"
jar uf "$tmp/native.jar" -C "$tmp/native" sherpa-onnx/native/linux-x64/libsherpa-onnx-jni.so
(cd "$tmp" && mvn -q -B install:install-file \
  -Dfile="$tmp/native.jar" \
  -DgroupId=com.k2fsa.sherpa.onnx -DartifactId=sherpa-onnx-native-lib-linux-x64 -Dversion="$V" -Dpackaging=jar)
