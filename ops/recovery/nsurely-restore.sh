#!/usr/bin/env bash
# NS-NFR-003: restore one backup set made by nsurely-backup.sh into a database (and optionally a document folder).
#
#   nsurely-restore.sh <backup-set-dir> <target-database> [documents-target-dir]
#
# Checks the set's SHA256SUMS first and refuses a damaged set. The target database is created if missing and must be
# empty unless NSURELY_RESTORE_OVERWRITE=yes, so a restore never lands on a live installation by accident. The backend
# must be stopped (systemctl stop nsurely-be) when restoring over the installation's own database.
set -euo pipefail

SET_DIR="${1:?usage: nsurely-restore.sh <backup-set-dir> <target-database> [documents-target-dir]}"
TARGET_DB="${2:?target database name required}"
DOCS_TARGET="${3:-}"
ENV_FILE="${NSURELY_ENV_FILE:-/etc/nsurely/nsurely.env}"

if [[ -r "$ENV_FILE" ]]; then
  set -a; . "$ENV_FILE"; set +a
fi
DB_URL="${NSURELY_DB_URL:-jdbc:mysql://127.0.0.1:3306/nsurely}"
DB_HOST="$(sed -E 's#^jdbc:mysql://([^:/]+).*#\1#' <<<"$DB_URL")"
DB_PORT="$(sed -nE 's#^jdbc:mysql://[^:/]+:([0-9]+).*#\1#p' <<<"$DB_URL")"; DB_PORT="${DB_PORT:-3306}"
ADMIN_USER="${NSURELY_RESTORE_DB_USER:-root}"
export MYSQL_PWD="${NSURELY_RESTORE_DB_PASSWORD:-}"

log() { echo "$(date -u +%FT%TZ) nsurely-restore: $*"; }

[[ "$TARGET_DB" =~ ^[A-Za-z0-9_]+$ ]] || { log "target database name must be letters, digits or _"; exit 2; }

log "verifying checksums in $SET_DIR"
( cd "$SET_DIR" && sha256sum --check --quiet SHA256SUMS ) || { log "checksum mismatch: the set is damaged"; exit 3; }

decrypt() { # file -> plain path on stdout
  if [[ -f "$1.gpg" ]]; then gpg --batch --quiet --decrypt "$1.gpg"; else cat "$1"; fi
}

mysqlc() { mysql --host="$DB_HOST" --port="$DB_PORT" --user="$ADMIN_USER" "$@"; }

mysqlc -e "CREATE DATABASE IF NOT EXISTS \`$TARGET_DB\` CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci"
TABLES=$(mysqlc -N -B -e "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = '$TARGET_DB'")
if [[ "$TABLES" != "0" && "${NSURELY_RESTORE_OVERWRITE:-no}" != "yes" ]]; then
  log "$TARGET_DB already has $TABLES tables; set NSURELY_RESTORE_OVERWRITE=yes to restore over it"; exit 4
fi

START=$(date +%s)
log "loading database into $TARGET_DB"
decrypt "$SET_DIR/database.sql.gz" | gunzip | mysqlc "$TARGET_DB"

if [[ -n "$DOCS_TARGET" && ( -f "$SET_DIR/documents.tar.gz" || -f "$SET_DIR/documents.tar.gz.gpg" ) ]]; then
  log "restoring documents into $DOCS_TARGET"
  mkdir -p "$DOCS_TARGET"
  decrypt "$SET_DIR/documents.tar.gz" | tar -C "$DOCS_TARGET" --strip-components=1 -xzf -
fi
log "restore finished in $(( $(date +%s) - START ))s"
