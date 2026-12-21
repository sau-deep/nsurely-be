# nsurely 06: application rating, underwriting and a consistent cover snapshot

This covers findings NS-16, NS-17, NS-18 and NS-19 from `nsurely_UI_Test_Report_2026-12-07` (tested BE b708f9f / FE
054063a). It is sequence 06 of 10 and is in demo/QA scope only, with no production changes. The server enforces every
rule. The screens show the stored quote and submit it by reference and version. Jobs never bypass authorization, and
nothing is approved automatically. Issued contracts are never rewritten: a mismatch is flagged and listed.

Automated evidence: `ApplicationRatingCoverSnapshotTest` (backend, 6 tests) and `tests/newBusiness.test.mjs`
(frontend, 8 tests). Reproduction: the backend tests were also run with the three new controls switched off
(`-Dnsure.underwriting.honour-product-approach=false -Dnsure.new-business.quote-version-required=false
-Dnsure.quotes.require-consistent-cover=false`). The NS-16, NS-18 (plan/rate) and NS-19 tests then fail as the report
describes, and with the defaults they pass.

## NS-16 (APP-2049): a "Manual review" product accepted by the rules

**Reproduced in code.** `UnderwritingService.assess()` never read the product configuration's underwriting approach.
QA Direct Shield fell to the default rule set, which accepted BWP 300,000 with no evidence. Issue checked only the case
status, so the rules' acceptance issued.

With the control off, `ns16_…` fails: the new application is "Ready to issue".

**Change**

- New `UnderwritingApproach` reads the released (ACTIVE) product configuration for the product and plan. It reads:
  - a configuration published to that plan (`published_tier_id`) first;
  - otherwise a product-wide one.
- `assess()` records the approach on the case (`uw_case.approach` = RULES or MANUAL_REVIEW) and the configuration
  (`uw_case.config_ref`, e.g. "CFG-001 v1").
- A manual-review product always refers the case, with the reason "Manual review: product configuration … ". Its
  `maxCoverWithoutEvidence` asks for a "Medical examination report" when the cover exceeds it.
- The rules can never accept a manual-review case:
  - `decideByRules` refuses;
  - clearing a screening hit does not auto-accept it.
- Issue refuses (422) a case the rules accepted on a product that is now manual review: "An underwriter must reopen
  the case and decide it." It does not rewrite the case. After an underwriter reopens and decides it, it issues.
- The case view shows `approach` and `configRef`.

**Test:** `ns16_aManualReviewPlanIsReferredAndAnApplicationTheRulesAcceptedEarlierIsNotIssued`. It checks:

- referred with no decision;
- evidence requested;
- issue 422;
- the earlier rules-accepted application gets 422 and is listed in the reconciliation;
- reopen, decide by the underwriter, then issue succeeds.

## NS-17: changing product throws, and the old plan's price shows

**Reproduced in code.**

- The cause of the error: the Radix select echoes `""` (or a plan of the previous product) while its options change.
  The tier handler did `tiers.find(...)` and then read `tier.priceIsFrom` with no guard, which gave "Cannot read
  properties of undefined".
- The cause of the stale price: `useLifeQuote` kept the previous quote while the new one loaded, and showed any
  response that came back.

**Change (frontend)**

- `src/newBusiness/quoteState.js`:
  - `chooseProduct` and `chooseTier` never read a missing product or plan. An empty or unknown value keeps a still-valid
    choice, or else clears the plan and its price.
  - A product change resets plan, price and covered lives together.
- `useLifeQuote` clears the price as soon as the request changes. It aborts the earlier request (`AbortController`;
  `request()` now accepts `signal`) and drops any response whose product or plan is not the one asked for.

**Tests:** `NS-17: …` in `tests/newBusiness.test.mjs`. They cover:

- a missing or empty plan does not throw;
- the product change resets plan, price and lives;
- Silver's BWP 35 arriving after Bronze was chosen is not shown;
- only the latest request counts, and earlier ones are aborted.

## NS-18 (POL-10843 / CLM-0843 / UW-000002): three cover amounts, and a reserve above the payable

**Reproduced in code.**

- The NS-02 release put the Family Funeral plan on sale at 300,000. Its rate version still priced the main insured
  for 25,000, so the policy said 300,000 and its covered life 25,000.
- A claim with no named life took the policy amount. The per-event funeral limit capped it at 50,000, and the reserve
  was set to that 50,000.
- The limits used the life row (25,000), hence "Limit cap −25,000" and a most-payable of 25,000.

**Change**

- **Quote and issue.** A rated plan whose rates price the main insured for another cover is not quoted (422 "… cannot
  be quoted until the plan's cover and its rates agree"). An application on it is refused the same way. Issue refuses
  a quote whose main life cover differs from its sum assured.
- **Claims.**
  - A claim's cover is the cover in force for the insured life on the event date (`ClaimFinancials.coverOn`):
    - a dependant has their own cover;
    - for the main insured, a sum-assured endorsement applied after the event date gives the cover before it;
    - otherwise the main insured has the covered-life snapshot.
  - The policy limit is never below the life's cover, so no negative cap appears.
  - A policy whose amount and main life disagree shows a "Cover mismatch" line. Nothing is rewritten.
- **Reserve.** The opening and reopening reserve is the calculation's most payable. `ClaimFinancials.reserve` refuses
  any reserve above the claim's cover.
- **Read-only reconciliation.** `GET /portfolio/reconciliation/cover` (READ_POLICY) lists:
  - plans whose rates disagree with their cover;
  - policies whose amount differs from the main life's cover;
  - policies whose amount or premium differs from their quote;
  - claims whose reserve is above the payable;
  - cases the rules accepted on a manual-review product.

  Each item says who acts on it. Nothing is changed.

**Tests:**

- `ns18_clm0843_…`:
  - amount, reserve, life limit and most payable are 25,000;
  - no "Limit cap" line;
  - a "Cover mismatch" line;
  - the policy amount is still 300,000;
  - it is listed in the reconciliation;
  - a reserve of 50,000 is refused.
- `ns18_aClaimForAnEventBeforeASumAssuredChange…`: an SA endorsement from Bronze to Silver is applied today. A claim
  for an event 10 days earlier has cover, limit and reserve of 25,000.
- `ns18_aPlanWhoseRatesArePricedForAnotherCover…`: the quote and the application get 422, and the plan is listed.

## NS-19 (APP-2050): the submitted premium differs from the review, and the funeral plan lists "Death benefit"

**Reproduced in code.**

- The wizard spread its own `data`, including the plan's "from" premium (15), into the application. The server
  priced it again to 25.
- The quote trace's benefits came from the plan description, which a configuration had replaced with a default
  "Death benefit".

**Change**

- **Benefits.** The quote trace's benefits are the product's approved BENEFIT wording titles in force on the pricing
  date (Family Funeral: "Funeral benefit"). The trace also gets `planDescription` and `plan {tierId, name, cover}`.
- **Submission.** An application on a quote must name `quoteVersion` (422 otherwise;
  `nsurely.new-business.quote-version-required`). It is refused with 409 when:
  - the version was replaced ("… was replaced by version 2. Review the revised offer…");
  - the quote was already taken up;
  - a product, plan or premium sent beside it differs from the quote ("premium 15 (quoted 25.00)").

  An expired or other customer's quote is refused.
- **Frontend.** The Review step creates the stored quote (`POST /portfolio/quotes`) and shows the quote's cover,
  premium, benefit names, reference and version. Submitting sends `quoteRef` and `quoteVersion` and no premium or
  cover; submit stays disabled until the quote is shown. A 409 prices again and shows the new offer.

**Tests:**

- `ns19_…`:
  - `benefits` = ["Funeral benefit"], not "Death benefit";
  - v1 after a requote gets 409, no version gets 422, premium 15 gets 409, another plan gets 409;
  - v2 gets 200 "Ready to issue";
  - the quote is ACCEPTED and linked to the application, and a second use gets 409;
  - the policy premium equals the reviewed premium;
  - the policy amount equals the main life's cover (25,000).
- `ns17_aThirtyTwoYearOldsBronze…`, the acceptance criterion "age 32 Bronze, 50% loading kept": the reviewed,
  submitted and quoted premium are the same. An underwriter's 50% loading gives a revised offer of 1.5 × that. Once
  accepted, the policy issues on quote v2 at the loaded premium, and the replay reproduces it.
- Frontend `NS-19: …`: the body carries `quoteRef` and `quoteVersion` and no `premium` or `amount`. Benefit labels
  come from the quote. A 409 asks for a new price.

## Migration and configuration

| Item | Default | Purpose |
| --- | --- | --- |
| `264-application-rating-cover-snapshot.yaml` | n/a | `uw_case.approach varchar(20)`, `uw_case.config_ref varchar(30)` (nullable; existing cases read as RULES and are re-checked against the current configuration at issue) |
| `nsurely.underwriting.honour-product-approach` (`NSURELY_UW_HONOUR_PRODUCT_APPROACH`) | true | NS-16 manual review routing and issue gate |
| `nsurely.new-business.quote-version-required` (`NSURELY_QUOTE_VERSION_REQUIRED`) | true | NS-19 explicit quote version at submission |
| `nsurely.quotes.require-consistent-cover` (`NSURELY_QUOTES_REQUIRE_CONSISTENT_COVER`) | true | NS-18 one sum assured across plan, rates, quote and life snapshot |

## QA steps on the updated build

1. **NS-16.** Set QA Direct Shield to Manual review, then apply for BWP 300,000. Expect Under review, case approach
   MANUAL_REVIEW, and evidence requested. Issue refuses. APP-2049 (if still unissued) is refused at issue and appears in
   `GET /portfolio/reconciliation/cover`.
2. **NS-17.** In New application, switch product several times, then switch plan. Expect no console error. While
   repricing the price shows "Pricing…"; Silver's 35 never shows for Bronze.
3. **NS-19.** Age 32, Family Funeral Bronze. The Review shows the quote ref and version, 25.00 and "Funeral benefit".
   Submit, and the application and policy premium are 25.00. Requote in another tab, then submit again: 409, and the
   review prices again.
4. **NS-18.** Open CLM-0843's financials. The life limit and most payable are the life's cover (25,000), with a
   "Cover mismatch" line and no negative cap. Its recorded reserve (50,000) and POL-10843's amount are not rewritten;
   both are listed in the reconciliation (CLAIM_RESERVE_ABOVE_PAYABLE, POLICY_LIFE_COVER) for a claims handler to
   adjust the reserve. A new funeral claim on the same policy opens at 25,000.

## Browser check on the updated build (2026-12-14, local demo data)

The ns-06 backend (port 8110) and frontend (port 5200) were run against the embedded demo database.

- **New application, NS-17.** Customer CUS-0903, age 38. The product was switched Term Life → Family Funeral → Term
  Life → Family Funeral, then the plan Silver → Bronze. There was no console error. The price followed each plan:
  Silver BWP 48.25 on RT-00002-v1, then Bronze BWP 24.13 on RT-00001-v1.
- **Review, NS-19.** Quote QTE-000001 v1: cover BWP 25,000, premium BWP 24.13, benefits "Funeral benefit", valid
  until 2027-01-13.
- **Submit.** APP-2049 was created with `quoteRef` QTE-000001, `quoteVersion` 1 and premium 24.13, the same as the
  review.
- **Console.** The only errors were three 500s on the landing page, logged before the backend had finished starting.
