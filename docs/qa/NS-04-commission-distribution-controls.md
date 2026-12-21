# nsurely 04: commission rules, broker eligibility and finance payment controls

This covers findings NS-01, NS-12, NS-21 and NS-22 from `nsurely_UI_Test_Report_2026-12-07`. It is sequence 04 of 10.
It uses the draft identity of product configurations (`record_ref`, SCRUM-6) and the maker-checker pattern from
SCRUM-7. Commission accrual integration is verified again with SCRUM-12. It is demo/QA scope only, with no production
changes. Every control is enforced on the server; the frontend only offers what the signed-in person may do.

Automated evidence is `CommissionDistributionControlsApiTest` (one test per finding), with the updated
`DistributionApiTest`, `DistributionWorkflowApiTest` and `BankConfirmationApiTest`. Each control has a setting,
default on, that restores the old behaviour so the finding can be reproduced on a QA build:

| Setting | Env | Off reproduces |
| --- | --- | --- |
| `nsurely.distribution.rule-approval` | `NSURELY_DISTRIBUTION_RULE_APPROVAL` | NS-12 (rules apply at once, back-dating allowed) |
| `nsurely.distribution.channel-eligibility` | `NSURELY_DISTRIBUTION_CHANNEL_ELIGIBILITY` | NS-21 (direct-only product assigned to a broker) |
| `nsurely.distribution.payment-segregation` | `NSURELY_DISTRIBUTION_PAYMENT_SEGREGATION` | NS-22 (no payment reference, issuer may pay) |

## NS-01: a broker product cannot be released, and its rule cannot be added first

**Reproduced in code.** `DistributionService.createRule` looked the product up in `InsuranceProduct` by name, which
exists only once a configuration is released, and the screen listed `/public/products` only. The release checklist
required a commission rule for the product name. So the rule needed the release and the release needed the rule.

**Change**

- A rule may name a configuration not released yet by its stable reference (`configRef`, e.g. `CFG-005`). It is
  stored with `awaiting_release = true` and is never used by accrual, sales or servicing while it waits.
- `GET /distribution/commission-rules/products` lists live products to every reader, and configurations in Draft,
  In review, Approved, Scheduled or Pending to those who may propose (`MANAGE_DISTRIBUTION`) or approve
  (`APPROVE_COMMISSION_RULE`) rules. A product name that is neither live nor a configuration is refused with 422.
- The release checklist counts an approved rule for the product name or the configuration reference. Its detail
  says how many are still waiting for approval.
- The release (and the scheduled promotion from Scheduled to Active) calls `CommissionRuleService.released` in the
  same transaction. It binds the rule to the released product name and activates it if its date is due, so the
  product and its commission go live together or not at all.

**Test** `ns01_aBrokerProductBeingReleasedGetsAnApprovedDraftRuleThatActivatesWithTheRelease`: a product name that is
not live is refused; the draft is offered by reference; the rule is proposed by `admin`, waits for approval, cannot
be approved by its proposer (403), is approved by `finance`; the checklist turns green only after approval; the
release activates the rule and it is in force.

## NS-12: one person's entry changes rates at once, and can be back-dated

**Reproduced in code.** `createRule` saved an active rule straight away, from any date, with only a unique key on
product, type and date. The QA "Direct Shield Broker 15% / 5% from 2026-01-01" entry was in force immediately.

**Change**

- Rules are proposals (`PENDING_APPROVAL`). Approval needs `APPROVE_COMMISSION_RULE` and someone other than the
  proposer (compared by username and user id) and takes a pessimistic lock. Rejection needs a note.
- A rule cannot start before today: refused at proposal, and at approval if its start has passed while it waited
  (422 "back-date"). There is no back-dated path at all; a correction is a new rule from a future date.
- One pending proposal per product and type (409). A live rule for the same product, type and date is a 409.
- Rules are never edited. A newer rule takes over from its date and the previous one gets an `effective_to`, so
  historical statements keep the rate that applied. `version_no`, reason, proposer, approver and times are kept.
- The only job is `activateDue` (`nsurely.distribution.rule-activation-cron`, 00:15 daily). It activates rules that are
  already approved and due, and reports pending rules past their start and approved rules whose configuration was
  withdrawn. It never approves anything.
- Super Admin keeps `APPROVE_COMMISSION_RULE` so a demo has a second approver; the new "Commission Finance" role has it
  too.

**Test** `ns12_aRateIsNeverChangedByOnePersonOrBackDated`: back-dated proposal 422; second pending 409;
`distribution` cannot approve (403); `finance` approves, the rule is APPROVED but not yet current; a rejection
needs a note; a rule whose start passed is refused at approval and reported by `activateDue`; a rule from today
activates and ends the previous one yesterday.

## NS-21: a direct-only product was assigned to a broker and earned commission

**Reproduced in code.** `assign` checked only the appointment, and accrual checked only the agreement. Nothing read
the product's channels, so POL-10844 (QA Direct Shield, channels Operations + Customer portal) was assigned to
Mokolodi Insurance Brokers and accrued.

**Change** (`ChannelEligibility`)

- A product may go through an intermediary when its new-business distribution scope names the intermediary's type,
  or, without a scope, when its released configuration in force lists "Broker portal". A product with neither (seed
  catalogue products) is unrestricted. An active agreement must also allow the intermediary's channel.
- An ineligible assignment is refused with 422, naming the channels. With an `exceptionReason` it becomes a pending
  exception, approved by a second `MANAGE_DISTRIBUTION` user through the existing transfer approval. No commission
  accrues until it is approved. Approval re-checks the intermediary and the channel.
- Accrual re-checks the channel for every assignment that is not an approved exception. An ineligible one opens a
  `CHANNEL_NOT_ELIGIBLE` commission exception instead of accruing (this also covers assignments made before this
  change).
- `GET /distribution/reconciliation` adds `controls.ineligibleAccruals` for accruals already made on ineligible
  assignments. It reports; it never reverses or releases anything.

**Test** `ns21_aDirectOnlyProductIsAssignedToABrokerOnlyAsAnApprovedExceptionAndEarnsNothingOtherwise`.

## NS-22: one Super Admin issued and paid a statement, with no payment reference

**Reproduced in code.** Issue, approve and pay all checked `PAY_COMMISSION`, held only by Super Admin. Pay took no
body, and the Finance Controller user was disabled.

**Change**

- Three permissions: `ISSUE_COMMISSION_STATEMENT` (POST /distribution/statements), `APPROVE_COMMISSION_STATEMENT`,
  and `PAY_COMMISSION`. All three are segregated: Super Admin holds none of them, so the top role takes no part in
  the commission money flow.
- The approver is not the issuer; the payer is neither the issuer nor the approver (403).
- Paying needs `paymentReference` (unique across statements, 409 if reused). Sending the same reference again for
  the same statement returns it unchanged; one `COMMISSION_PAID` event is published.
- Releasing a payment batch needs the bank reference too (unique across batches); each statement is paid as
  `<reference>/<statement>`, and the preparer cannot release.
- Accruals are deduplicated per receipt and intermediary (`accrual_key`, unique), so a receipt replayed under a new
  event id accrues once. Reconciliation reports duplicate accruals, unmatched reversals and paid statements without a
  reference. The nightly reconciliation job (`nsurely.distribution.reconciliation-cron`) only logs.
- New role "Commission Finance" (READ_DISTRIBUTION, READ_FINANCE, APPROVE_COMMISSION_STATEMENT, PAY_COMMISSION,
  APPROVE_COMMISSION_RULE). In the demo context, `finance` is enabled with it and `finance2` is added, so approval and
  payment are done by two different finance users.

**Test** `ns22_issuerApproverAndPayerAreThreePeopleAndAPaymentIsPostedOnce`.

## Migration

`267-commission-distribution-controls.yaml`:

- `dist_commission_rule`: status (existing rows `ACTIVE`), config_ref, awaiting_release, version_no, reason, maker and
  approver identities, decision note, activated_at, effective_to, live_key (unique, replaces
  `uk_dist_rule_product_type_from`), lock_version. Existing rates are untouched.
- `dist_policy_assignment`: channel_check, channel_note (existing rows null; accrual checks them).
- `dist_statement.payment_reference`, `dist_payment_batch.payment_reference` (unique, nullable for history).
- `dist_commission.accrual_key` (unique, null for history).
- Permissions, the Commission Finance role and the Commission Officer role (READ_DISTRIBUTION,
  ISSUE_COMMISSION_STATEMENT); demo-context users `distribution` (Commission Officer, issues), `finance` and
  `finance2` (Commission Finance, approve and pay).

## Results (2026-12-15)

- `CommissionDistributionControlsApiTest`: 4/4 pass with the defaults.
- Reproduction, each setting off on its own (`-Dnsure.distribution.<setting>=false`):
  - `rule-approval` off: ns12 fails (the rule is in force at once and back-dating is accepted). ns01 and ns21 fail too, because they expect a rule to wait for approval.
  - `channel-eligibility` off: ns21 fails (the direct-only policy is assigned to the broker and accrues).
  - `payment-segregation` off: ns22 fails (paid without a reference).
- Full backend suite: 1002 run, 0 failures, 0 errors, 1 skipped (pre-existing).
- Frontend: `npm test` 84/84 pass (11 new in `tests/commissionControls.test.mjs`), and `vite build` passes. The screens were not exercised against a running server.
