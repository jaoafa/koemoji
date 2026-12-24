# 設定

koemoji の設定は環境変数で行います。この文書に、すべての環境変数、Azure のエンジン、発話検出・認識の調整、updater の環境変数、モデルの取得をまとめます。変数名だけを並べた雛形は [`.env.example`](../.env.example) にあります。

## どの変数をどこに書くか

- **`.env` に書く**: 通常の変数はすべて、リポジトリ直下の `.env` に書きます。同梱の `compose.yaml` が `env_file: .env` でコンテナへ渡します。例えば複数のエンジンを比較するときは、`.env` に `ASR_ENGINES=sensevoice,reazon-ja` と書きます。シェルで `ASR_ENGINES=... docker compose up` と指定しても、`koemoji` コンテナには渡りません。
- **`compose.yaml` が `.env` で上書きできる形にしているもの**: `HEALTH_PORT`(既定 `8080`)、`MODE`(既定 `all`)、`UPDATE_CONTROL_SECRET`、`KOEMOJI_IMAGE`(コンテナのイメージ。[運用](operations.md#イメージの版を固定する)を参照)。
- **`compose.yaml` で値を固定しているもの**: `ASR_THREADS`(`2`)、`ASR_LANGUAGE`(`ja`)、`ASR_PAD_MS`(`300`)は、`compose.yaml` の `environment:` に固定の値で書かれています。`.env` に書いても効きません。変えるときは `compose.yaml` を編集してください。
- **`updater` に渡すもの**: `updater` サービスは `.env` を読みません。`UPDATER_*` と `LOG_LEVEL` を指定するときは、`compose.yaml` の `updater` の `environment:` に書きます(「updater の環境変数」を参照)。

## 環境変数

| 変数 | 既定値 | 説明 |
|---|---|---|
| `DISCORD_TOKEN` | (必須) | Bot のトークン |
| `UPDATE_CONTROL_SECRET` | (空) | updater とアプリ間の更新制御 API 認証に使う共有 secret。空の場合は自動更新を無効にします |
| `MODE` | `all` | `all`、`capture`、`worker` のいずれか。分けるとワーカーだけをスケールできます。両者は `QUEUE_DB` と `AUDIO_DIR` を共有します |
| `ASR_ENGINES` | `sensevoice` | すべての発話を送るエンジン(カンマ区切り。同じエンジンを 2 回書くと起動時にエラーになります) |
| `MESSAGE_FORMAT` | `` `{user}`: `{text}` `` | 投稿メッセージの書式。`{user}`、`{text}`、`{engine}` が使えます。既定以外の書式では、`{user}` と `{text}` の Markdown は無効化されて投稿されます(`` `{text}` `` のようにコードスパンで囲むと、エスケープのバックスラッシュが見えます)。同じ投稿先 channel を使う engine が複数あり、書式に `{engine}` が無い場合は先頭に `[engine 名] ` が付きます |
| `WORKER_ENGINES` | `ASR_ENGINES` と同じ | 1 エントリにつきワーカースレッドを 1 つ起動します。`name:N` で N 個 |
| `ASR_THREADS` | `4` | ワーカー 1 つあたりの ONNX スレッド数(1 以上)。同梱の `compose.yaml` は `2` に固定しています |
| `ASR_LANGUAGE` | `ja` | SenseVoice / Whisper への言語ヒント(空なら自動判定)。同梱の `compose.yaml` は `ja` に固定しています |
| `INCLUDE_BOTS` | `true` | 他の bot の音声も文字起こしする(`true` か `false` のみ) |
| `HEALTH_PORT` | `8080` | `/health` と `/metrics` の HTTP ポート(`0` で無効。無効のときは Docker の `HEALTHCHECK` も常に成功しますが、`0` のままでは自動更新が動きません。updater が health check できず、`invalid health port` で更新を拒否するためです。`.env` で変えられます) |
| `HEALTH_MAX_QUEUE_AGE_SEC` | `1800` | worker を持つプロセスで、担当エンジンの queued ジョブが最も古いものでもこの秒数を超えて待っていたら、`/health` が 503 を返します(`0` で無効) |
| `QUEUE_STALL_WARN_SEC` | `300` | queued ジョブがこの秒数を超えて待っているエンジンについて、60 秒ごとに WARN ログを出します(`0` で無効) |
| `JOB_START_WAIT_WARN_SEC` | `5` | ジョブが実行可能になってから、この秒数を超えて待って開始されたとき、worker が WARN ログを出し、`/metrics` の `koemoji_jobs_slow_start_5m` に数えます(`0` で無効。無効のときは系列も出しません) |
| `AGREEMENT_LOW_THRESHOLD` | `0.5` | 発話のエンジン間の平均一致度 (0〜1) がこの値未満なら、`utterance_quality.low_agreement` に印を付けます。較正していない仮の値です |
| `MODELS_DIR`、`VAD_MODEL`、`AUDIO_DIR`、`QUEUE_DB` | `Config.java` 参照 | 各種パス。Docker イメージでは `/data` 以下に設定済みです |

この表の既定値は、環境変数を指定しなかったときのアプリの値です。同梱の `compose.yaml` で固定している変数は、冒頭の「どの変数をどこに書くか」を参照してください。

エンジン: `sensevoice`、`reazon-ja`、`reazon-ja-en`、`qwen3-asr`、`whisper-small`、`whisper-turbo`、`parakeet-ja`、`dolphin-small`(`app/src/main/resources/models.tsv` 参照)、`azure-mai-transcribe-2`(次節)。

## モデルの取得

モデルは `./data/models` に置かれ、キャッシュされます。

- **起動時**: 取得するのは Silero VAD と、設定したエンジンのモデルだけです。`MODE=all` では両方を取得します。`MODE=capture` は VAD だけ、`MODE=worker` は `WORKER_ENGINES` のエンジンだけです。ほかのエンジンのモデルは、そのエンジンを設定して起動したときに取得されます。
- **事前の取得**: `docker compose run --rm --no-deps koemoji download-models` を実行すると、`MODE` と `ASR_ENGINES`(`MODE=worker` では `WORKER_ENGINES`)の設定が使うモデルを取得して終了します。Discord には接続せず、キューの DB にも触れません。失敗すると 0 以外で終了します。
- **検証**: 起動時の取得も `download-models` も、`app/src/main/resources/models.tsv` に固定した SHA-256 と一致したものだけをキャッシュに置きます。取得した版のハッシュはモデルの横の `.sha256` に記録し、`models.tsv` が変わったモデルは取り直します。応答が止まったとき(接続は 30 秒、読み取りは 60 秒)や、途中で切れたとき、ハッシュが一致しないときは、エラーで終了します。`models.tsv` はエンジン名、展開先、アーカイブ名、ハッシュの対応表です。

## Azure MAI-Transcribe-2-Streaming

`azure-mai-transcribe-2` は、Azure の MAI-Transcribe-2-Streaming を OpenAI Realtime 互換の WebSocket で使うクラウドのエンジンです。public preview のため、Microsoft は本番での利用を勧めていません。Discord の音声が Azure へ送信されるので、`ASR_ENGINES` に挙げたときだけ有効になります。

| 変数 | 説明 |
|---|---|
| `AZURE_MAI_ENDPOINT` | Foundry リソースのルート URL(例: `https://<リソース名>.services.ai.azure.com`) |
| `AZURE_MAI_API_KEY` | API キー。Microsoft Entra 認証には対応していません |
| `AZURE_MAI_DEPLOYMENT_NAME` | Foundry にデプロイした MAI-Transcribe-2-Streaming のデプロイ名 |

- 接続は発話ごとに 1 本持ち、同じ発話の次のジョブでは前回送った続きだけを送ります。確定は、VAD が発話の終わりを検出した final ジョブで commit して受け取ります。commit 済みの接続は、次の発話のために 4 本まで保持して使い回します。
- 接続はワーカースレッドに固定されるため、このエンジンのワーカーは 1 スレッドだけです(`WORKER_ENGINES` で `:2` 以上にすると起動時にエラーになります)。複数のワーカープロセスに分けると、発話の途中でプロセスが替わるたびに接続を張り直して先頭から送り直します。
- 続きを送る方式のため、このエンジンには `ASR_PAD_MS` の前後の無音と `ASR_NORMALIZE_ENGINES` の正規化を適用しません。信頼度を返さないので、`ASR_MIN_AVG_LOG_PROB_BY_ENGINE` も効きません。効かない設定を黙って受け付けないよう、`ASR_PAD_MS_BY_ENGINE`、`ASR_NORMALIZE_ENGINES`、`ASR_MIN_AVG_LOG_PROB_BY_ENGINE` にこのエンジンを書くと起動時にエラーになります。
- 複数人の発話が重なっても、発話ごとの接続があるので張り直しは起きません。同時に進む発話は 8 つまでで、9 つ以上になると最も長く使われていない発話の接続を閉じ、その発話の次のジョブは先頭から送り直します。結果は正しく出ます。接続の確立(1〜2 秒)は、保持している空きの接続が足りないとき、ワーカーの上で 1 本ずつ起きます。
- partial の間隔は既定で 500 ms です(`ASR_PARTIAL_MS_BY_ENGINE` で変えられます)。続きの音声を送るだけなので、間隔を短くしても負荷はほとんど増えず、音声が Azure に届くまでの遅れが縮みます。他のエンジンの間隔は変わりません。
- 言語は `ASR_LANGUAGE` を渡します。空にすると自動判定です。

## 発話検出・認識の調整

通常は変更不要です。

| 変数 | 既定値 | 説明 |
|---|---|---|
| `ASR_PAD_MS` | `0` | ASR に渡す音声の前後に足す無音の長さ(同梱の `compose.yaml` は `300` に固定しています)。全エンジンの既定で、エンジン別に変えるには `ASR_PAD_MS_BY_ENGINE` を使います。長い発話では、入力が 30 秒を超えない分だけ足します |
| `ASR_PAD_MS_BY_ENGINE` | (空) | エンジン別のパディング(ミリ秒)。`name:ms` のカンマ区切りで、例は `sensevoice:0,reazon-ja:600`。指定のないエンジンは `ASR_PAD_MS` を使います |
| `ASR_NORMALIZE_ENGINES` | (空) | 音量正規化を有効にするエンジン(カンマ区切り)。空なら全エンジンで無効です |
| `ASR_NORMALIZE_TARGET_DBFS` | `-20` | 正規化の目標 RMS(dBFS) |
| `ASR_NORMALIZE_MAX_GAIN_DB` | `20` | 正規化で増幅するゲインの上限(dB)。減衰には効きません |
| `ASR_NORMALIZE_PEAK` | `0.99` | 正規化後のピーク(絶対値)の上限 |
| `ASR_NORMALIZE_SILENCE_DBFS` | `-60` | 正規化で、RMS がこの値(dBFS)未満の音声は増幅しない閾値。`ASR_NORMALIZE_ENGINES` のエンジンにだけ効きます |
| `ASR_DECODING_METHOD` | `greedy_search` | 全エンジンの既定のデコード方式(`greedy_search`、`modified_beam_search`) |
| `ASR_DECODING_METHOD_BY_ENGINE` | (空) | エンジン別のデコード方式。`name:method` のカンマ区切りで、例は `reazon-ja:modified_beam_search`。指定のないエンジンは `ASR_DECODING_METHOD` を使います |
| `ASR_MAX_ACTIVE_PATHS` | `4` | `modified_beam_search` のビーム幅(1 以上)。`greedy_search` では使われません |
| `ASR_BLANK_PENALTY_BY_ENGINE` | (空) | エンジン別の blank penalty。`name:value` のカンマ区切りで、`value` は有限の 0 以上の数、例は `reazon-ja:1.0`。指定のないエンジンは 0(blank penalty なし)です |
| `ASR_MIN_PEAK` | `0.05` | 発話全体の最大振幅(絶対値、0 以上 1 以下)がこの値未満の発話は、認識せずに破棄して投稿しません。`0` で無効です |
| `ASR_MIN_AVG_LOG_PROB_BY_ENGINE` | (空) | エンジン別の、確信度のしきい値(平均対数確率)。`name:value` のカンマ区切りで、`value` は有限の 0 以下の数、例は `reazon-ja:-0.5`。しきい値を下回る出力は、そのエンジンの結果だけ破棄します。確信度が得られるのは `reazon-ja`、`reazon-ja-en`、`parakeet-ja`、`sensevoice`、`dolphin-small` です。空なら無効です |
| `ASR_SENSEVOICE_ITN` | `true` | sensevoice の逆テキスト正規化(`true`、`false`)。`false` にすると句読点が付かなくなります。他のエンジンには影響しません |
| `PARTIAL_INTERVAL_MS` | `2000` | partial 認識の間隔(1 以上) |
| `ASR_PARTIAL_MS_BY_ENGINE` | (空。組み込みの既定で `azure-mai-transcribe-2:500`) | エンジンごとの partial 認識の間隔(`name:ms`、カンマ区切り)。書いていないエンジンは `PARTIAL_INTERVAL_MS` を使います |
| `MAX_UTTERANCE_MS` | `30000` | この長さで発話を確定し、続きを新しい発話として扱います(1 以上 30000 以下。エンジンが受け付ける入力は 30 秒までなので、それを超える値は起動時にエラーになります) |
| `VAD_THRESHOLD` | `0.5` | Silero の発話確率のしきい値(0 以上 1 以下) |
| `VAD_START_MS` / `VAD_END_SILENCE_MS` / `VAD_PREROLL_MS` | `96` / `1000` / `320` | 発話開始とみなす連続長、発話終了とみなす無音長、開始検出より前に残しておく音声の長さ(`VAD_END_SILENCE_MS` は 1 以上、`VAD_START_MS` と `VAD_PREROLL_MS` は 0 以上) |
| `MIN_UTTERANCE_MS` | `300` | これより短い発話は捨てます(0 以上。`0` で捨てません)。ただし partial をすでに登録した発話は、短くても final で閉じます |
| `AUDIO_TTL_MIN` / `FAILED_AUDIO_TTL_MIN` | `30` / `1440` | すべての final が確定してから、音声を削除するまでの時間。`FAILED_AUDIO_TTL_MIN` は正の値を指定します |
| `RETRY_MAX` / `RETRY_BACKOFF_MS` | `5` / `2000` | final ジョブの再試行回数(0 以上。`0` で再試行しません)と、指数バックオフの基準時間 |

ASR に渡す前の音声には、正規化、パディングの順に処理を適用します。partial と final のどちらにも同じ処理がかかります。RMS が `ASR_NORMALIZE_SILENCE_DBFS`(既定 -60 dBFS)未満の音声は、ノイズから誤った文字が出るのを避けるため、正規化しても増幅しません。

`modified_beam_search` が使えるのは transducer 系の `reazon-ja` と `reazon-ja-en` だけです。それ以外のエンジンに指定すると、起動時に拒否されます(sherpa-onnx は未対応の値でプロセスごと終了するため)。複数のエンジンを同時に動かすときは、`ASR_DECODING_METHOD_BY_ENGINE` でエンジンを指定してください。精度と CPU 負荷への効果は検証していないので、既定のまま使い、変えるときは replay で同じ発話を比べてから決めてください。replay はデコード方式を条件として振れないので、環境変数を変えて `--out` を分けて 2 回実行し、結果を比べます。出力にはデコード方式が記録されません。

blank penalty は、transducer 系の `reazon-ja` と `reazon-ja-en` だけで使えます。それ以外のエンジンに 0 より大きい値を指定すると、黙って無視されるのを避けるため、起動時に拒否されます。発話の先頭や末尾の語が落ちるときに、`ASR_PAD_MS_BY_ENGINE` を増やす方法と併用すると改善する場合があります。効果は音声や sherpa-onnx のバージョンで変わるので、変えるときは replay で、環境変数を変えて `--out` を分けて 2 回実行し、同じ発話を比べてから決めてください。blank penalty を変えると、確信度(認識結果に付く `(nnn%)`)も変わります(試した例では少し下がりました)。設定の異なる確信度の値を、単純に比べないでください。

ほぼ無音の発話は、ASR が幻覚の文字列を出すので、投稿する前に破棄します。最大振幅は、正規化の前の音声で測ります。確信度の判定は、`ASR_MIN_AVG_LOG_PROB_BY_ENGINE` に挙げたエンジンの出力だけに働き、発話全体は破棄しません。確信度が得られないエンジンには効きません。確信度の値は blank penalty や `modified_beam_search` で変わるので、しきい値を決めるときは replay で同じ発話を比べてください。replay も同じ判定を適用します。ただし replay の `empty` 列は、破棄された発話と、ASR がもともと空文字を返した発話を区別せずに数えます。破棄された発話の元のテキストを見るときは、`ASR_MIN_PEAK=0` で実行し、`ASR_MIN_AVG_LOG_PROB_BY_ENGINE` を設定しているときは、これも空にして実行してください。

`parakeet-ja` と `sensevoice` の確信度は CTC の各フレームの確率から求めるので、`reazon-ja` と値のスケールが異なります。`reazon-ja` のしきい値を流用せず、エンジンごとに replay の `confidence.tsv` を使って決めてください。`dolphin-small` も同じ CTC のデコーダを通るので確信度が付きますが、値が誤認識の目安になるかは検証していません。`whisper-small`、`whisper-turbo`、`qwen3-asr` は確信度を取得しておらず、しきい値は効きません。

`modified_beam_search` では、`reazon-ja` と `reazon-ja-en` の確信度(認識結果に付く `(nnn%)`)が `greedy_search` と同じ意味にならず、同じ認識結果でも値が大きく変わることを確認しています。ビーム探索で確信度を使うときは、`greedy_search` の値と比べないでください。

## updater の環境変数

`updater` サービスの設定です。通常は変更不要です。`.env` ではなく、`compose.yaml` の `updater` の `environment:` に書きます。

| 変数 | 既定値 | 説明 |
|---|---|---|
| `LOG_LEVEL` | `INFO` | updater のログレベル |
| `UPDATER_RELEASE_URL` | `https://api.github.com/repos/jaoafa/koemoji/releases/latest` | 最新のリリースを確認する URL |
| `UPDATER_IMAGE` | `ghcr.io/jaoafa/koemoji:latest` | 更新の対象にするイメージ。アプリ service のイメージと同じリポジトリでなければなりません |
| `UPDATER_HEALTH_TIMEOUT_SECONDS` | `180` | 更新後、health check が成功するまで待つ秒数。超えると直前のイメージへ戻します |
| `UPDATER_DRAIN_TIMEOUT_SECONDS` | `65` | 更新前に、音声・キュー・Discord 投稿を drain する秒数。超えると更新を中止します |
| `UPDATER_STATE_FILE` | `/var/lib/koemoji-updater/transaction.json` | 更新の途中経過を記録するジャーナル。同梱の `compose.yaml` は `./data/update-state` をこの場所へ mount します |
| `UPDATER_PROJECT_DIR`、`UPDATER_COMPOSE_FILE` | (`compose.yaml` が設定) | updater が操作する Compose のディレクトリとファイル。`compose.yaml` が設定するので、変更しないでください |

自動更新の動作は[運用](operations.md#自動更新)を参照してください。
