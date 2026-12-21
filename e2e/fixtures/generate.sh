#!/usr/bin/env bash
# E2E 用の固定音声 speech-ja.wav を作り直す。人の作業に限り、依存更新の PR の中では実行しない。
# 使い方: e2e/fixtures/generate.sh  (Docker が必要。出力は e2e/fixtures/speech-ja.wav)
# 作り直したら、README.md の認識結果を取り直し、e2e の Judge の判定語が通ることを確かめる。
set -euo pipefail
cd "$(dirname "$0")"

TEXT='今日はとても良い天気ですので、公園へ散歩に行きます。'
IMAGE='debian:trixie-slim@sha256:faa19aad47c2bab02ff384beff2e98af8a452d6a089015a639b502e123d48979'

docker run --rm -e TEXT="$TEXT" -e OWNER="$(id -u):$(id -g)" -v "$PWD:/out" "$IMAGE" bash -euo pipefail -c '
  apt-get update -qq >/dev/null
  apt-get install -y -qq --no-install-recommends ca-certificates curl open-jtalk open-jtalk-mecab-naist-jdic sox >/dev/null
  cd /tmp
  curl -fsSL -o voice.tgz "https://downloads.sourceforge.net/project/open-jtalk/HTS%20voice/hts_voice_nitech_jp_atr503_m001-1.05/hts_voice_nitech_jp_atr503_m001-1.05.tar.gz"
  echo "2e555c88482267b2931c7dbc7ecc0e3df140d6f68fc913aa4822f336c9e0adfc  voice.tgz" | sha256sum -c -
  tar xzf voice.tgz
  # 48 kHz のモノラルを作り、JDA の送出形式に合わせてステレオにし、前後に 0.3 秒の無音を足す
  echo "$TEXT" | open_jtalk -x /var/lib/mecab/dic/open-jtalk/naist-jdic \
    -m hts_voice_nitech_jp_atr503_m001-1.05/nitech_jp_atr503_m001.htsvoice -s 48000 -ow mono.wav
  sox mono.wav -b 16 -c 2 /out/speech-ja.wav remix 1 1 pad 0.3 0.3
  chown "$OWNER" /out/speech-ja.wav
'
