# koemoji

Discord のボイスチャンネルの会話を文字起こしして、テキストチャンネルへ投稿する bot です。参加者ごとの発話を認識し、話している最中は約 2 秒ごとに更新しながら投稿します。

## 特徴

- 既定ではローカルの CPU だけで音声認識します。GPU は使いません。クラウドの認識(`azure-mai-transcribe-2`)は、`ASR_ENGINES` に挙げたときだけ使い、そのときは Discord の音声が Azure へ送信されます。
- 参加者ごとに発話を分けて、「`ユーザー名`: `発言`」の形で投稿します。
- 複数の認識エンジンを同時に動かして、結果を別のチャンネルへ投稿し、比べられます。
- 登録したサーバーで、人間がボイスチャンネルに入ると自動で参加し、いなくなると退出します。
- Docker Compose で動かします。GitHub のリリースに合わせた自動更新もできます。

## 動作環境

- Docker (Compose)。linux/amd64 のみ対応です。ネイティブライブラリと Docker イメージが amd64 向けのため、ARM では動きません。
- 既定の音声認識は CPU だけで動きます。

## Bot の準備

1. [Discord Developer Portal](https://discord.com/developers/applications) でアプリケーションを作り、Bot のトークンを取得します。
2. Privileged Gateway Intents は、すべてオフのままで動きます。bot が使う Intent は `GUILD_VOICE_STATES` だけです。
3. OAuth2 の URL Generator で、スコープに `bot` と `applications.commands` を選び、サーバーへ招待します。
4. 権限は、文字起こしを投稿するテキストチャンネルで「チャンネルを見る」と「メッセージを送信」、対象のボイスチャンネルで「接続」が必要です。

## クイックスタート

```sh
umask 077
printf 'DISCORD_TOKEN=%s\nUPDATE_CONTROL_SECRET=%s\n' '取得した Bot token' "$(openssl rand -hex 32)" > .env
docker compose up -d --build
```

モデルは初回起動時に `./data/models` へ自動でダウンロードされます。起動時に取得するのは、VAD と、設定したエンジンのモデルだけです。事前に取得したいときは `docker compose run --rm --no-deps koemoji download-models` を使います(詳細は[設定](docs/configuration.md#モデルの取得))。

次に、Discord で、文字起こしを投稿したいテキストチャンネルで `/register` を一度実行します。`channel` で、投稿先のテキストチャンネルまたはニュースチャンネルを指定することもできます。

```text
/register channel:#koemoji-transcripts
```

### 成功の確認

1. `docker compose ps` で `koemoji` が `healthy` になります(起動直後は `starting` が続きます。初回のモデル取得に時間がかかると、`unhealthy` になることがあります)。
2. `docker compose logs koemoji` に `bot ready as <Bot の名前>` が出ます。
3. `/register` を実行したサーバーで、人間がボイスチャンネルに入ると bot が参加します。話しかけると、投稿先のチャンネルに文字起こしが出ます。

うまくいかないときは、`docker compose logs koemoji` のエラーを確認してください。

## 動作の概要

登録したサーバーでは、bot が次のように動きます。詳細は[運用](docs/operations.md#使い方の詳細)にあります。

- **自動参加**: bot がどのボイスチャンネルにもいないとき、人間がボイスチャンネルに入ると参加します(AFK チャンネルを除く)。
- **自動移動**: 人間が、より人間の多いチャンネルへ移ると、bot も追従します。
- **自動退出**: bot のいるチャンネルから人間がいなくなると、退出します。
- **再起動後の復帰**: 起動時(自動更新による再起動を含む)に、人間が最も多いボイスチャンネルへ参加します。
- **投稿**: 同じユーザーの発話が 1.2 秒以内に続いたときは、1 つのメッセージにまとめます。

## コマンド

コマンドはいずれも「サーバーの管理」権限が必要です。未登録のサーバーには、参加も録音もしません。

| コマンド | 説明 |
|---|---|
| `/register [channel] [engine]` | 文字起こしの投稿先を登録し、自動参加を有効にします。`channel` はテキストチャンネルまたはニュースチャンネルで、省略すると実行したチャンネルです。`engine` を選ぶと、その認識エンジンだけ別のチャンネルへ投稿できます |
| `/unregister [engine]` | 登録を解除します。`engine` を指定すると、そのエンジンの個別設定だけを解除します。省略すると全設定を解除して、bot が退出します |
| `/join [channel]` | ボイスチャンネルへ手動で参加します。省略すると、実行した人のいるチャンネルです |
| `/leave` | ボイスチャンネルから退出します |

engine ごとの投稿先、投稿の書式、確信度のスコア `(nnn%)` などの詳細は、[運用](docs/operations.md#使い方の詳細)を参照してください。

## 日常の操作

```sh
docker compose logs -f koemoji   # ログを見る
docker compose up -d             # .env を変えたあとに反映する(restart では反映されません)
docker compose down              # 停止する(./data は残ります)
```

登録の内容と認識待ちの発話は `./data` に保存されるので、停止や再起動で消えません。`./data` の中身は[運用](docs/operations.md#データの置き場)を参照してください。

## 困ったとき

| 症状 | 確認すること |
|---|---|
| 起動しない | `docker compose logs koemoji` のエラー。`DISCORD_TOKEN` が正しいか、設定値の書式が正しいか |
| `/register` が使えない | 招待のスコープに `applications.commands` があるか。実行する人に「サーバーの管理」権限があるか |
| 投稿されない | bot が投稿先のチャンネルを見られ、メッセージを送信できるか。`/register` で登録したか |
| `unhealthy` になる | [運用](docs/operations.md#ヘルスチェックメトリクスログ)の `/health` の条件。初回のモデル取得が長引くと、`unhealthy` と表示されることがあります。取得が終われば `healthy` になります |

## 設定

設定は、リポジトリ直下の `.env` に環境変数で書きます。最小の構成で必要なのは、次の 2 つだけです。

| 変数 | 既定値 | 説明 |
|---|---|---|
| `DISCORD_TOKEN` | (必須) | Bot のトークン |
| `UPDATE_CONTROL_SECRET` | (空) | updater とアプリ間の更新制御に使う共有 secret。空にすると自動更新が無効になります |

認識エンジン、投稿の書式、Azure、発話検出の調整など、ほかの変数は[設定](docs/configuration.md)にまとめています。変数名だけを並べた雛形は [`.env.example`](.env.example) です。

## ドキュメント

| 文書 | 内容 |
|---|---|
| [設定](docs/configuration.md) | 環境変数の全表、Azure、発話検出・認識の調整、updater、モデルの取得 |
| [運用](docs/operations.md) | 使い方の詳細、データの置き場、ヘルスチェックとメトリクス、自動更新、版の固定、replay、旧版からの移行 |
| [開発](docs/development.md) | 前提条件、ビルドとテスト、実 Discord の E2E テスト |
| [CONTRIBUTING.md](CONTRIBUTING.md) | コントリビューションの流れ |
| [SECURITY.md](SECURITY.md) | 脆弱性の報告先 |

## 制限事項

- 1 サーバーで同時に参加できるボイスチャンネルは 1 つです。
- 認識の結果は、参考のスコア `(nnn%)` を付けて投稿することがありますが、正しさを保証するものではありません。本番運用では、認識エンジンを 1 つにしてください。

## ライセンス

[MIT License](LICENSE) です。

## 保守者と問い合わせ

保守は [jaoafa](https://github.com/jaoafa) が行っています。質問、不具合の報告、要望は、[GitHub の Issues](https://github.com/jaoafa/koemoji/issues) へお願いします。脆弱性は、[SECURITY.md](SECURITY.md) の手順で報告してください。
