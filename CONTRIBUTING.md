# コントリビューション

Issue と Pull Request を歓迎します。開発環境の用意、ビルド、テストの手順は [docs/development.md](docs/development.md) にあります。

- Issue、PR、コミットメッセージ、コードコメント、ドキュメントは日本語で書きます(詳細は [AGENTS.md](AGENTS.md))。
- コミットメッセージは [Conventional Commits](https://www.conventionalcommits.org/) に従います。
- PR を出す前に、`mvn -B verify` と `python3 -m unittest discover -s updater/tests` を通してください。
- 脆弱性は公開の Issue に書かず、[SECURITY.md](SECURITY.md) の手順で報告してください。
