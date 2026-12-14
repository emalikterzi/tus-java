#!/usr/bin/env bash
# End-to-end run: the official tus-js-client against both example servers, each with the file store
# and with S3 (S3Mock in Docker). Run from the repository root after `mvn install -DskipTests`:
#
#   tus-e2e/run.sh                 # all four combinations
#   tus-e2e/run.sh netty-s3        # one of: netty-file netty-s3 spring-file spring-s3
#
# Needs JDK 21+, Node 20+, Docker (S3 runs only), and `npm install` in tus-e2e.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
E2E="$ROOT/tus-e2e"
WORK="$E2E/work"
S3_PORT=19090
NETTY_PORT=18080
SPRING_PORT=18081
BUCKET=tus-e2e
MAX_SIZE=$((64 * 1024 * 1024))
COMBINATIONS=("${@:-netty-file netty-s3 spring-file spring-s3}")
COMBINATIONS=(${COMBINATIONS[*]})

rm -rf "$WORK" && mkdir -p "$WORK"
SERVER_PID=""
S3_STARTED=""

cleanup() {
  [[ -n "$SERVER_PID" ]] && kill "$SERVER_PID" 2>/dev/null || true
  [[ -n "$S3_STARTED" ]] && docker rm -f tus-e2e-s3 >/dev/null 2>&1 || true
}
trap cleanup EXIT

wait_for() { # url
  for _ in $(seq 1 120); do
    curl -s -o /dev/null -X OPTIONS "$1" && return 0
    sleep 0.25
  done
  echo "server at $1 did not come up" >&2
  return 1
}

start_s3() {
  [[ -n "$S3_STARTED" ]] && return
  docker rm -f tus-e2e-s3 >/dev/null 2>&1 || true
  docker run -d --rm --name tus-e2e-s3 -p "$S3_PORT:9090" adobe/s3mock:5.2.3 >/dev/null
  S3_STARTED=1
  for _ in $(seq 1 120); do
    curl -s -o /dev/null "http://127.0.0.1:$S3_PORT/" && break
    sleep 0.25
  done
  curl -s -o /dev/null -X PUT "http://127.0.0.1:$S3_PORT/$BUCKET"
}

NETTY_CP=""
netty_classpath() {
  if [[ -z "$NETTY_CP" ]]; then
    (cd "$ROOT" && mvn -q -pl tus-example-netty dependency:build-classpath -Dmdep.outputFile="$WORK/netty.cp")
    NETTY_CP="$ROOT/tus-example-netty/target/classes:$(cat "$WORK/netty.cp")"
  fi
}

S3_ARGS_NETTY=(--store=s3 "--s3-endpoint=http://127.0.0.1:$S3_PORT" "--s3-bucket=$BUCKET" --s3-access-key=test --s3-secret-key=test)
S3_ARGS_SPRING=(--uploads.store=s3 "--uploads.s3.endpoint=http://127.0.0.1:$S3_PORT" "--uploads.s3.bucket=$BUCKET"
                --uploads.s3.access-key=test --uploads.s3.secret-key=test "--uploads.s3.max-upload-size=$MAX_SIZE")

status=0
for combination in "${COMBINATIONS[@]}"; do
  server="${combination%-*}"; store="${combination#*-}"
  echo "=== $combination"
  case "$combination" in
    netty-file)
      netty_classpath
      java -cp "$NETTY_CP" com.emtdev.tus.examples.netty.TusNettyServerMain --port=$NETTY_PORT \
        --max-size=$MAX_SIZE --dir="$WORK/netty-file" >"$WORK/$combination.log" 2>&1 &
      verify="file:$WORK/netty-file" ;;
    netty-s3)
      netty_classpath; start_s3
      java -cp "$NETTY_CP" com.emtdev.tus.examples.netty.TusNettyServerMain --port=$NETTY_PORT \
        --max-size=$MAX_SIZE "${S3_ARGS_NETTY[@]}" --s3-prefix=netty/ >"$WORK/$combination.log" 2>&1 &
      verify="s3:http://127.0.0.1:$S3_PORT/$BUCKET/netty/" ;;
    spring-file)
      java -jar "$ROOT/tus-example-spring/target/tus-example-spring-2.0.0-SNAPSHOT.jar" --server.port=$SPRING_PORT \
        --tus.max-size=${MAX_SIZE}B --uploads.directory="$WORK/spring-file" >"$WORK/$combination.log" 2>&1 &
      verify="file:$WORK/spring-file" ;;
    spring-s3)
      start_s3
      java -jar "$ROOT/tus-example-spring/target/tus-example-spring-2.0.0-SNAPSHOT.jar" --server.port=$SPRING_PORT \
        --tus.max-size=${MAX_SIZE}B "${S3_ARGS_SPRING[@]}" --uploads.s3.prefix=spring/ >"$WORK/$combination.log" 2>&1 &
      verify="s3:http://127.0.0.1:$S3_PORT/$BUCKET/spring/" ;;
    *) echo "unknown combination $combination" >&2; exit 2 ;;
  esac
  SERVER_PID=$!
  port=$([[ "$server" == netty ]] && echo $NETTY_PORT || echo $SPRING_PORT)
  wait_for "http://127.0.0.1:$port/files"
  node "$E2E/e2e.mjs" --endpoint="http://127.0.0.1:$port/files" --verify="$verify" \
    --max-size=$MAX_SIZE --label="$combination" || status=1
  kill "$SERVER_PID" 2>/dev/null || true
  wait "$SERVER_PID" 2>/dev/null || true
  SERVER_PID=""
done
exit $status
