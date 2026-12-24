#!/usr/bin/env bash
# sherpa-onnx は Maven Central にないので、token score を有効にした Java と JNI の API をビルドする。
set -euo pipefail
cd "$(dirname "$0")/.."
# Docker は、この層のキャッシュを保つため pom.xml を置かずに SHERPA_VERSION で版を渡す
V=${SHERPA_VERSION:-$(grep -oP '<sherpa.version>\K[^<]+' pom.xml)}
# 取得物の SHA-256。sherpa.version を上げるときは、新しい版のソース tarball とネイティブ jar を取得して計測し、ここへ足す。
case "$V" in
  2.0.4)
    SOURCE_SHA256=f3688e5c97c6f2bf8cfd2bcfb4740005373a281054663162c52b026eebca2de1
    NATIVE_SHA256=86cf220f4020e0a921066a6cc0b20b35d706d560f1ef1b6071da0f72f7662fbf ;;
  *)
    echo "no pinned sha256 for sherpa-onnx $V: add it to scripts/install-sherpa.sh" >&2
    exit 1 ;;
esac
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT

# 取得して SHA-256 を検証する。検証に失敗したら、展開やビルドへ進まず終了する。
download() {
  curl -fsSL --connect-timeout 30 --speed-limit 1024 --speed-time 60 -o "$2" "$1"
  echo "$3  $2" | sha256sum -c - >/dev/null || { echo "sha256 mismatch for $1" >&2; exit 1; }
}

download "https://github.com/k2-fsa/sherpa-onnx/archive/refs/tags/v$V.tar.gz" "$tmp/source.tar.gz" "$SOURCE_SHA256"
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

download "https://github.com/k2-fsa/sherpa-onnx/releases/download/v$V/sherpa-onnx-native-lib-linux-x64-$V.jar" "$tmp/native.jar" "$NATIVE_SHA256"
mkdir "$tmp/native"
jar xf "$tmp/native.jar" -C "$tmp/native"
install -m 0644 "$tmp/install/lib/libsherpa-onnx-jni.so" \
  "$tmp/native/sherpa-onnx/native/linux-x64/libsherpa-onnx-jni.so"
jar uf "$tmp/native.jar" -C "$tmp/native" sherpa-onnx/native/linux-x64/libsherpa-onnx-jni.so
(cd "$tmp" && mvn -q -B install:install-file \
  -Dfile="$tmp/native.jar" \
  -DgroupId=com.k2fsa.sherpa.onnx -DartifactId=sherpa-onnx-native-lib-linux-x64 -Dversion="$V" -Dpackaging=jar)
