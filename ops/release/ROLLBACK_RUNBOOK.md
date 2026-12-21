# nsurely — Release Rollback Runbook and Rehearsal (NS-REL-001)

A release is one manifest of **code + database + configuration**: the backend image tag, the frontend build, the
Liquibase changeset id the database reaches, and the product configuration packages (each HMAC-signed, NS-ARC-004).
`GET /deployment/release-manifest` shows the manifest of what is running; `deploy/release-manifest.example.yml`
is the shape of the manifest a release is approved against.

## When to roll back

- The post-deploy smoke checks fail (health, sign-in, quote, issue on a test policy, claim lodgement).
- The golden-vector gate refuses to start the new build (NS-SH03-006) — the old build keeps running.
- An incident within the release window traces to the release.

## Roll back

1. **Freeze** writes: switch the frontend to the maintenance page; stop the outbox dispatcher
   (`nsurely.integration.dispatch-delay-ms` very high) so no partner sees half a release.
2. **Database**: Liquibase changesets in this repository are additive (new tables/columns, seeded rows). Where a
   release only added, the previous build runs on the new schema — no database rollback. Where a changeset changed or
   removed data, restore the pre-release backup taken in step 0 of the release checklist with
   `ops/recovery/nsurely-restore.sh <backup>` (RPO 15 min, RTO 2 h; see `ops/recovery/RECOVERY_RUNBOOK.md`).
3. **Code**: redeploy the previous backend image and frontend build named in the previous release manifest.
4. **Configuration**: product configurations activated by the release are rolled back with
   `POST /portfolio/product-configs/{ref}/rollback` (maker-checker), which restores the previous approved version.
5. **Verify**: `GET /actuator/health`, the smoke checks, and `GET /deployment/release-manifest` shows the previous
   manifest; un-freeze; restart the dispatcher; the outbox delivers anything held.
6. **Record**: the incident, the manifest rolled back from and to, and the evidence chain entries.

## Rehearsal

`ops/release/rollback-rehearsal.sh` rehearses steps 2–5 against a scratch database before every release:
backup → apply the new changesets → start the new build → smoke check → restore the backup → start the previous
build → smoke check. It prints each step's timing so the RTO can be compared with the 2-hour target, and exits non-zero
if any step fails. Keep its output with the release approval.
