# Interface contracts

Each contracted service is reached by HTTPS with a bearer token. Until that URL is set, nsurely uses the built-in mock and records that it did so.

| Service | Switch | nsurely sends | The service returns |
|---|---|---|---|
| Card, Orange Money, MyZaka, bank transfer | `nsurely.providers.payments.url` | The charge, then a verify call | A token, then PAID, DECLINED or PENDING |
| Email and SMS | `nsurely.otp.sender=LIVE` and `nsurely.providers.messaging.url` | Purpose, destination and the one-time code | HTTP 200 when the message is accepted |
| Email, SMS and WhatsApp messages | `nsurely.providers.messaging.url` and `nsurely.providers.messaging.token` | `messageRef` (the same on every attempt), `channel`, `destination`, `attempt`, `subject` (email), `body` and, when a template rendered it, `templateCode` and `templateVersion`. A portal invitation's body carries its one-time activation link: the provider must not log it | `providerMessageId` when the message is accepted. Acceptance is not delivery: delivery is reported to `/integration/messaging/status` |
| KYC and sanctions | `nsurely.providers.kyc.url` | Customer reference and name | CLEAR or HIT, plus an evidence reference |
| Malware scanning | `nsurely.documents.scanner=LIVE` and `nsurely.providers.malware.url` | File name and content | CLEAN, INFECTED or NOT_SCANNED |
| Corporate ledger | `nsurely.finance.gl=LIVE` and `nsurely.providers.gl.url` | Batch reference and control totals | POSTED or REJECTED, plus the ledger reference |
| Reinsurer bordereau | `nsurely.providers.reinsurer.url` | The signed event | HTTP 200 |
| OCR | `nsurely.documents.ocr=LIVE` and `nsurely.providers.ocr.url` | The document | Text, confidence and method |
| Signing | `nsurely.documents.sign=LIVE` and `nsurely.providers.sign.url` | The document hash and the signer | A provider reference |
| Identity | `nsurely.idp.mode=LIVE` and `nsurely.idp.token-url` | The staff credentials | A signed identity token |
| Monitoring | `nsurely.providers.monitoring.url` | A health snapshot | Accepted, plus a provider reference |

A repeated batch or event uses the same reference, so the provider posts it once. A call that fails stays pending and is sent again. Payment callbacks are accepted only with a valid signature and a fresh timestamp.
