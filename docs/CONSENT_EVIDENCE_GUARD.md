# Consent evidence guard (NS-34, SCRUM-15)

Declaration consent (`declaration_consent_log`) is evidence. On MySQL, two `BEFORE` triggers make the database
refuse to change or delete a row:

- `trg_consent_log_no_update`
- `trg_consent_log_no_delete`

## Where the triggers come from

- **Changeset `051-declaration-consent-immutable-mysql`** created them first, with `failOnError: false`. A migrator that could not create triggers skipped them and nothing reported it. This changeset is left unchanged, because databases that already applied it hold its checksum.
- **Changesets `269-consent-evidence-guard-update` and `-delete`** create each trigger that is still missing.
  - If the trigger can't be created, these changesets **fail the migration**. The migrate job then stops with MySQL's reason.
  - If 051 already created the trigger, the changeset is marked as run and changes nothing.

## Check at every start

`ConsentEvidenceGuard` runs after the schema is migrated and before the web server accepts traffic. It reads `information_schema.TRIGGERS`. MySQL lists a trigger there only to an account that holds TRIGGER on the table, and the least-privilege runtime account does not. So for any guard it cannot see, it inserts a probe row in a transaction that is always rolled back and tries to UPDATE and DELETE only that row. A guard refuses with SQLSTATE 45000. No existing evidence row is touched.

- **A trigger is missing:** the application refuses to start. The message names the missing trigger and what to grant.
- **`nsurely.consent-evidence.require-guard=false`:** the application starts, but the `consentEvidenceGuard` health contributor reports `DOWN`. Use this for diagnosis only.
- **The runtime account holds `TRIGGER` or `SUPER`:** a warning is logged, because that account could drop the triggers.
- **Not MySQL (the embedded H2 used by tests and local demos):** the check reports that the read-only entity is the only control. It does not block the start.

## Privileges

### Stock MySQL 8

Binary logging is on by default. With binary logging on, `CREATE TRIGGER` needs `SUPER`, or the server needs `log_bin_trust_function_creators=1`.

### Migrator (`NSURELY_DB_MIGRATOR_USER`, used by the migrate job only)

```sql
GRANT ALL PRIVILEGES ON nsurely.* TO 'nsurely_migrator'@'%';   -- includes TRIGGER on the schema
```

The server also needs **one** of the following:

- `SET PERSIST log_bin_trust_function_creators = 1;` (a DBA sets this once), or
- a DBA runs the migrate job with an account that holds `SUPER`.

### Runtime (`NSURELY_DB_USER`)

The runtime account gets data access only: no `TRIGGER`, no `SUPER`, no DDL.

```sql
GRANT SELECT, INSERT, UPDATE, DELETE ON nsurely.* TO 'nsurely_app'@'%';
```

## Fixing a database where the guard is missing

1. Grant the migrator privileges listed above.
2. Re-run the migrate job. Changesets 269 create the missing triggers.
3. Restart the application. The start-up log reads `declaration_consent_log refuses UPDATE and DELETE`.

## Tests

- `ConsentEvidenceGuardTest`: the H2 behaviour. Runs in the normal build.
- `ConsentEvidenceGuardMySqlTest`: real MySQL 8 with binary logging on. Runs in CI job `mysql-migration`, or locally when `NSURELY_IT_MYSQL_URL` and the admin credentials are set. It covers two cases:
  - a migrator without the privilege fails the migration at changeset 269, and the guard refuses to start;
  - a valid setup rejects consent `UPDATE` and `DELETE` with SQLSTATE `45000`.
