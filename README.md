# koemoji

Discord のボイスチャンネル文字起こし bot です。参加者ごとの発話をローカルの CPU だけで認識し(クラウドの ASR は使いません)、話している最中は約 2 秒ごとに更新しながらテキストチャンネルへ投稿します。

## 動作環境

- Docker (Compose)。linux/amd64 のみ対応です。ネイティブライブラリと Docker イメージが amd64 向けのため、ARM では動きません。
- 音声認識は CPU だけで動きます。GPU は使いません。

## Bot の準備

1. [Discord Developer Portal](https://discord.com/developers/applications) でアプリケーションを作り、Bot のトークンを取得します。
2. Privileged Gateway Intents は、すべてオフのままで動きます。bot が使う Intent は `GUILD_VOICE_STATES` だけです。
3. OAuth2 の URL Generator で、スコープに `bot` と `applications.commands` を選び、サーバーへ招待します。
4. 権限は、文字起こしを投稿するテキストチャンネルで「チャンネルを見る」と「メッセージを送信」、対象のボイスチャンネルで「接続」が必要です。

## 使い方

```sh
umask 077
printf 'DISCORD_TOKEN=%s\nUPDATE_CONTROL_SECRET=%s\n' '取得した Bot token' "$(openssl rand -hex 32)" > .env
docker compose up -d --build
```

モデルは初回起動時に `./data/models` へ自動ダウンロードされ、キャッシュされます。事前に取得したい場合は `scripts/download-models.sh` を使います。取得するのは Silero VAD と、`sensevoice`、`reazon-ja-en`、`reazon-ja`、`qwen3-asr`、`whisper-small` のモデルだけです。ほかのエンジンのモデルは、そのエンジンを設定して起動したときにダウンロードされます。起動時の取得も `scripts/download-models.sh` も、`app/src/main/resources/models.tsv` に固定した SHA-256 と一致したものだけをキャッシュに置きます。応答が止まったとき(接続は 30 秒、読み取りは 60 秒)や、途中で切れたとき、ハッシュが一致しないときは、エラーで終了します。`models.tsv` はエンジン名、展開先、アーカイブ名、ハッシュの対応表で、`scripts/download-models.sh` はこの表にある全エンジンを取得できます。

Discord 上で、文字起こしを投稿したいテキストチャンネルで `/register` を一度実行します(`channel` で投稿先を指定することもできます)。`engine` を選ぶと、その ASR エンジンだけ別のチャンネルへ投稿できます。engine を省略した `/register` は従来どおり default の投稿先を設定し、個別設定のない engine は default を使います。

```text
/register channel:#koemoji-transcripts
/register engine:sensevoice channel:#koemoji-sensevoice
/register engine:reazon-ja channel:#koemoji-reazon-ja
```

`/unregister engine:<engine>` はその engine の個別設定だけを解除します。default が設定されていれば、その engine は default へ戻ります。engine を省略した `/unregister` は全設定を解除して bot を退出させます。engine 固有設定だけが残っている場合も自動参加します。投稿先がない engine の結果は破棄されます。

選択できる engine は `ASR_ENGINES` に設定したものです。登録時には bot が対象チャンネルを閲覧でき、メッセージを送信できる必要があります。

- **自動参加**: 登録済みサーバーで bot がどの VC にもいないとき、人間が VC に入る(AFK チャンネルを除く)と bot も参加します。
- **再起動後の復帰**: 起動時(自動更新による再起動を含む)に、登録済みサーバーで人間が最も多い VC(AFK チャンネルを除く)へ参加します。人間のいない VC には参加しないので、`/join` で人間のいない VC へ参加させた接続は復元されません。
- **自動移動**: 人間が bot のいるチャンネルから、より人間の多いチャンネルへ移ると bot も追従します。
- **自動退出**: bot のいるチャンネルから人間がいなくなる(最後の 1 人が AFK へ移った場合を含む)と bot も退出します。
- `/join [channel]` と `/leave` で手動操作もできます。`/unregister` でそのサーバーの機能をすべて無効にします。

コマンドはいずれも「サーバーの管理」権限が必要です。未登録のサーバーには参加も録音もしません。

投稿は既定で `` `ユーザー名`: `発言` `` の形式です。Reazon transducer (`reazon-ja`、`reazon-ja-en`) でスコアを取得できる場合は、投稿末尾に `(nnn%)` が付きます。この値は認識 token の平均確率から計算した参考スコアで、発話が正しい確率ではありません。他の engine やスコアを返さない結果には付きません。同じ投稿先 channel を共有する複数の engine は、`MESSAGE_FORMAT` に `{engine}` がなければ、区別できるよう先頭に `[engine 名]` が付きます。engine ごとに別 channel へ投稿する場合は channel で区別できるため、自動の engine 名は付きません。`MESSAGE_FORMAT` に `{engine}` を指定すると、別 channel への投稿でも設定した位置に engine 名を表示できます。本番運用では engine を 1 つにしてください。

同じユーザーの発話が 1.2 秒以内に続いた場合は、同じ engine と投稿先 channel の範囲で 1 つのメッセージにまとめます。話者、engine、投稿先 channel が異なる発話はまとめません。結合後のメッセージが Discord の 2,000 文字上限を超える場合は別メッセージに分けます。

## 設定 (環境変数)

| 変数 | 既定値 | 説明 |
|---|---|---|
| `DISCORD_TOKEN` | (必須) | Bot のトークン |
| `UPDATE_CONTROL_SECRET` | (空) | updater とアプリ間の更新制御 API 認証に使う共有 secret。空の場合は自動更新を無効にします |
| `MODE` | `all` | `all`、`capture`、`worker` のいずれか。分けるとワーカーだけをスケールできます。両者は `QUEUE_DB` と `AUDIO_DIR` を共有します |
| `ASR_ENGINES` | `sensevoice` | すべての発話を送るエンジン(カンマ区切り。同じエンジンを 2 回書くと起動時にエラーになります) |
| `MESSAGE_FORMAT` | `` `{user}`: `{text}` `` | 投稿メッセージの書式。`{user}`、`{text}`、`{engine}` が使えます。既定以外の書式では、`{user}` と `{text}` の Markdown は無効化されて投稿されます(`` `{text}` `` のようにコードスパンで囲むと、エスケープのバックスラッシュが見えます)。同じ投稿先 channel を使う engine が複数あり、書式に `{engine}` が無い場合は先頭に `[engine 名] ` が付きます |
| `WORKER_ENGINES` | `ASR_ENGINES` と同じ | 1 エントリにつきワーカースレッドを 1 つ起動します。`name:N` で N 個 |
| `ASR_THREADS` | `4` | ワーカー 1 つあたりの ONNX スレッド数(1 以上) |
| `ASR_LANGUAGE` | `ja` | SenseVoice / Whisper への言語ヒント(空なら自動判定) |
| `INCLUDE_BOTS` | `true` | 他の bot の音声も文字起こしする(`true` か `false` のみ) |
| `HEALTH_PORT` | `8080` | `/health` と `/metrics` の HTTP ポート(`0` で無効。無効のときは Docker の `HEALTHCHECK` も常に成功します) |
| `HEALTH_MAX_QUEUE_AGE_SEC` | `1800` | worker を持つプロセスで、担当エンジンの queued ジョブが最も古いものでもこの秒数を超えて待っていたら、`/health` が 503 を返します(`0` で無効) |
| `QUEUE_STALL_WARN_SEC` | `300` | queued ジョブがこの秒数を超えて待っているエンジンについて、60 秒ごとに WARN ログを出します(`0` で無効) |
| `JOB_START_WAIT_WARN_SEC` | `5` | ジョブが実行可能になってから、この秒数を超えて待って開始されたとき、worker が WARN ログを出し、`/metrics` の `koemoji_jobs_slow_start_5m` に数えます(`0` で無効。無効のときは系列も出しません) |
| `AGREEMENT_LOW_THRESHOLD` | `0.5` | 発話のエンジン間の平均一致度 (0〜1) がこの値未満なら、`utterance_quality.low_agreement` に印を付けます。較正していない仮の値です |
| `MODELS_DIR`、`VAD_MODEL`、`AUDIO_DIR`、`QUEUE_DB` | `Config.java` 参照 | 各種パス。Docker イメージでは `/data` 以下に設定済みです |

同梱の `compose.yaml` は、`ASR_THREADS` を `2`、`ASR_LANGUAGE` を `ja`、`ASR_PAD_MS` を `300` に設定しています。この表の既定値は、環境変数を指定しなかったときのアプリの値です。

エンジン: `sensevoice`、`reazon-ja`、`reazon-ja-en`、`qwen3-asr`、`whisper-small`、`whisper-turbo`、`parakeet-ja`、`dolphin-small`(`app/src/main/resources/models.tsv` 参照)、`azure-mai-transcribe-2`(次節)。

### Azure MAI-Transcribe-2-Streaming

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

### 発話検出・認識の調整

通常は変更不要です。

| 変数 | 既定値 | 説明 |
|---|---|---|
| `ASR_PAD_MS` | `0` | ASR に渡す音声の前後に足す無音の長さ。全エンジンの既定で、エンジン別に変えるには `ASR_PAD_MS_BY_ENGINE` を使います |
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
| `ASR_PARTIAL_MS_BY_ENGINE` | `azure-mai-transcribe-2:500` | エンジンごとの partial 認識の間隔(`name:ms`、カンマ区切り)。書いていないエンジンは `PARTIAL_INTERVAL_MS` を使います |
| `MAX_UTTERANCE_MS` | `30000` | この長さで発話を確定し、続きを新しい発話として扱います(1 以上 30000 以下。エンジンが受け付ける入力は 30 秒までなので、それを超える値は起動時にエラーになります) |
| `VAD_THRESHOLD` | `0.5` | Silero の発話確率のしきい値(0 以上 1 以下) |
| `VAD_START_MS` / `VAD_END_SILENCE_MS` / `VAD_PREROLL_MS` | `96` / `1000` / `320` | 発話開始とみなす連続長、発話終了とみなす無音長、開始検出より前に残しておく音声の長さ(`VAD_END_SILENCE_MS` は 1 以上、`VAD_START_MS` と `VAD_PREROLL_MS` は 0 以上) |
| `MIN_UTTERANCE_MS` | `300` | これより短い発話は捨てます(0 以上。`0` で捨てません)。ただし partial をすでに登録した発話は、短くても final で閉じます |
| `AUDIO_TTL_MIN` / `FAILED_AUDIO_TTL_MIN` | `30` / `1440` | すべての final が確定してから、音声を削除するまでの時間 |
| `RETRY_MAX` / `RETRY_BACKOFF_MS` | `5` / `2000` | final ジョブの再試行回数(0 以上。`0` で再試行しません)と、指数バックオフの基準時間 |

ASR に渡す前の音声には、正規化、パディングの順に処理を適用します。partial と final のどちらにも同じ処理がかかります。RMS が `ASR_NORMALIZE_SILENCE_DBFS`(既定 -60 dBFS)未満の音声は、ノイズから誤った文字が出るのを避けるため、正規化しても増幅しません。

`modified_beam_search` が使えるのは transducer 系の `reazon-ja` と `reazon-ja-en` だけです。それ以外のエンジンに指定すると、起動時に拒否されます(sherpa-onnx は未対応の値でプロセスごと終了するため)。複数のエンジンを同時に動かすときは、`ASR_DECODING_METHOD_BY_ENGINE` でエンジンを指定してください。精度と CPU 負荷への効果は検証していないので、既定のまま使い、変えるときは replay で同じ発話を比べてから決めてください。replay はデコード方式を条件として振れないので、環境変数を変えて `--out` を分けて 2 回実行し、結果を比べます。出力にはデコード方式が記録されません。

blank penalty は、transducer 系の `reazon-ja` と `reazon-ja-en` だけで使えます。それ以外のエンジンに 0 より大きい値を指定すると、黙って無視されるのを避けるため、起動時に拒否されます。発話の先頭や末尾の語が落ちるときに、`ASR_PAD_MS_BY_ENGINE` を増やす方法と併用すると改善する場合があります。効果は音声や sherpa-onnx のバージョンで変わるので、変えるときは replay で、環境変数を変えて `--out` を分けて 2 回実行し、同じ発話を比べてから決めてください。blank penalty を変えると、確信度(認識結果に付く `(nnn%)`)も変わります(試した例では少し下がりました)。設定の異なる確信度の値を、単純に比べないでください。

ほぼ無音の発話は、ASR が幻覚の文字列を出すので、投稿する前に破棄します。最大振幅は、正規化の前の音声で測ります。確信度の判定は、`ASR_MIN_AVG_LOG_PROB_BY_ENGINE` に挙げたエンジンの出力だけに働き、発話全体は破棄しません。確信度が得られないエンジンには効きません。確信度の値は blank penalty や `modified_beam_search` で変わるので、しきい値を決めるときは replay で同じ発話を比べてください。replay も同じ判定を適用します。ただし replay の `empty` 列は、破棄された発話と、ASR がもともと空文字を返した発話を区別せずに数えます。破棄された発話の元のテキストを見るときは、`ASR_MIN_PEAK=0` で実行し、`ASR_MIN_AVG_LOG_PROB_BY_ENGINE` を設定しているときは、これも空にして実行してください。

`parakeet-ja` と `sensevoice` の確信度は CTC の各フレームの確率から求めるので、`reazon-ja` と値のスケールが異なります。`reazon-ja` のしきい値を流用せず、エンジンごとに replay の `confidence.tsv` を使って決めてください。`dolphin-small` も同じ CTC のデコーダを通るので確信度が付きますが、値が誤認識の目安になるかは検証していません。`whisper-small`、`whisper-turbo`、`qwen3-asr` は確信度を取得しておらず、しきい値は効きません。

`modified_beam_search` では、`reazon-ja` と `reazon-ja-en` の確信度(認識結果に付く `(nnn%)`)が `greedy_search` と同じ意味にならず、同じ認識結果でも値が大きく変わることを確認しています。ビーム探索で確信度を使うときは、`greedy_search` の値と比べないでください。

### 保存済みの発話を再認識して比較する(replay)

パディングや音量正規化の設定を変えたとき、同じ発話を条件違いで認識し直して、結果の差を見るためのツールです。アプリの JAR に `replay` サブコマンドとして入っています。音声を新しく保存する仕組みはありません。`audio/` に残っている発話を使います。

準備:

- `AUDIO_TTL_MIN` を延ばして、比較したい期間の音声を `audio/` に残します。延ばしても、音声が増える分だけディスクを使います
- 本番に影響しないよう、`audio/` と、`queue.db`・`queue.db-wal`・`queue.db-shm` をまとめて別の場所にコピーします。アプリを止めてから `queue.db` だけをコピーしてもかまいません。`queue.db` を渡すと、保存時の認識結果(`saved/<engine>`)も比較に入ります

実行例(コンテナの `/data` 以下を指します。`--out` を `/data` の外にすると、実行後に結果が消えます):

```sh
docker compose run --rm koemoji replay \
  --audio-dir /data/audio --queue-db /data/queue.db \
  --engines sensevoice,reazon-ja --pad-ms 0,300,600 --normalize off,on \
  --out /data/replay-out
```

| 引数 | 必須 | 説明 |
|---|---|---|
| `--audio-dir` | ○ | 発話ファイル(`<utterance_id>.pcm`)のあるディレクトリ |
| `--engines` | ○ | 再認識するエンジン(カンマ区切り) |
| `--queue-db` | | `queue.db`。指定すると、対象の発話と読み込むバイト数を `queue.db` から決め、保存時の認識結果も比較します。省略すると、`--audio-dir` の `*.pcm` 全体を対象にします |
| `--reference` | | 正解の文字起こし。UTF-8 で、1 行に `utterance_id`、TAB、本文の順に書きます。指定すると CER を出します |
| `--pad-ms` | | 前後に足す無音の長さ(ミリ秒)の候補。カンマ区切り。省略すると、エンジンごとの環境設定(`ASR_PAD_MS`、`ASR_PAD_MS_BY_ENGINE`)を使います |
| `--normalize` | | 音量正規化の候補(`off`、`on`)。カンマ区切り。省略すると、エンジンごとの環境設定(`ASR_NORMALIZE_ENGINES`)を使います |
| `--limit` | | 先頭から数えて、この件数の発話だけを対象にします |
| `--top` | | 不一致の大きい発話を何件載せるか(既定 `20`) |
| `--out` | | 結果の出力先(既定 `replay-out`)。存在しないか、空のディレクトリだけ指定できます |

条件は、エンジン、`--pad-ms`、`--normalize` のすべての組み合わせです(`<engine>/pad<ms>/norm<on|off>`)。`--queue-db` を指定したときは、保存時の認識結果(`saved/<engine>`)も条件に加わります。

出力:

| ファイル | 内容 |
|---|---|
| `summary.md` | 条件ごとの件数、空の結果の件数、文字数、CER、条件の対ごとの平均不一致率、不一致の大きい発話の一覧。文字起こしの本文は含みません |
| `utterances.tsv` | 発話ごと・条件ごとの認識結果 |
| `disagreements.tsv` | 不一致の大きい発話の、全条件の認識結果 |
| `confidence.tsv` | 発話ごと・条件ごとの、確信度の合計(`log_prob_sum`)と対象のトークン数(`scored_tokens`)。平均対数確率は、合計をトークン数で割った値です。確信度が得られない結果と、`saved/` の条件は、行を出しません。本文は含みません |

不一致率は、2 つの結果を NFKC で正規化し、句読点・記号・空白を除いたうえで、コードポイント単位のレーベンシュタイン距離を長い方の長さで割った値です。条件の対の平均は、両方の結果がある発話について取ります。

`utterances.tsv` と `disagreements.tsv` には会話の本文が入ります。リポジトリ、Issue、PR には載せず、集計の `summary.md` だけを共有してください。

稼働中の本番と同じマシンで実行すると、エンジンのモデルをもう 1 つ読み込むぶんのメモリが必要です。

## データの置き場

永続化するものはすべて `./data`(コンテナ内の `/data`)に置きます。

| パス | 内容 | 消したとき |
|---|---|---|
| `models/` | 音声認識と VAD のモデル | 次回起動時に再ダウンロードされます |
| `audio/` | 認識待ちの発話ファイル | `AUDIO_TTL_MIN` 経過後に自動で削除されます。手動で消すと、処理中の発話は失われます |
| `queue.db` | ジョブキューと、`/register` の登録内容 | 登録が消えるので、各サーバーで `/register` のやり直しが必要です |

## 旧版からの移行

旧版の `config.json` と `servers.json` は読み込みません。`DISCORD_TOKEN` を環境変数に設定し、各サーバーで `/register` をやり直してください。

## 制限事項

- 1 サーバーで同時に参加できるボイスチャンネルは 1 つです。

## 運用

- `/health` は、Discord に接続済み(capture)かつ、設定した全ワーカースレッドが生存(worker)のときだけ 200 を返します。Docker の `HEALTHCHECK` がこれを呼びます。worker を持つプロセスでは、担当エンジンの queued ジョブの最大年齢が `HEALTH_MAX_QUEUE_AGE_SEC` を超えたときも 503 を返します。capture のみのプロセスはキューの滞留を見ません。キューの読み取りに失敗したときは、一時的な `SQLITE_BUSY` で unhealthy にしないよう、この判定を飛ばします。
- `/metrics` は Prometheus 形式で、`koemoji_jobs{engine,status}`(キューの深さと結果)、`koemoji_workers_alive`、エンジンごとの認識回数と所要時間を返します。加えて、エンジンごとに `koemoji_oldest_queued_age_seconds`(最も古い queued ジョブの年齢。無ければ `0`)と、`koemoji_jobs_failed_5m`(直近 5 分に失敗したジョブ数)を返します。失敗ジョブの行は `FAILED_AUDIO_TTL_MIN` が過ぎると消えるため、`koemoji_jobs_failed_5m` は `FAILED_AUDIO_TTL_MIN` が 5 分以上であることを前提にしています。`JOB_START_WAIT_WARN_SEC` が 1 以上のときは、エンジンごとに `koemoji_jobs_slow_start_5m`(直近 5 分に開始したジョブのうち、実行可能になってから `JOB_START_WAIT_WARN_SEC` を超えて待ったものの数)も返します。再試行のバックオフは待ちに数えません。worker の停止で `processing` から戻されたジョブは、最初の受付からの待ちとして数えます。開始された時点で、`job <ジョブ ID> engine <engine> utterance <発話 ID> waited <N> ms before start (> <M> s)` という WARN も worker のログに出ます。DAVE の復号失敗は、`koemoji_dave_decrypt_failures_total{source}`(counter。`source` は `dave_decryptor` と `audio_packet`)に数えます。復号失敗の WARN は他の WARN を埋めるほど多いため、ログには出さず(ERROR 未満は抑止)、この系列だけで観測します。値はプロセスの再起動で `0` に戻り、capture を持たないプロセスでは常に `0` です。
- `HEALTH_PORT` は compose では `expose` のみで、ホストには公開されません。Prometheus などで外部から取得するときは、同じネットワークに参加させるか、公開する範囲を管理者が決めてください。
- キューの滞留は、Prometheus と Alertmanager では次のようなルールで検知できます。ログ監視なら、`queue stalled: engine=<engine> oldest queued <N>s > <M>s` という WARN を対象にします。

  ```yaml
  groups:
    - name: koemoji
      rules:
        - alert: KoemojiQueueStalled
          expr: koemoji_oldest_queued_age_seconds > 300
          for: 5m
        - alert: KoemojiJobsFailing
          expr: koemoji_jobs_failed_5m > 0
          for: 10m
        - alert: KoemojiJobStartSlow
          expr: koemoji_jobs_slow_start_5m > 0
          for: 10m
  ```
- 起動時に、未知のエンジン名は即エラーになります。`MODE=all` では、ワーカーのないエンジンもエラーです。`MODE=capture` ではワーカー側が分からないため、ワーカーコンテナの `WORKER_ENGINES` が `ASR_ENGINES` を網羅するようにしてください。
- ユーザー別の音声パイプライン(VAD)は、音声が 5 分途切れると解放されます。
- DAVE の復号に失敗したパケットは、koemoji に届く前に捨てられます。発話の final を登録するたびに、受信間隔から推定した音声の欠落量を `utterance <発話 ID> user <ユーザー名> audio_ms=<発話の長さ> est_lost_ms=<推定した欠落量>` の形式でログに出します。欠落量の大きい発話は `docker compose logs --no-log-prefix koemoji | grep est_lost_ms | sed -E 's/.*utterance ([^ ]+) user .* est_lost_ms=([0-9]+)$/\2 \1/' | sort -rn | head` で、欠落量と発話 ID の組を大きい順に並べて探せます。推定は粗く、ネットワークの揺れと、200 ms 以内の話者の間も欠落に数えます。間隔が 200 ms を超えると無音とみなすので、10 パケット (200 ms) 以上の連続した欠落は数えません。
- 発話 ID から認識結果を見るには、`SELECT engine, revision, text FROM jobs WHERE utterance_id = '<発話 ID>' AND is_final = 1 AND status = 'completed'` を `queue.db` に実行します。`jobs` の行と `audio/<発話 ID>.pcm` は、すべての final が確定してから `AUDIO_TTL_MIN` (失敗があれば `FAILED_AUDIO_TTL_MIN`) が経つと、一緒に消えます。欠落の大きい発話を比べるときは、この間に実行してください。`jobs.user_id` には、発話した Discord ユーザーの ID が入ります(この列を足す前の行と、replay が登録した行は空です)。

  発話のすべての final が確定し、完了したエンジンが 2 つ以上あると、capture が出力の平均一致度(正規化したテキストの全ペアの `1 - 編集距離 / 長い方の長さ` の平均。空と空は 1、空と非空は 0)を `utterance_quality` に保存します。`SELECT utterance_id, agreement, engines FROM utterance_quality WHERE low_agreement = 1` で、`AGREEMENT_LOW_THRESHOLD` 未満の発話を探せます。行は `jobs` と一緒に消えるので、後から使うときは、発話ごとに INFO ログへ出る `utterance <発話 ID> agreement=<一致度> low=<true|false>` を使ってください。capture を再起動する前に登録された発話には保存されません。一致度と認識の誤りの相関は、このリポジトリでは検証していません。replay で認識し直すにも、同じ期間内に音声と `queue.db` をコピーします。
- `updater` は GitHub Releases の stable version を 10 分ごとに確認し、latest tag を使うアプリ service だけを更新します。version 固定や digest 固定の service は対象外です。更新前に音声・キュー・Discord 投稿を drain し、更新後の health check に失敗した場合は直前の image に戻し、そのリリースを `data/update-state/failed-release.json` に記録して、より新しいリリースが出るまで再試行しません。同じリリースをもう一度試したいときは、このファイルを削除してください。drain が 60 秒以内に完了しない場合や、アプリが drain を拒否した場合(`/update/drain` が 409 を返したとき)は更新を中止します。capture が READY になった後に録音が再開するまでのリースは 120 秒で、worker の drain を待つ間に切れないようにしています。`docker stop` の SIGTERM では、録音中の発話を閉じて final をキューへ登録してから、Discord の接続を閉じます。
- drain の途中で、開いている発話の final をキューへ登録できなかった場合は、その更新を中止して録音を再開します(`/update/drain` は 409 を返します)。失敗は drain ごとに判定するので、次の更新確認で drain をやり直し、登録できれば更新を続けます。drain の外で final の登録に失敗した場合は、ログ(`enqueue failed; dropping utterance`)に残るだけで、更新は止まりません。DB の状態とログは、必要に応じて確認してください。
- updater は Docker socket と Compose 設定を読み取り専用で mount します。Docker socket はホスト上の root 相当の操作権限を与え、Compose 設定には `.env` の Discord token が含まれます。信頼できる管理者だけがホストと Compose 設定を変更できる環境で実行してください。`UPDATE_CONTROL_SECRET` は推測困難な値を `.env` に保存し、ファイル権限を制限してください。

## 実 Discord の E2E テスト

利用者が実際に使う経路(登録、Discord への接続、DAVE の鍵交換、音声の受信と復号、音声認識、文字起こしの投稿、参加者の出入りに伴う鍵更新、登録解除)を、実 Discord のテスト用ギルドで確認します。対象のエンジンは、Azure 以外のローカルエンジンのうち、テストギルドに投稿先のチャンネルがある `sensevoice`、`reazon-ja`、`parakeet-ja` です。全エンジンを 1 つの koemoji で同時に動かし、1 回の発話について、それぞれの文字起こしが各エンジンの投稿先チャンネルへ届くことを確認します。エンジンを足すときは、投稿先のチャンネルを用意して `e2e/koemoji.env` の `ASR_ENGINES` と `E2E_ENGINE_CHANNELS` に加えてください。jdave や JDA の音声まわりのデグレを、本番より先に検出するためのものです。

### 構成

- `app`: koemoji 本体。`E2E_MODE=true` のときだけ、起動時に `/register` と同じ登録をして、指定のボイスチャンネルへ参加します。終了時には `/unregister` と同じ登録解除をします。本番の設定では有効になりません。
- `e2e`: 発話側の Bot と、シナリオの実行です。固定音声を再生し、文字起こしの投稿を確認します。通常のビルドには含まれず、`-Pe2e` を指定したときだけビルドされます。
- `e2e/fixtures`: 固定音声(`speech-ja.wav`)と、その生成手順です。
- `e2e/compose.yaml`、`e2e/run.sh`: koemoji のコンテナの起動と停止、停止後の確認(ヘルスチェック、終了コード、`RestartCount`、hs_err ファイル、登録解除のログ)です。

シナリオは、koemoji の起動と登録、発話側の入室、固定音声の再生と文字起こしの確認、退出と再入室の繰り返し(鍵更新)、再発話の確認、退出、停止後の確認の順に進みます。

### 準備(テスト用ギルドと Bot)

- 本番とは別に、テスト用のギルドを 1 つ用意します。ボイスチャンネルを 2 つと、文字起こし先のテキストチャンネルを 1 つ置き、他の Bot や利用者は入れません。
- Bot アプリは 2 つ使います。koemoji 用はチャンネルの閲覧、メッセージの送信、接続の権限が必要です。発話側は接続、発言、文字起こし先チャンネルのメッセージの閲覧の権限が必要で、`MESSAGE_CONTENT` の特権インテントを有効にします。投稿の掃除をするには、発話側に「メッセージの管理」も付けます(なくても動き、投稿が残るだけです)。
- GitHub の Environment `e2e` に、次のシークレットと変数を置きます。必須レビュアーは付けません。

| 種類 | 名前 | 内容 |
|---|---|---|
| シークレット | `E2E_KOEMOJI_TOKEN` | koemoji 用 Bot のトークン |
| シークレット | `E2E_SPEAKER_TOKEN` | 発話側 Bot のトークン |
| 変数 | `E2E_GUILD_ID` | テスト用ギルドの ID |
| 変数 | `E2E_VOICE_CHANNEL_ID` | ボイスチャンネルの ID |
| 変数(任意) | `E2E_VOICE_CHANNEL_2_ID` | 2 つ目のボイスチャンネルの ID。未設定なら、チャンネル移動の手順を飛ばします |
| 変数 | `E2E_ENGINE_CHANNELS` | エンジンごとの文字起こし先のテキストチャンネル。`sensevoice:123,reazon-ja:456,parakeet-ja:789` のように、`エンジン名:チャンネル ID` をカンマで区切ります。`e2e/koemoji.env` の `ASR_ENGINES` と同じエンジンの集合にします |
| 変数 | `E2E_KOEMOJI_USER_ID` | koemoji 用 Bot のユーザー ID |

fork の PR で実行するときは、必須レビュアーつきの Environment `fork-pr-e2e` も作ります。承認者は、E2E のコードを含む PR の差分を読んでから承認してください。承認後の fork のコードは、トークンを読める状態で動きます。Environment `fork-pr-e2e` が未作成または必須レビュアーなしのままだと、承認なしで fork のコードがトークンを読めてしまうので、必ず設定してください。

Environment `e2e` のシークレットと変数が揃っていないと、`e2e-config` ジョブが警告を出し、E2E のジョブは成功ではなくジョブごと skipped になります。ローカルで `e2e/run.sh` を実行して設定が欠けているときは、飛ばさずに失敗します。ローカルでは、リポジトリ直下(worktree では本体の clone 直下)の `.env` の `DISCORD_E2E_*` を読みます(`APP_TOKEN`、`SPEAKER_TOKEN`、`GUILD_ID`、`VOICE_CHANNEL_ID`、`VOICE_CHANNEL_2_ID`、`ENGINE_CHANNELS`、`KOEMOJI_USER_ID`)。`.env` はコミットしません。

### 実行するタイミング

`ci.yml` の `e2e` ジョブが、ドラフトでない PR(同一リポジトリのもの)、`master` への push、週 1 回の定期実行で動きます。マージキューでは動きません。テスト用ギルドは 1 つなので、同時に 2 つは動かず、待機中の実行は新しい実行に置き換わって取り消されることがあります。失敗したときは、koemoji のログ、発話側のログ、取得した投稿(`transcripts.json`)が成果物に保存されます。自動のリトライはしません。モデル(全エンジン分と VAD、合計で約 1.4GB)は、`e2e-models` ジョブが `actions/cache` へ保存し、`e2e` ジョブは読むだけにします。fork のコードをチェックアウトするジョブでキャッシュへ書くと、キャッシュ汚染になるためです。キャッシュは `e2e/koemoji.env`、`scripts/download-models.sh`、`models.tsv`、モデルの取得に関わるコードの変更で更新されます。キャッシュがなければ、koemoji が起動時にダウンロードします。

### ローカルでの実行

```sh
scripts/download-models.sh sensevoice reazon-ja parakeet-ja   # data/models へモデルを取得(約 1.4GB。なくても起動時にダウンロードされます)
mvn -Pe2e -pl e2e -am package   # e2e/target/koemoji-e2e.jar
docker build -t koemoji:e2e .
# 上の表の環境変数を設定してから
e2e/run.sh
```

### 保守

- 固定音声の判定語と閾値、再入室の回数と待ち時間は、コード(`Judge`、`Scenario`)の定数です。モデルや sherpa の版が変わるたびに、判定語が通るかを確認してください。
- 固定音声の作り直しは人の作業です。依存更新の PR の中では行いません。手順は `e2e/fixtures/README.md` にあります。
- 登録処理が内部の DB スキーマに依存するため、スキーマを変えたときは E2E の準備手順も直してください。
- トークンのローテーションは、漏洩したときと担当が変わったときに行います。
- Discord のボイスの仕様が変わったら、発話側 Bot も追従が要ります。
- モデルを足す、またはアーカイブが差し替わったときは、アーカイブをダウンロードして `sha256sum` で計測し、`models.tsv` を更新します。sherpa-onnx の版(`pom.xml` の `sherpa.version`)を上げるときは、その版のソース tarball とネイティブ jar を同じ方法で計測し、`scripts/install-sherpa.sh` のハッシュを更新します。

## 開発

```sh
sudo apt-get install build-essential cmake git
scripts/install-sherpa.sh   # 初回と、既存環境をこの変更へ更新した後に実行: token score 対応の Java/JNI binding を ~/.m2 に入れます
mvn test      # モデルを要するテストは、モデルが無いとスキップされます。REQUIRE_MODEL_TESTS=1 を付けると、モデルを取得して必ず実行します(CI と同じ。取得できなければ失敗します)
mvn package   # app/target/koemoji.jar
python3 -m unittest discover -s updater/tests   # updater のテスト
```

設計上の要点:

- partial はスナップショットです。ジョブは、伸び続ける音声ファイルの先頭 `snapshot_bytes` だけを読むので、追記が並行しても、各リビジョンの見る内容は変わりません。
- 発話のキュー済み partial は、より新しいジョブに置き換えられます。final は捨てません。表示するのは最新のリビジョンだけで、遅れて届いた古い結果は無視します。
- オフラインモデルは partial のたびに発話全体を再認識するため、30 秒の発話では、ASR の所要時間が発話の長さの約 8 倍になります。

コンテナは意図的に root で動かしています。rootless Docker では、非 root ユーザーがバインドマウントした `./data` に書き込めないためです。
