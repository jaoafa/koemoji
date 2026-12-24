# 開発

開発者向けの情報です。前提条件、ビルドとテスト、実 Discord の E2E テストを載せます。コントリビューションの流れは [CONTRIBUTING.md](../CONTRIBUTING.md) を参照してください。

## 前提条件

- JDK 25 と Maven(`pom.xml` の `maven.compiler.release`、CI、Dockerfile のビルドがいずれも Java 25 を前提にしています)
- Python 3(updater のテスト)
- `scripts/install-sherpa.sh` が使うツール: `bash`、`curl`、`sha256sum`、`tar`、`git`、`cmake` とビルドツール(`build-essential`)、`mvn`、`jar`(JDK に含まれます)
- Docker(イメージのビルドと E2E)

## ビルドとテスト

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

通常のテストが実モデルで通すエンジンは一部だけです。sherpa-onnx やモデルの版を上げるときは、`ALL_MODEL_TESTS=1 mvn -B verify` で残りのエンジンも確かめます(モデルは合計で数 GB あります)。

## E2E 専用の環境変数

`E2E_MODE`、`E2E_GUILD_ID`、`E2E_VOICE_CHANNEL_ID`、`E2E_ENGINE_CHANNELS` は、E2E テスト専用です。`E2E_MODE=true` のときだけ、起動時に登録と参加をします。通常の運用では設定しません。ID だけを設定しても、`E2E_MODE` が `true` でなければ有効になりません。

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

`ci.yml` の `e2e` ジョブが、ドラフトでない PR(同一リポジトリのもの)、`master` への push、週 1 回の定期実行で動きます。マージキューでは動きません。テスト用ギルドは 1 つなので、同時に 2 つは動かず、`e2e` ジョブの `concurrency` は `cancel-in-progress: false` なので、実行中の E2E が、新しい実行によって取り消されることはありません。待機できるのは 1 件だけで、さらに新しい実行が来ると、古い待機は置き換わって取り消されます(GitHub Actions の仕様)。また、ワークフロー全体は PR(または ref)ごとに `cancel-in-progress: true` なので、同じ PR に新しく push すると、その PR の古い実行は E2E を含めて取り消されます。失敗したときは、koemoji のログ、発話側のログ、取得した投稿(`transcripts.json`)が成果物に保存されます。自動のリトライはしません。モデル(全エンジン分と VAD、合計で約 1.4GB)は、`e2e-models` ジョブが `actions/cache` へ保存し、`e2e` ジョブは読むだけにします。fork のコードをチェックアウトするジョブでキャッシュへ書くと、キャッシュ汚染になるためです。キャッシュは `e2e/koemoji.env`、`models.tsv`、モデルの取得に関わるコードの変更で更新されます。キャッシュがなければ、koemoji が起動時にダウンロードします。

### ローカルでの実行

```sh
ASR_ENGINES=sensevoice,reazon-ja,parakeet-ja MODELS_DIR=data/models VAD_MODEL=data/models/silero_vad.onnx java -jar app/target/koemoji.jar download-models   # data/models へモデルを取得(約 1.4GB。なくても起動時にダウンロードされます)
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
