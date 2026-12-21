# nsurely — Backup and Recovery Runbook (NS-NFR-003)

Targets from the specification: **RPO 15 minutes, RTO 2 hours**. These are targets. They count as met only once a
restore test on the production host has measured them (section 5). This runbook and its scripts are the mechanism;
the insurer's hosting team owns the schedule, the off-site copy and the evidence.

## 1. What is backed up

| Item | Where | How |
|---|---|---|
| Database (all business, finance, audit and configuration data) | MySQL database in `NSURELY_DB_URL` | `mysqldump --single-transaction`, gzip, SHA-256 |
| Binary log position | `binlog-position.txt` in each set | Recorded with the dump, for point-in-time recovery |
| Documents (schedules, claim and identity uploads) | `NSURELY_DOCUMENTS_DIR` | tar.gz, SHA-256 |
| Configuration and secrets | `/etc/nsurely/nsurely.env` | **Not** in the set: kept in the insurer's secret store |

Each set lives in `/var/backups/nsurely/<db>-<UTC timestamp>/` with `manifest.txt` (row counts of the control tables) and
`SHA256SUMS`. If `NSURELY_BACKUP_GPG_RECIPIENT` is set, each file is encrypted to that public key (NS-SH11-004).

## 2. Schedule (meets the 15-minute RPO)

1. **Full set nightly**: `nsurely-backup.sh` from root's crontab, e.g. `15 1 * * * /opt/nsurely/ops/recovery/nsurely-backup.sh`.
2. **Binary logs continuously**: enable `log_bin` and `binlog_expire_logs_seconds=604800` in `/etc/my.cnf.d/nsurely.cnf`,
   and copy closed binlogs off the host at least every 15 minutes (`mysqladmin flush-logs` then rsync). This is what
   bounds data loss to 15 minutes. The nightly dump alone bounds it to 24 hours.
3. **Off-site copy**: sync `/var/backups/nsurely` and the binlog copies to storage outside the host every hour.
4. Retention on the host: `NSURELY_BACKUP_KEEP_DAYS` (default 35). Off-site retention follows the insurer's policy.

A failed backup exits non-zero. Wire cron's mail or the monitoring agent to alert the on-call owner (NS-NFR-007).

## 3. Restore (RTO 2 hours)

1. Declare the incident and name the restore owner. Stop the backend: `systemctl stop nsurely-be`.
2. Pick the set: the latest one before the incident (`ls -1dt /var/backups/nsurely`).
3. Restore: `NSURELY_RESTORE_OVERWRITE=yes nsurely-restore.sh <set> nsurely /opt/nsurely/data/documents`.
   The script checks the checksums first and refuses a damaged set.
4. Point-in-time recovery (to within 15 minutes): replay the binlogs from the position in `binlog-position.txt`:
   `mysqlbinlog --start-position=<pos> <binlog files…> | mysql nsurely`, stopping at the last good time with `--stop-datetime`.
5. Start the backend: `systemctl start nsurely-be`. Liquibase checks the schema, and `InstallationGuard` checks that the
   database belongs to this insurer.
6. Check: `curl -k https://<host>/api/actuator/health` is UP, then sign in. Then compare the counts with the set's
   `manifest.txt`. Finance checks open period, unposted events and GL batches (Finance → Period close).
7. Replay held integrations: the outbox redelivers anything not yet delivered. Payment and payout `UNKNOWN` outcomes
   are re-queried before resubmission (NS-SH12-004).

## 4. Partial failures

| Failure | Action |
|---|---|
| Document store lost, database fine | `tar -C /opt/nsurely/data -xzf documents.tar.gz`. Document seals (SHA-256) show any file that does not match its record. |
| One table corrupted | Restore the set into a scratch database (`nsurely-restore.sh <set> nsurely_scratch`) and copy the rows back under change control. |
| Backup set damaged | `nsurely-restore.sh` refuses it on checksum. Use the previous set plus binlogs. |

## 5. Restore test (evidence)

Run `nsurely-restore-test.sh` at least monthly and after every database upgrade. It restores the latest set into a
scratch database, compares row counts with the manifest, checks the schema changelog and audit evidence tables, prints
`restore_seconds`, and drops the scratch database. Record each run:

| Date | Set | restore_seconds | Result | Run by | Reviewed by |
|---|---|---|---|---|---|
| | | | | | |

The RTO target is met when restore + point-in-time replay + checks (section 3) complete within 7,200 seconds in a
rehearsal on production-sized data.
