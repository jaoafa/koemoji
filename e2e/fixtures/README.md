# E2E 用の固定音声

`speech-ja.wav` は、実 Discord の E2E テストで発話側 Bot が再生する固定音声です。

- 内容: 「今日はとても良い天気ですので、公園へ散歩に行きます。」を読み上げた音声
- 形式: 48 kHz、16 bit、ステレオ、前後に 0.3 秒の無音、5.4 秒程度
- 生成: `generate.sh`(Docker が必要)。Open JTalk と、日本語の HTS voice `nitech_jp_atr503_m001`(`hts_voice_nitech_jp_atr503_m001-1.05`、SHA-256 `2e555c88482267b2931c7dbc7ecc0e3df140d6f68fc913aa4822f336c9e0adfc`)で合成します。apt のパッケージの版は固定していないので、再実行しても同じファイルになる保証はありません。作り直したら認識結果を取り直してください。
- ライセンス: 音声モデルは Creative Commons Attribution 3.0 です。Copyright (c) 2003-2012 Nagoya Institute of Technology, Department of Computer Science (The Nitech Japanese Speech Database "NIT ATR503 M001", HTS Working Group)。この音声を再配布するときは、この帰属表示を残してください。

## 判定語

判定は `e2e/src/main/java/koemoji/e2e/Judge.java` にあります。判定語は「今日(きょう)」「とても」「天気」「公園」「散歩」で、3 個以上が含まれ、そのうち 1 個以上が「公園」か「散歩」であれば合格です。全エンジンに同じ判定を使います。

## 認識結果の記録

本番と同じ `UserPipeline` と `Worker` の経路で、E2E の対象の 3 エンジン(sherpa-onnx 2.0.4)に通した結果です。SenseVoice は 10 回、reazon-ja と parakeet-ja は 3 回とも、それぞれ次の同一の文字列になりました。

| エンジン | 認識結果 |
|---|---|
| `sensevoice`(int8、`sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17`) | 今日はとても良い天気ですので、公園へ散歩に行きます。 |
| `reazon-ja`(`sherpa-onnx-zipformer-ja-reazonspeech-2024-08-01`) | とてもよい天気ですので公園へ散歩に行きます |
| `parakeet-ja`(int8、`sherpa-onnx-nemo-parakeet-tdt_ctc-0.6b-ja-35000-int8`) | きょうはとてもよい天気ですので公園へ散歩にきます |

エンジンによって表記が違い、reazon-ja の結果には「今日」がありません。それでも 3 エンジンとも判定語を 4 個以上含むので、1 語を誤認識しても合格します。

モデルや sherpa の版を変えたときは、この確認をやり直し、判定語が通ることを確かめてください。作り直しは人の作業です。依存更新の PR の中では行いません。
