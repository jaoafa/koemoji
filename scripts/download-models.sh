#!/bin/sh
# Silero VAD と主な ASR モデルを ./data/models へ取得する (何度実行しても結果は同じ)。
# 引数にエンジン名(sensevoice、reazon-ja、parakeet-ja など)を渡すと、そのエンジンのモデルだけを取得する。引数なしでは、下の既定の 5 つを取得する。
# エンジン名・展開先・アーカイブ名・SHA-256 の対応は app/src/main/resources/models.tsv にあり、アプリと共有する。
# 環境変数 MODELS_TABLE と MODELS_BASE_URL は、テストが対応表と取得元を差し替えるためのもの。
set -e
root=$(cd "$(dirname "$0")/.." && pwd)
table=${MODELS_TABLE:-$root/app/src/main/resources/models.tsv}
base=${MODELS_BASE_URL:-https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models}
tab=$(printf '\t')
mkdir -p data/models && cd data/models
# 確定先と同じファイルシステムに作る。検証後の mv が、コピー途中の欠けたファイルを残さない
work=$(mktemp -d ./.download.XXXXXX)
trap 'rm -rf "$work"' EXIT

# 取得して SHA-256 を検証する。検証に成功するまで、確定先は作らない。
download() {
    curl -fsSL --connect-timeout 30 --speed-limit 1024 --speed-time 60 -o "$work/file" "$base/$1"
    if ! echo "$2  $work/file" | sha256sum -c - >/dev/null 2>&1; then
        echo "sha256 mismatch for $1: expected $2, actual $(sha256sum "$work/file" | cut -d' ' -f1)" >&2
        exit 1
    fi
}

# 対応表から名前の行を探し、見つかれば dir、archive、sha256 に値を入れて返す。
lookup() {
    while IFS=$tab read -r name dir archive sha256; do
        if [ "$name" = "$1" ]; then return 0; fi
    done < "$table"
    return 1
}

if [ ! -f silero_vad.onnx ]; then
    lookup vad
    download "$archive" "$sha256"
    mv "$work/file" silero_vad.onnx
fi

# 作業用ディレクトリへ展開して最後に名前を変えるので、ダウンロードが中断しても完成したモデルと誤認しない
fetch() {
    [ -d "$dir" ] && return 0
    download "$archive.tar.bz2" "$sha256"
    rm -rf "$dir.part" && mkdir "$dir.part"
    tar xj --strip-components=1 -C "$dir.part" -f "$work/file"
    mv "$dir.part" "$dir"
}

if [ $# -eq 0 ]; then set -- sensevoice reazon-ja-en reazon-ja qwen3-asr whisper-small; fi
for engine in "$@"; do
    if [ "$engine" = vad ] || ! lookup "$engine"; then
        echo "unknown engine: $engine" >&2
        exit 2
    fi
    fetch
done
