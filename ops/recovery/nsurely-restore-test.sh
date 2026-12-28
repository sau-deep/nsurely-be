#!/usr/bin/env bash
# NS-NFR-003 restore test: takes the latest backup set, restores it into a scratch database, compares the control
# table row counts with the set's manifest, checks Liquibase's changelog and the audit evidence table are present,
# then drops the scratch database. Prints the measured restore time so the RTO evidence is real, not assumed.
#
#   nsurely-restore-test.sh [backup-root]      default /var/backups/nsurely
#
# Exit 0 = the backup is restorable and matches its manifest. Record each run in the recovery log (runbook §5).
set -euo pipefail

BACKUP_ROOT="${1:-/var/backups/nsurely}"
HERE="$(cd "$(dirname "$0")" && pwd)"
SCRATCH="nsurely_restore_test_$(date -u +%Y%m%d%H%M%S)"
export MYSQL_PWD="${NSURELY_RESTORE_DB_PASSWORD:-}"
ADMIN_USER="${NSURELY_RESTORE_DB_USER:-root}"

LATEST="$(ls -1dt "$BACKUP_ROOT"/*-20* 2>/dev/null | head -1)"
[[ -n "$LATEST" ]] || { echo "no backup sets under $BACKUP_ROOT"; exit 2; }
echo "restore test of $LATEST into $SCRATCH"

cleanup() { mysql --user="$ADMIN_USER" -e "DROP DATABASE IF EXISTS \`$SCRATCH\`" || true; }
trap cleanup EXIT

START=$(date +%s)
"$HERE/nsurely-restore.sh" "$LATEST" "$SCRATCH"
ELAPSED=$(( $(date +%s) - START ))

FAIL=0
while IFS='=' read -r key expected; do
  [[ "$key" == rows.* ]] || continue
  table="${key#rows.}"
  [[ "$expected" == "n/a" ]] && continue
  actual=$(mysql --user="$ADMIN_USER" -N -B -e "SELECT COUNT(*) FROM \`$table\`" "$SCRATCH")
  if [[ "$actual" != "$expected" ]]; then
    echo "MISMATCH $table: manifest $expected, restored $actual"; FAIL=1
  else
    echo "ok $table: $actual rows"
  fi
done < "$LATEST/manifest.txt"

for t in DATABASECHANGELOG audit_evidence; do
  if [[ "$(mysql --user="$ADMIN_USER" -N -B -e "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='$SCRATCH' AND table_name='$t'")" != "1" ]]; then
    echo "MISSING table $t"; FAIL=1
  fi
done

echo "restore_seconds=$ELAPSED (RTO target 7200)"
[[ $FAIL -eq 0 ]] && echo "RESTORE TEST PASSED" || { echo "RESTORE TEST FAILED"; exit 1; }
