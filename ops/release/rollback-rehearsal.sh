#!/usr/bin/env bash
# NS-REL-001: rollback rehearsal. Usage:
#   ops/release/rollback-rehearsal.sh <previous-jar> <new-jar> [db-name]
# Needs: mysql client, java, curl, and NSURELY_DB_USER / NSURELY_DB_PASSWORD for a scratch database (never production).
set -euo pipefail

PREVIOUS_JAR=${1:?previous build jar}
NEW_JAR=${2:?new build jar}
DB=${3:-nsurely_rehearsal}
PORT=${NSURELY_REHEARSAL_PORT:-18091}
HERE=$(cd "$(dirname "$0")/.." && pwd)
START=$(date +%s)

step() { echo "[$(( $(date +%s) - START ))s] $*"; }

start_app() {
  NSURELY_PORT=$PORT SPRING_DATASOURCE_URL="jdbc:mysql://localhost:3306/$DB" java -jar "$1" >"/tmp/nsurely-rehearsal.log" 2>&1 &
  APP=$!
  for _ in $(seq 1 120); do
    if curl -fs "http://localhost:$PORT/actuator/health" >/dev/null; then return 0; fi
    sleep 2
  done
  echo "Application did not become healthy"; kill $APP || true; return 1
}

smoke() {
  curl -fs "http://localhost:$PORT/actuator/health" | grep -q UP
  curl -fs "http://localhost:$PORT/public/config" >/dev/null
}

step "1. Start the previous build on the scratch database"
start_app "$PREVIOUS_JAR"; smoke; kill $APP; wait $APP 2>/dev/null || true

step "2. Back up the database"
BACKUP=$("$HERE/recovery/nsurely-backup.sh" "$DB" | tail -1)

step "3. Start the new build (applies its changesets; the golden-vector gate runs)"
start_app "$NEW_JAR"; smoke; kill $APP; wait $APP 2>/dev/null || true

step "4. Roll back: restore the backup"
"$HERE/recovery/nsurely-restore.sh" "$BACKUP" "$DB"

step "5. Start the previous build again and smoke check"
start_app "$PREVIOUS_JAR"; smoke; kill $APP; wait $APP 2>/dev/null || true

step "Rehearsal passed in $(( $(date +%s) - START ))s (RTO target 7200s)"
