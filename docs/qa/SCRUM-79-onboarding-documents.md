# SCRUM-79: onboarding documents of agents and brokers

Demo/QA scope. Every control below is enforced on the server; the screens only show and offer what the server allows.

## What it does

- **Documents tab** on each agent and broker (Distribution → Intermediaries → select a row), and **My onboarding
  documents** in the agent and broker portal.
- **Apart from other evidence**: rows are in `dist_onboarding_document`, files under `intermediaries/`. They never
  appear in the customer document register, KYC or application evidence.
- **Details**: type, issuer, reference, issue date and expiry date. Agents and brokers are offered different types.
  `OnboardingDocumentTypes` says which need a reference or an expiry date.
- **Validation**: PDF, JPG or PNG, told by the first bytes, which must match the name; at most 10 MB; not empty.
- **Quarantine**: every upload enters the shared upload quarantine (owner kind `INTERMEDIARY`). A scanner verdict
  decides at once. Without one, a holder of `RELEASE_DOCUMENT` and `READ_DISTRIBUTION` who is not the uploader decides.
- **Versions**: a replacement is version n+1 and needs a reason. The earlier version stays current until the new one is
  released, then is superseded. File, SHA-256, uploader and times are kept for every version.

## Access

| Action | Who |
|---|---|
| List | `READ_DISTRIBUTION`; a partner login for its own intermediary only |
| Upload, replace | `MANAGE_DISTRIBUTION`; a partner login for its own |
| Open a released version | as for listing; identity and financial types also need `MANAGE_DISTRIBUTION` or `RELEASE_DOCUMENT` |
| Show a full reference | `MANAGE_DISTRIBUTION`, audited each time |

A partner's intermediary comes from its login's link, never from the request. Another account's document answers 404.
References are masked in lists, and runs of six or more digits in file names are masked before the name is stored.
Every opening is in the access log and the evidence chain, which hold no references.

## Approval

`OnboardingDocuments.requireUsableForApproval(intermediaryRef, documentIds)` refuses a version that is quarantined,
rejected, superseded, expired, altered in storage or another intermediary's. No onboarding approval exists yet:
SCRUM-81 must call this for the versions a submitted revision rests on, and SCRUM-82 for activation.

## Good to know

- A scanner stand-in is on by default: `MOCK`, or `LIVE` in the local `embedded` profile. A file it finds nothing in
  is released at once and labelled as scanned. Set the environment variable `NSURELY_DOCUMENTS_SCANNER=NONE` to hold
  every upload for a person. (`NSURELY_DOCUMENT_SCANNER` has no effect in the `embedded` profile, which sets the value
  itself.)
- The seeded roles give both reviewer permissions only to Super Admin.

## Evidence

- `OnboardingDocumentApiTest`: quarantine, approval refusal, replacements, invalid files and details, cross-account
  access, masking, tampering and expiry, for agents and brokers.
- `OnboardingDocumentScannerApiTest`: the same uploads with a scanner configured.
- Frontend `tests/documentRules.test.mjs`.
