# nsurely 07: premium collection confirmation, idempotency and reconciliation

This covers findings NS-20 and NS-32 from `nsurely_UI_Test_Report_2026-12-07` (tested BE b708f9f / FE 054063a). It is
sequence 07 of 10 and is in demo/QA scope only, with no production changes. The server enforces every rule. The
screens show what will be collected and send what the person confirmed, with one Idempotency-Key per confirmation.
Jobs never bypass authorization, and nothing is approved automatically.

## NS-20: staff "Record payment" twice recorded two premiums

**Reproduced in code.** `POST /portfolio/policies/{ref}/payments` took only `{method}`. The server priced the next
period and settled it on the MANUAL rail. Each click was a new, valid instruction, so a second click recorded the
following period: two receipts, two ledger entries and two `PremiumReceived` commission events. Other problems:

- The generic `IdempotencyFilter` covered the path, but the screen sent no key.
- There was no reference, so the same bank credit could be recorded twice.
- The screen defaulted the method to the first in its list, Orange Money, even for a debit-order policy.
- Nothing limited how far ahead a premium could be recorded.

**Change (backend, `sau-deep/nsurely-be`)**

- **The confirmation is required.** Staff send `amount`, `method` and `reference`, plus the `periodStart` they were
  shown. `GET /portfolio/policies/{ref}/payment-quote` returns what confirming now would collect:
  - the amount due, the period it pays for and its purpose;
  - paid-to before and after;
  - the advance limit and `payableFrom`;
  - the mandate and its method (`suggestedMethod`), and any debit collection in flight;
  - the policy's advance exceptions.
- **The amount and period must still be right.** An amount that is not the premium due gets 400 (`fieldErrors.amount`).
  A `periodStart` that is no longer the next period gets 409, "Nothing was collected". That is how a stale second
  click with a new key is refused.
- **Idempotency.**
  - With no `Idempotency-Key` the request gets 428. The key is stored on the payment attempt
    (`payment_transaction.client_key`, unique per policy) with a SHA-256 fingerprint of the confirmed request.
  - The same key and request return the first attempt, whatever its outcome. The same key with a different request
    gets 409 `IDEMPOTENCY_CONFLICT`.
  - This is durable, unlike the filter's 72-hour replay store, which still answers quick replays first.
  - The policy row is locked (`PESSIMISTIC_WRITE`), and then the key row, so concurrent clicks are serialized.
- **The external reference is used once.** It is unique per method (`reference_scope` `MANUAL:<METHOD>`), with the
  unique key `uk_payment_tx_external_ref`. A reused reference gets 409 and names the earlier transaction. A
  separate payment with its own reference and key goes through normally.
- **The mandate.**
  - A policy collected by debit order suggests Bank EFT, and a wallet mandate suggests its own wallet.
  - Any other method needs `offMandateReason` (400 otherwise). The workflow log records it as "Premium Off Mandate".
  - The same applies while the mandate's collection for the period is with the bank (SUBMITTED or PENDING), so the
    bank's answer goes to suspense instead of a double receipt.
- **The advance cap.** A period is payable from N calendar months before it starts, the quoted `payableFrom`, and is
  refused before that date. N comes from:
  1. `prod_servicing_rule.max_advance_months` (per product), otherwise
  2. the control `payment.advance_months_staff` (staff) or `payment.advance_months_portal` (portal). Both default
     to 1, within 0 to 24.

  A disabled control means no limit.
- **Advance exceptions, maker-checker.**
  - Beyond the cap, staff get 422 unless they name an approved exception (`exceptionRef`) for the same policy,
    period and amount.
  - `POST /portfolio/policies/{ref}/payment-exceptions` (UPDATE_POLICY) asks for one, with a reason of at least
    10 characters.
  - `POST /portfolio/payment-exceptions/{ref}/decision` (the new `APPROVE_PAYMENT_EXCEPTION`) decides it. It is
    granted to every role holding `APPROVE_JOURNAL`, the finance queue.
  - The requester cannot decide (403), and a rejection needs a note.
  - Approving collects nothing. The confirmed payment that names the exception uses it, once (`USED`).
  - `GET /portfolio/payment-exceptions?status=` lists the queue. Requests and decisions are in the workflow log.
- **Reconciliation (`PaymentSweep`, reused).**
  - It works in bounded batches (`nsurely.payments.sweep.batch-size`, default 200).
  - A failed check is retried with backoff (`retry-minutes` 15, doubling), up to `max-attempts` (5). It is then
    marked a reconciliation `EXCEPTION`, and a `PAYMENT_RECONCILIATION` staff alert goes to READ_PAYMENT (finance).
  - An attempt that never reached the provider and has expired gets the same treatment.
  - No receipt is written on a timeout.
  - A provider confirmation that arrives after expiry is not applied. It becomes a finance exception with an alert.
- **Reversal.** This reuses `CollectionsService` reversal (finance requests, a different journal approver approves).
  It writes the compensating ledger entry and one `PaymentReturned` event, which drives the commission clawback.
  Paid-to and allocation are recalculated from the billing ledger. The quote reads `paidToNow` from the first
  unsettled instalment.
- **Migration** `265-premium-collection-confirmation`:
  - adds the `payment_transaction` columns, unique keys and the sweep index;
  - adds `payment_advance_exception`;
  - adds `prod_servicing_rule.max_advance_months`;
  - adds the two controls;
  - adds the permission and its grants.

  Existing transactions have no key or reference and are unaffected.

**Change (frontend, `TechBulls-Sais/nsurely-fe`)**

- The policy screen's "Record a premium" loads the quote. It shows the amount and period and the mandate, and asks
  for a method (no default unless the policy has a mandate, then the mandate's method) and a reference.
  - When the method is not the mandate's, it asks why.
  - Beyond the advance limit it explains the limit and offers "Request exception".
- "Review payment" shows the confirmation: amount, method, reference, the period it pays for, and paid-to now and
  after. "Confirm" is disabled while the request is pending, and a second click is ignored.
- One `Idempotency-Key` is kept per confirmation. It is resent after no answer, a 5xx or `IDEMPOTENCY_IN_PROGRESS`,
  and replaced only after a definite 4xx. A 409 or 422 reloads the quote.
- Collections › Payments has a new "Advance payment exceptions" queue for Finance, with Approve, and Reject (note
  required).
- The logic is in `src/payments/paymentConfirm.js`.

## NS-32: customer portal "Pay premium BWP 250" could pay twice and far ahead

**Reproduced in code.** `POST /portfolio/shop/policies/{ref}/pay` took `{method}` and settled the next period. Each
click paid one more period, with no limit, so the portal could prepay without end. The card checkout
(`POST /checkout/{ref}/pay`) had no limit either.

**Change (backend)**

- The portal sends `amount`, `method` and `periodStart` with an `Idempotency-Key`, the same rules as staff, without a
  reference. The filter now covers `/portfolio/shop/policies`.
- `GET /portfolio/shop/policies/{ref}/payment-quote` covers the customer's own policies only. Beyond the portal
  limit it is `payable: false`, with `blockedReason` and `payableFrom`.
- Paying beyond the limit gets 422 ("at most N month(s)"). Customers cannot request exceptions (403).
- While a debit collection is with the bank, the portal gets 409.
- Card checkout applies the same limit and in-flight block, and checks the confirmed amount and period when sent. An
  open card attempt is already reused, so a second click starts nothing new.

**Change (frontend)**

- The portal pay step uses the same confirmation. It shows the amount, method, period, and paid-to now and after,
  and has no default method.
- Card sends the confirmed body to the hosted checkout.
- A blocked premium shows the reason and the date it becomes payable.

## Evidence

**Backend** (`PremiumCollectionApiTest`, 13 tests, all passing). Full suite: 998 tests, 1 skipped (`SoakTest`). One existing assertion changed: `PolicyWorkflowApiTest` now expects an unknown method ("Cash") to get 400 with `fieldErrors.method` instead of 422, because the confirmation is validated before anything is priced. The five classes that use card checkout were rerun after the checkout guard was added, and all pass.

| Test | Shows |
|---|---|
| `staffMustConfirmAmountMethodAndReferenceWithAKey` | No key → 428; missing amount, method or reference → 400; wrong amount → 400; nothing collected. |
| `twoClicksAndAReplayAfterTheKeyStoreIsPurgedWriteOneReceipt` | The report's steps (record payment ×2, same key): one receipt, one ledger entry, one `PremiumReceived`. |
| `theSameKeyWithADifferentRequestIsAConflict` | 409 `IDEMPOTENCY_CONFLICT`. |
| `aSecondClickWithANewKeyOnTheSameScreenCannotPayTheNextPeriod` | A new key with the old `periodStart` → 409 "Nothing was collected". |
| `concurrentClicksAndReplaysWriteExactlyOneReceipt` | Parallel requests, same key → one transaction, one receipt, one commission event. |
| `anExternalReferenceIsUsedOncePerMethod` | A reused reference → 409. The same text for another method is allowed. |
| `beyondTheAdvanceLimitStaffNeedAnExceptionApprovedBySomeoneElse` | 422 without an exception. The requester and a non-approver get 403. Finance approves; the payment uses it once and it does not open the next period. Two audit rows. |
| `aProductRuleSetsItsOwnAdvanceLimit` | `max_advance_months = 3` overrides the control. |
| `aDebitOrderPolicyIsNotRecordedAsOrangeMoneyWithoutAReason` | It suggests Bank EFT. Orange Money without a reason → 400; with one → recorded and audited. |
| `thePortalConfirmsTheAmountUsesAKeyAndCapsPayingAhead` | The report's portal steps: one receipt for a double click. Two months ahead → quote blocked, API 422, card checkout 422. No exception for customers. |
| `theSweepRetriesABoundedNumberOfTimesThenHandsTheTransactionToFinance` | Backoff, then `EXCEPTION` and an alert after `max-attempts`. No receipt. |
| `aProviderConfirmationAfterExpiryGoesToFinanceWithoutAReceipt` | A late provider success → exception and alert, no receipt. |
| `aReversalReconcilesWithoutSuppressingASeparatePayment` | Reversal: compensating entry, one `PaymentReturned`, paid-to recalculated. A replay after it collects nothing, and the period can be paid again. |

About 40 existing test classes now confirm their payments through the shared helper `testsupport/Payments`, which
reads the quote and sends a key and reference.

**Frontend** (`tests/payments.test.mjs`, `npm test`)

- No default method. A debit-order policy proposes Bank EFT, and Orange Money needs a reason.
- The body carries exactly the confirmed amount, currency, method, reference and period.
- The confirmation lines show amount, method, reference, period, and paid-to now and after.
- An exception is required beyond the limit, and must match the period and amount.
- The key is kept on no answer, 5xx or in-progress, and replaced after a definite 4xx.
- A 409 or 422 reloads the quote.
- The confirm button is disabled while pending. Both screens send the body with an Idempotency-Key.

**QA steps on the updated build**

1. support: Policies › POL-10844 › Record a premium. Choose Bank EFT, enter reference `EFT-QA-001`, then Review
   payment and Confirm, and double-click Confirm. Expect one receipt. The next quote moves on one period.
2. Repeat with the same reference: 409. With a new reference: the next period is recorded, a valid separate payment.
3. The third period, two months ahead: "Request exception" with a reason. As finance, Collections › Payments ›
   Advance payment exceptions › Approve. Back on the policy, Confirm records it.
4. Customer portal (qaone): View all policies › Pay premium BWP 250. Confirm and double-click: one payment. Pay
   again for next month: allowed. Then the month after: blocked, with "you can pay it from …".
5. Policy with a debit-order mandate: the method suggests Bank EFT. Choosing Orange Money asks why.

**Known limits**

- Transactions created before migration 265 have no key or reference. Their replays are covered only by the
  filter's 72-hour store.
- The advance limit counts calendar months back from the period's start, and compares that date with the business
  date (Africa/Gaborone). When the earlier month is shorter, its last day is used: with a limit of 1, a period
  starting 31 March 2027 is payable from 28 February 2027.
