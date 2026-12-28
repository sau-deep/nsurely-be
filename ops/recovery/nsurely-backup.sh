#!/usr/bin/env bash
# NS-NFR-003: back up one nsurely installation — the MySQL database and the document store — into one dated,
# checksummed set. Run as root from cron on the server; see RECOVERY_RUNBOOK.md.
#
#   nsurely-backup.sh [backup-dir]          default /var/backups/nsurely
#
# Reads the database settings from /etc/nsurely/nsurely.env (NSURELY_DB_URL, NSURELY_DB_USER, NSURELY_DB_PASSWORD) and the
# document folder from NSURELY_DOCUMENTS_DIR (default /opt/nsurely/data/documents). The dump is a consistent snapshot
# (--single-transaction), and the binary log position is recorded so point-in-time recovery can replay from it.
# Optional encryption: set NSURELY_BACKUP_GPG_RECIPIENT to a public key id and each file is encrypted to it.
set -euo pipefail

ENV_FILE="${NSURELY_ENV_FILE:-/etc/nsurely/nsurely.env}"
BACKUP_ROOT="${1:-/var/backups/nsurely}"
KEEP_DAYS="${NSURELY_BACKUP_KEEP_DAYS:-35}"

if [[ -r "$ENV_FILE" ]]; then
  set -a; . "$ENV_FILE"; set +a
fi

DB_URL="${NSURELY_DB_URL:-jdbc:mysql://127.0.0.1:3306/nsurely}"
DB_HOST="$(sed -E 's#^jdbc:mysql://([^:/]+).*#\1#' <<<"$DB_URL")"
DB_PORT="$(sed -nE 's#^jdbc:mysql://[^:/]+:([0-9]+).*#\1#p' <<<"$DB_URL")"; DB_PORT="${DB_PORT:-3306}"
DB_NAME="$(sed -E 's#^jdbc:mysql://[^/]+/([^?]+).*#\1#' <<<"$DB_URL")"
DB_USER="${NSURELY_DB_USER:-nsurely}"
DOCS_DIR="${NSURELY_DOCUMENTS_DIR:-/opt/nsurely/data/documents}"
[[ "$DOCS_DIR" = /* ]] || DOCS_DIR="/opt/nsurely/$DOCS_DIR"

STAMP="$(date -u +%Y%m%dT%H%M%SZ)"
SET_DIR="$BACKUP_ROOT/$DB_NAME-$STAMP"
umask 077
mkdir -p "$SET_DIR"

log() { echo "$(date -u +%FT%TZ) nsurely-backup: $*"; }

log "database $DB_NAME on $DB_HOST:$DB_PORT -> $SET_DIR"
MYSQL_PWD="${NSURELY_DB_PASSWORD:-}" mysqldump --host="$DB_HOST" --port="$DB_PORT" --user="$DB_USER" \
  --single-transaction --quick --routines --triggers --events --hex-blob --set-gtid-purged=OFF \
  --source-data=2 "$DB_NAME" 2>"$SET_DIR/mysqldump.err" | gzip -9 > "$SET_DIR/database.sql.gz" || {
    log "mysqldump failed: $(cat "$SET_DIR/mysqldump.err")"; exit 1; }

# The binlog file and position the dump is consistent with (for point-in-time recovery to the RPO).
zcat "$SET_DIR/database.sql.gz" | grep -m1 -E "^-- CHANGE (MASTER|REPLICATION SOURCE) TO" > "$SET_DIR/binlog-position.txt" || true

if [[ -d "$DOCS_DIR" ]]; then
  log "documents $DOCS_DIR"
  tar -C "$(dirname "$DOCS_DIR")" -czf "$SET_DIR/documents.tar.gz" "$(basename "$DOCS_DIR")"
else
  log "no document folder at $DOCS_DIR (skipped)"
fi

# Manifest: what was backed up, from where, with row counts of the control tables a restore test compares.
{
  echo "installation_db=$DB_NAME"
  echo "taken_at_utc=$STAMP"
  echo "host=$(hostname)"
  echo "documents_dir=$DOCS_DIR"
  for t in ins_policy ins_claim fin_journal int_outbox_event audit_evidence; do
    n=$(MYSQL_PWD="${NSURELY_DB_PASSWORD:-}" mysql --host="$DB_HOST" --port="$DB_PORT" --user="$DB_USER" -N -B \
          -e "SELECT COUNT(*) FROM \`$t\`" "$DB_NAME" 2>/dev/null || echo "n/a")
    echo "rows.$t=$n"
  done
} > "$SET_DIR/manifest.txt"

if [[ -n "${NSURELY_BACKUP_GPG_RECIPIENT:-}" ]]; then
  for f in "$SET_DIR"/database.sql.gz "$SET_DIR"/documents.tar.gz; do
    [[ -f "$f" ]] || continue
    gpg --batch --yes --trust-model always --recipient "$NSURELY_BACKUP_GPG_RECIPIENT" --output "$f.gpg" --encrypt "$f"
    shred -u "$f" 2>/dev/null || rm -f "$f"
  done
fi

( cd "$SET_DIR" && sha256sum -- * > SHA256SUMS )
log "checksums written; set complete"

# Retention: sets older than KEEP_DAYS are removed (keep off-site copies under the insurer's own policy).
find "$BACKUP_ROOT" -maxdepth 1 -type d -name "$DB_NAME-*" -mtime +"$KEEP_DAYS" -print -exec rm -rf {} + || true
echo "$SET_DIR"
