# Interface contracts

Each contracted service is reached by HTTPS with a bearer token. Until that URL is set, Nsure uses the built-in mock and records that it did so.

| Service | Switch | Nsure sends | The service returns |
|---|---|---|---|
| Card, Orange Money, MyZaka, bank transfer | `nsure.providers.payments.url` | The charge, then a verify call | A token, then PAID, DECLINED or PENDING |
| Email and SMS | `nsure.otp.sender=LIVE` and `nsure.providers.messaging.url` | Purpose, destination and the one-time code | HTTP 200 when the message is accepted |
| KYC and sanctions | `nsure.providers.kyc.url` | Customer reference and name | CLEAR or HIT, plus an evidence reference |
| Malware scanning | `nsure.documents.scanner=LIVE` and `nsure.providers.malware.url` | File name and content | CLEAN, INFECTED or NOT_SCANNED |
| Corporate ledger | `nsure.finance.gl=LIVE` and `nsure.providers.gl.url` | Batch reference and control totals | POSTED or REJECTED, plus the ledger reference |
| Reinsurer bordereau | `nsure.providers.reinsurer.url` | The signed event | HTTP 200 |
| OCR | `nsure.documents.ocr=LIVE` and `nsure.providers.ocr.url` | The document | Text, confidence and method |
| Signing | `nsure.documents.sign=LIVE` and `nsure.providers.sign.url` | The document hash and the signer | A provider reference |
| Identity | `nsure.idp.mode=LIVE` and `nsure.idp.token-url` | The staff credentials | A signed identity token |
| Monitoring | `nsure.providers.monitoring.url` | A health snapshot | Accepted, plus a provider reference |

A repeated batch or event uses the same reference, so the provider posts it once. A call that fails stays pending and is sent again. Payment callbacks are accepted only with a valid signature and a fresh timestamp.
