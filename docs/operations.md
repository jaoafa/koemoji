# 運用

運用者向けの情報です。使い方の詳細、データの置き場、運用(ヘルスチェック、メトリクス、ログ)、自動更新、イメージの版の固定、保存済みの発話の再認識(replay)、旧版からの移行を載せます。環境変数は[設定](configuration.md)を参照してください。

## 使い方の詳細

Discord 上で、文字起こしを投稿したいテキストチャンネルで `/register` を一度実行します(`channel` でテキストチャンネルまたはニュースチャンネルを指定することもできます)。`engine` を選ぶと、その ASR エンジンだけ別のチャンネルへ投稿できます。engine を省略した `/register` は従来どおり default の投稿先を設定し、個別設定のない engine は default を使います。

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

投稿は既定で `` `ユーザー名`: `発言` `` の形式です。確信度を取得できるエンジン(`reazon-ja`、`reazon-ja-en`、`parakeet-ja`、`sensevoice`、`dolphin-small`)では、結果にスコアが付いていれば、投稿末尾に `(nnn%)` が付きます。この値は認識 token の平均確率から計算した参考スコアで、発話が正しい確率ではありません。確信度を取得しない engine(`whisper-small`、`whisper-turbo`、`qwen3-asr`、`azure-mai-transcribe-2`)や、スコアを返さない結果には付きません。同じ投稿先 channel を共有する複数の engine は、`MESSAGE_FORMAT` に `{engine}` がなければ、区別できるよう先頭に `[engine 名]` が付きます。engine ごとに別 channel へ投稿する場合は channel で区別できるため、自動の engine 名は付きません。`MESSAGE_FORMAT` に `{engine}` を指定すると、別 channel への投稿でも設定した位置に engine 名を表示できます。本番運用では engine を 1 つにしてください。

同じユーザーの発話が 1.2 秒以内に続いた場合は、同じ engine と投稿先 channel の範囲で 1 つのメッセージにまとめます。話者、engine、投稿先 channel が異なる発話はまとめません。結合後のメッセージが Discord の 2,000 文字上限を超える場合は別メッセージに分けます。

## データの置き場

永続化するものはすべて `./data`(コンテナ内の `/data`)に置きます。

| パス | 内容 | 消したとき |
|---|---|---|
| `models/` | 音声認識と VAD のモデル | 次回起動時に再ダウンロードされます |
| `audio/` | 認識待ちの発話ファイル | `AUDIO_TTL_MIN` 経過後に自動で削除されます。手動で消すと、処理中の発話は失われます |
| `queue.db` | ジョブキューと、`/register` の登録内容 | 登録が消えるので、各サーバーで `/register` のやり直しが必要です |
| `update-state/` | updater のジャーナル(`transaction.json`)と、失敗したリリースの記録(`failed-release.json`) | `failed-release.json` を消すと、そのリリースをもう一度試します。更新の途中で消すと、中断した更新を引き継げません |

## ヘルスチェック、メトリクス、ログ


- `/health` は、Discord に接続済み(capture)かつ、設定した全ワーカースレッドが生存(worker)のときだけ 200 を返します。Docker の `HEALTHCHECK` がこれを呼びます。worker を持つプロセスでは、担当エンジンの queued ジョブの最大年齢が `HEALTH_MAX_QUEUE_AGE_SEC` を超えたときも 503 を返します。capture のみのプロセスはキューの滞留を見ません。キューの読み取りに失敗したときは、一時的な `SQLITE_BUSY` で unhealthy にしないよう、この判定を飛ばします。
- `/metrics` は Prometheus 形式で、`koemoji_jobs{engine,status}`(キューの深さと結果)、`koemoji_workers_alive`、エンジンごとの認識回数と所要時間を返します。加えて、エンジンごとに `koemoji_oldest_queued_age_seconds`(最も古い queued ジョブの年齢。無ければ `0`)と、`koemoji_jobs_failed_5m`(直近 5 分に失敗したジョブ数)を返します。失敗ジョブの行は `FAILED_AUDIO_TTL_MIN` が過ぎると消えるため、`koemoji_jobs_failed_5m` は `FAILED_AUDIO_TTL_MIN` が 5 分以上であることを前提にしています。`JOB_START_WAIT_WARN_SEC` が 1 以上のときは、エンジンごとに `koemoji_jobs_slow_start_5m`(直近 5 分に開始したジョブのうち、実行可能になってから `JOB_START_WAIT_WARN_SEC` を超えて待ったものの数)も返します。再試行のバックオフは待ちに数えません。worker の停止で `processing` から戻されたジョブは、最初の受付からの待ちとして数えます。開始された時点で、`job <ジョブ ID> engine <engine> utterance <発話 ID> waited <N> ms before start (> <M> s)` という WARN も worker のログに出ます。DAVE の復号失敗は、`koemoji_dave_decrypt_failures_total{source}`(counter。`source` は `dave_decryptor` と `audio_packet`)に数えます。復号失敗の WARN は他の WARN を埋めるほど多いため、ログには出さず(ERROR 未満は抑止)、この系列だけで観測します。値はプロセスの再起動で `0` に戻り、capture を持たないプロセスでは常に `0` です。
- `HEALTH_PORT` は `.env` で変えられます(既定 `8080`。自動更新を使うときは `0` にできません)。compose では `expose` のみで、ホストには公開されません。Prometheus などで外部から取得するときは、同じネットワークに参加させるか、公開する範囲を管理者が決めてください。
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

## 自動更新

- `updater` は GitHub Releases の stable version を 10 分ごとに確認し、latest tag を使うアプリ service だけを更新します。version 固定や digest 固定の service は対象外です。新しい image を取得したら、サービスを止める前に `docker compose run` で `download-models` を実行し、モデルを揃えます。取得に失敗した場合は更新を中止し、次の確認でやり直します。更新前に音声・キュー・Discord 投稿を drain し、更新後の health check に失敗した場合は直前の image に戻し、そのリリースを `data/update-state/failed-release.json` に記録して、より新しいリリースが出るまで再試行しません。同じリリースをもう一度試したいときは、このファイルを削除してください。新しいコンテナを起動できない場合も同じ扱いです。直前の image へ戻せない場合は 60 秒ごとに再試行し、その間により新しいリリースが出たら、そちらを適用します。drain が 60 秒以内に完了しない場合や、アプリが drain を拒否した場合(`/update/drain` が 409 を返したとき)は更新を中止します。capture が READY になった後に録音が再開するまでのリースは 120 秒で、worker の drain を待つ間に切れないようにしています。`docker stop` の SIGTERM では、録音中の発話を閉じて final をキューへ登録してから、Discord の接続を閉じます。
- drain の途中で、開いている発話の final をキューへ登録できなかった場合は、その更新を中止して録音を再開します(`/update/drain` は 409 を返します)。失敗は drain ごとに判定するので、次の更新確認で drain をやり直し、登録できれば更新を続けます。drain の外で final の登録に失敗した場合は、ログ(`enqueue failed; dropping utterance`)に残るだけで、更新は止まりません。DB の状態とログは、必要に応じて確認してください。
- updater は Docker socket と Compose 設定を読み取り専用で mount します。Docker socket はホスト上の root 相当の操作権限を与え、Compose 設定には `.env` の Discord token が含まれます。信頼できる管理者だけがホストと Compose 設定を変更できる環境で実行してください。`UPDATE_CONTROL_SECRET` は推測困難な値を `.env` に保存し、ファイル権限を制限してください。

## イメージの版を固定する

同梱の `compose.yaml` は、`koemoji` のイメージを `${KOEMOJI_IMAGE:-ghcr.io/jaoafa/koemoji:latest}` で指定しています。版を固定するときは、`.env` に `KOEMOJI_IMAGE=ghcr.io/jaoafa/koemoji:v<メジャー>.<マイナー>.<パッチ>` と書き(タグは GitHub のリリースの tag と同じで、先頭に `v` が付きます。例: `v2.18.8`)、`docker compose pull koemoji` でそのイメージを取得してから、`docker compose up -d` で作り直します(`compose.yaml` には `build:` もあるため、取得を省くと手元のビルドが使われることがあります)。版を固定した service は、自動更新の対象外になります(自動更新の対象は latest tag を使う service だけです)。

## 保存済みの発話を再認識して比較する(replay)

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
| `--pad-ms` | | 前後に足す無音の長さ(ミリ秒)の候補。カンマ区切り。省略すると、エンジンごとの環境設定(`ASR_PAD_MS`、`ASR_PAD_MS_BY_ENGINE`)を使います。前処理を掛けない `azure-mai-transcribe-2` は、`--pad-ms` と `--normalize` に関係なく 1 条件です |
| `--normalize` | | 音量正規化の候補(`off`、`on`)。カンマ区切り。省略すると、エンジンごとの環境設定(`ASR_NORMALIZE_ENGINES`)を使います |
| `--limit` | | 先頭から数えて、この件数の発話だけを対象にします |
| `--top` | | 不一致の大きい発話を何件載せるか(既定 `20`) |
| `--out` | | 結果の出力先(既定 `replay-out`)。存在しないか、空のディレクトリだけ指定できます |

一部の発話の読み込みや認識に失敗しても、残りを処理して結果を書き出し、終了コード `1` で終了します。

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

## 付録: 旧版からの移行

旧版の `config.json` と `servers.json` は読み込みません。`DISCORD_TOKEN` を環境変数に設定し、各サーバーで `/register` をやり直してください。
