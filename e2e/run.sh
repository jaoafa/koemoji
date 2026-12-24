#!/usr/bin/env bash
# 実 Discord の E2E テストを実行する。
#   e2e/run.sh          koemoji を起動し、発話側のシナリオを走らせ、停止後の状態まで確認する
#   e2e/run.sh cleanup  前回の実行の残りを掃除する(CI では always() で呼ぶ)
# 必要な環境変数: E2E_KOEMOJI_TOKEN、E2E_SPEAKER_TOKEN、E2E_GUILD_ID、E2E_VOICE_CHANNEL_ID、E2E_VOICE_CHANNEL_2_ID(任意。なければチャンネル移動の手順を飛ばす)、E2E_ENGINE_CHANNELS(エンジン名:文字起こし先のチャンネル ID のカンマ区切り。ASR_ENGINES と同じ集合)、E2E_KOEMOJI_USER_ID
# ローカルでは、リポジトリ直下の .env の DISCORD_E2E_*(APP_TOKEN、SPEAKER_TOKEN、GUILD_ID、VOICE_CHANNEL_ID、VOICE_CHANNEL_2_ID、ENGINE_CHANNELS、KOEMOJI_USER_ID)も読む
# 前提: e2e/target/koemoji-e2e.jar(mvn -Pe2e -pl e2e -am package)と、Docker イメージ koemoji:e2e(KOEMOJI_IMAGE で変更できる)
set -euo pipefail
cd "$(dirname "$0")/.."

# ローカル実行では、リポジトリ直下の .env にある DISCORD_E2E_* を E2E_* へ対応付ける(値は表示しない)。
# すでに設定された環境変数は上書きしないので、.env のない CI は従来どおり環境変数だけで動く。.env はコミットしない。
# worktree では .env が本体の clone 直下にあるので、git の共通ディレクトリの親も探す。E2E_ENV_FILE で明示もできる。
env_file="${E2E_ENV_FILE:-}"
if [ -z "$env_file" ]; then
  for dir in "$PWD" "$(git rev-parse --path-format=absolute --git-common-dir 2>/dev/null)/.."; do
    if [ -f "$dir/.env" ]; then env_file="$dir/.env"; break; fi
  done
fi
if [ -n "$env_file" ] && [ -f "$env_file" ]; then
  dotenv() {  # 引数: E2E_* の名前、.env の名前
    [ -z "${!1:-}" ] || return 0
    local value
    value=$(sed -n "s/^$2=//p" "$env_file" | head -1 | sed -e 's/^"\(.*\)"$/\1/' -e "s/^'\(.*\)'\$/\1/")
    if [ -n "$value" ]; then export "$1=$value"; fi
  }
  dotenv E2E_KOEMOJI_TOKEN DISCORD_E2E_APP_TOKEN
  dotenv E2E_SPEAKER_TOKEN DISCORD_E2E_SPEAKER_TOKEN
  dotenv E2E_GUILD_ID DISCORD_E2E_GUILD_ID
  dotenv E2E_VOICE_CHANNEL_ID DISCORD_E2E_VOICE_CHANNEL_ID
  dotenv E2E_VOICE_CHANNEL_2_ID DISCORD_E2E_VOICE_CHANNEL_2_ID
  dotenv E2E_ENGINE_CHANNELS DISCORD_E2E_ENGINE_CHANNELS
  dotenv E2E_KOEMOJI_USER_ID DISCORD_E2E_KOEMOJI_USER_ID
fi

# 必須の設定が欠けていたら、飛ばさずに失敗させる(CI では、設定がなければジョブごと skipped になるので、ここへは来ない)。
for name in E2E_KOEMOJI_TOKEN E2E_SPEAKER_TOKEN E2E_GUILD_ID E2E_VOICE_CHANNEL_ID E2E_ENGINE_CHANNELS E2E_KOEMOJI_USER_ID; do
  if [ -z "${!name:-}" ]; then echo "::error::$name is required" >&2; exit 1; fi
done

# cleanup は jar がなくても残りを掃除できるようにする
if [ "${1:-run}" != cleanup ]; then
  [ -f e2e/target/koemoji-e2e.jar ] || { echo "::error::e2e/target/koemoji-e2e.jar is missing: run mvn -Pe2e -pl e2e -am package" >&2; exit 1; }
fi

# 自分で作ったデータディレクトリ(キュー DB と音声)は、成功したら消す
own_data_dir=
if [ -z "${E2E_DATA_DIR:-}" ]; then own_data_dir=$(mktemp -d); export E2E_DATA_DIR="$own_data_dir"; fi
remove_data_dir() {
  [ -n "$own_data_dir" ] || return 0
  # コンテナが root で作ったファイルは、ホストのユーザーでは消せないので、コンテナから消す
  if [ -n "$(ls -A "$own_data_dir")" ]; then
    docker run --rm -v "$own_data_dir:/d" --entrypoint find "${KOEMOJI_IMAGE:-koemoji:e2e}" /d -mindepth 1 -delete
  fi
  rmdir "$own_data_dir"
}
# 既定は data/models(docs/development.md と同じ)。CI ではここをキャッシュする
export E2E_MODELS_DIR="${E2E_MODELS_DIR:-$PWD/data/models}"
mkdir -p "$E2E_MODELS_DIR" e2e/out
compose=(docker compose -f e2e/compose.yaml)
speaker=(java --enable-native-access=ALL-UNNAMED -jar e2e/target/koemoji-e2e.jar)

if [ "${1:-run}" = cleanup ]; then
  "${speaker[@]}" cleanup || true
  "${compose[@]}" down -v || true
  remove_data_dir
  exit 0
fi

# 成功でも失敗でも、元の終了コードを保ったまま、ログの保存、hs_err の回収、トークンの混入の確認を行う
finish() {
  local code=$?
  set +e
  # 失敗したまま Discord に接続し続けないように先に止め、停止時のログも残す。コンテナは、調査できるように残す
  "${compose[@]}" stop -t 30 >/dev/null 2>&1
  "${compose[@]}" logs --no-color > e2e/out/koemoji.log 2>&1
  cp "$E2E_DATA_DIR"/hs_err_pid*.log e2e/out/ 2>/dev/null
  if [ "$code" -ne 0 ]; then
    # 失敗が Discord 側の障害かどうかの切り分けに使う
    echo "Discord status: $(curl -fsS --max-time 10 https://discordstatus.com/api/v2/status.json 2>&1 | head -c 300)"
  fi
  for token in "$E2E_KOEMOJI_TOKEN" "$E2E_SPEAKER_TOKEN"; do
    if grep -rqF -- "$token" e2e/out; then
      echo "::error::a bot token appeared in the artifacts; removing them"
      rm -rf e2e/out
      code=1
      break
    fi
  done
  if [ "$code" -eq 0 ]; then
    remove_data_dir
  elif [ -n "$own_data_dir" ]; then
    echo "data directory is kept for investigation: $own_data_dir"
  fi
  exit "$code"
}
trap finish EXIT

fail() { echo "::error::$*"; exit 1; }

# パイプの途中で grep -q が閉じて SIGPIPE になるのを避けるため、ログは変数に取る
wait_for_log() {
  local pattern=$1 deadline=$((SECONDS + $2)) logs
  while true; do
    logs=$("${compose[@]}" logs --no-color 2>&1)
    if grep -q -- "$pattern" <<<"$logs"; then return 0; fi
    [ -n "$("${compose[@]}" ps -q --status running)" ] || fail "koemoji stopped before logging: $pattern"
    [ "$SECONDS" -lt "$deadline" ] || fail "timed out waiting for koemoji to log: $pattern"
    sleep 2
  done
}

"${speaker[@]}" cleanup || true

echo "step 0: start koemoji in E2E mode"
"${compose[@]}" up -d
wait_for_log 'e2e: registered' 300
wait_for_log 'e2e: joining voice channel' 60

# E2E モードの参加と登録はモデルの取得より先に済むので、音声認識の準備ができるまで待つ(初回は全エンジンのモデルをダウンロードする)
deadline=$((SECONDS + 600))
until "${compose[@]}" exec -T koemoji java -cp /app/koemoji.jar koemoji.HealthCheck >/dev/null 2>&1; do
  [ "$SECONDS" -lt "$deadline" ] || fail "koemoji did not become healthy within 600s"
  sleep 5
done

"${speaker[@]}" run 2>&1 | tee e2e/out/speaker.log

echo "step 6: health check, then stop koemoji"
"${compose[@]}" exec -T koemoji java -cp /app/koemoji.jar koemoji.HealthCheck || fail "koemoji health check failed before stopping"
"${compose[@]}" stop -t 30
container=$("${compose[@]}" ps -aq koemoji)
read -r exit_code restarts < <(docker inspect -f '{{.State.ExitCode}} {{.RestartCount}}' "$container")
# docker stop は SIGTERM を送り、JVM は 143 で終わる。強制終了(137)やクラッシュ(134)は異常
case "$exit_code" in 0 | 143) ;; *) fail "koemoji exited with code $exit_code" ;; esac
[ "$restarts" = 0 ] || fail "koemoji restarted $restarts times"
if compgen -G "$E2E_DATA_DIR/hs_err_pid*.log" >/dev/null; then fail "koemoji left an hs_err file"; fi
logs=$("${compose[@]}" logs --no-color 2>&1)
grep -q 'e2e: unregistered' <<<"$logs" || fail "koemoji did not log the unregistration on stop"
# jdave / libdave の ABI や意味が壊れると、シナリオが通っても libdave が ERROR を出す(jdave 0.1.9 で確認。0.1.8 では 1 行も出ない)ので、
# koemoji と発話側の両方のログに LibDave の ERROR があれば失敗にする
dave_errors=$(
  grep -E ' ERROR .*LibDave' <<<"$logs"
  grep -E ' ERROR .*LibDave' e2e/out/speaker.log
) || true
if [ -n "$dave_errors" ]; then
  echo "$dave_errors" | head -5
  fail "libdave reported errors (koemoji or speaker log); see e2e/out"
fi
echo "E2E passed"
