#!/usr/bin/env bash
# 実 Discord の E2E テストを実行する。
#   e2e/run.sh          koemoji を起動し、発話側のシナリオを走らせ、停止後の状態まで確認する
#   e2e/run.sh cleanup  前回の実行の残りを掃除する(CI では always() で呼ぶ)
# 必要な環境変数: E2E_KOEMOJI_TOKEN、E2E_SPEAKER_TOKEN、E2E_GUILD_ID、E2E_VOICE_CHANNEL_ID、E2E_VOICE_CHANNEL_2_ID、E2E_TEXT_CHANNEL_ID、E2E_KOEMOJI_USER_ID
# 前提: e2e/target/koemoji-e2e.jar(mvn -Pe2e -pl e2e -am package)と、Docker イメージ koemoji:e2e(KOEMOJI_IMAGE で変更できる)
set -euo pipefail
cd "$(dirname "$0")/.."

# 実装を PoC より先にマージするので、Environment のシークレットが用意されるまでは失敗させずに飛ばす。
if [ -z "${E2E_KOEMOJI_TOKEN:-}" ] || [ -z "${E2E_SPEAKER_TOKEN:-}" ]; then
  echo "::warning::E2E secrets are not configured; skipping the real Discord E2E test"
  exit 0
fi

export E2E_DATA_DIR="${E2E_DATA_DIR:-$(mktemp -d)}"
export E2E_MODELS_DIR="${E2E_MODELS_DIR:-$PWD/e2e/.cache/models}"
mkdir -p "$E2E_MODELS_DIR" e2e/out
compose=(docker compose -f e2e/compose.yaml)
speaker=(java --enable-native-access=ALL-UNNAMED -jar e2e/target/koemoji-e2e.jar)

if [ "${1:-run}" = cleanup ]; then
  "${speaker[@]}" cleanup || true
  "${compose[@]}" down -v || true
  exit 0
fi

# 成功でも失敗でも、元の終了コードを保ったまま、ログの保存、hs_err の回収、トークンの混入の確認を行う
finish() {
  local code=$?
  set +e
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

# E2E モードの参加と登録はモデルの取得より先に済むので、音声認識の準備ができるまで待つ(初回はモデルをダウンロードする)
deadline=$((SECONDS + 300))
until "${compose[@]}" exec -T koemoji java -cp /app/koemoji.jar koemoji.HealthCheck >/dev/null 2>&1; do
  [ "$SECONDS" -lt "$deadline" ] || fail "koemoji did not become healthy within 300s"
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
echo "E2E passed"
