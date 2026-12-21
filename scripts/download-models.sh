#!/bin/sh
# Silero VAD と主な ASR モデルを ./data/models へ取得する (何度実行しても結果は同じ)。
# 引数にエンジン名(sensevoice、reazon-ja、parakeet-ja など)を渡すと、そのエンジンのモデルだけを取得する。引数なしでは、下の既定の 5 つを取得する。
set -e
B=https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models
mkdir -p data/models && cd data/models
[ -f silero_vad.onnx ] || curl -fsSL -o silero_vad.onnx $B/silero_vad.onnx
# 作業用ディレクトリへ展開して最後に名前を変えるので、ダウンロードが中断しても完成したモデルと誤認しない
fetch() {
  [ -d "$2" ] && return 0
  rm -rf "$2.part" && mkdir "$2.part"
  curl -fsSL "$B/$1.tar.bz2" | tar xj -C "$2.part"
  mv "$2.part/$1" "$2" && rmdir "$2.part"
}
# エンジン名ごとに「アーカイブ名 展開先のディレクトリ名」を返す。展開先は SherpaEngine.DIRS と同じにする
archive_of() {
  case "$1" in
    sensevoice) echo "sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17 sensevoice" ;;
    reazon-ja-en) echo "sherpa-onnx-zipformer-ja-en-reazonspeech-2025-01-17 sherpa-onnx-zipformer-ja-en-reazonspeech-2025-01-17" ;;
    reazon-ja) echo "sherpa-onnx-zipformer-ja-reazonspeech-2024-08-01 sherpa-onnx-zipformer-ja-reazonspeech-2024-08-01" ;;
    qwen3-asr) echo "sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25 sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25" ;;
    whisper-small) echo "sherpa-onnx-whisper-small sherpa-onnx-whisper-small" ;;
    parakeet-ja) echo "sherpa-onnx-nemo-parakeet-tdt_ctc-0.6b-ja-35000-int8 sherpa-onnx-nemo-parakeet-tdt_ctc-0.6b-ja-35000-int8" ;;
    *) echo "unknown engine: $1" >&2; exit 2 ;;
  esac
}
if [ $# -eq 0 ]; then set -- sensevoice reazon-ja-en reazon-ja qwen3-asr whisper-small; fi
for engine in "$@"; do
  # shellcheck disable=SC2046
  fetch $(archive_of "$engine")
done
