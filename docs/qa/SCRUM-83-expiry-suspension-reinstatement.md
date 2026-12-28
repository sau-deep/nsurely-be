# SCRUM-83: expiries, suspension and reinstatement of agents and brokers

Demo/QA scope. Every control below is enforced on the server; the screens only show and offer what the server allows.

## What it does

- **Tracked**: licence expiry (new field), appointment expiry, the active agreement's end date (new field) and every
  current onboarding document with an expiry date. An item is valid through its date and expired the day after.
- **New business stops at expiry**, read from the dates themselves (`ExpiryControls.problem`), so a late or failed job
  changes nothing: quotes and applications, issue, policy assignments and transfers (also backdated ones), new schemes
  under a broker, and the partner portal.
- **Suspension**: an hourly sweep records it with the reason. Editing dates, releasing a renewed document or activating
  a new agreement first records an expiry the sweep has not reached, so none passes without a suspension.
- **Reminders**: one per item, expiry date and interval (default 60, 30, 14, 7 and 1 days; Distribution → Expiries →
  Reminder intervals). A late sweep sends only the interval reached. A unique key stops a second one.
- **Queue**: Distribution → Expiries lists what is due, expired, or a licence with no date recorded.
- **Reinstatement**: asked for, verified and approved by three different people. The verifier may not have uploaded the
  evidence either. Evidence must be accepted after the suspension, current and unexpired, and nothing else may be
  expired. It is checked again at each step; a suspension changed in between stops the approval. Editing the
  appointment no longer reactivates it.

## Access

| Action | Who |
|---|---|
| See expiries and reinstatements | `READ_DISTRIBUTION` |
| Run the check, set intervals, ask for a reinstatement | `MANAGE_DISTRIBUTION` |
| Verify | `VERIFY_INTERMEDIARY` (Super Admin, Intermediary Verifier) |
| Approve | `APPROVE_INTERMEDIARY` (Super Admin) |
| Reject | either of the last two, not the person who asked |

Demo logins: `admin` asks, `verifier` verifies, `secadmin` approves.

## Good to know

- An expiry suspension stops new business only. Commission already earned is still paid; the payment hold on `SUSPENDED`
  applies to suspensions made by a person.
- A stopped agent or broker has no portal access, as before, so staff upload the renewed evidence.
- Licence expiry is empty on records made before this change. Those show as "Date not recorded" and are not suspended
  for it; SCRUM-82 reassesses existing records.
- `NSURELY_EXPIRY_REMIND_ONLY_DOCUMENTS` lists document types that are reminded about but do not suspend. Compliance
  should confirm which.
- Messages go through Communications. With no messaging provider its simulation answers and nothing leaves the system;
  the local `embedded` profile delivers to its own endpoint.
- Audit actions: Expiry reminder sent, Intermediary suspended, Intermediary lapsed, Intermediary expiry dates changed,
  Reinstatement requested, Reinstatement evidence verified, Intermediary reinstated, Reinstatement rejected.

## Evidence

- `ExpirySuspensionApiTest`: the day before, of and after expiry for each item, for agents and brokers, with no sweep
  run; renewals ahead of the sweep; reminders; the queue; reinstatement and every refused step.
- `DistributionApiTest`: an edit no longer reinstates.
- Frontend `tests/expiryRules.test.mjs`.
- Run by hand on 2026-12-28 with synthetic data. Browser, on an in-memory database: queue, reminder intervals, Check now
  twice (1 suspended and 2 reminded, then 0 and 0), ask, verify and approve as three users. API, on an empty MySQL 8.0
  database: all migrations, then the same path for one agent and one broker, with each refused step.
- Not run on nsurely.diva-it.in, nor on a copy of a database with existing intermediaries.
