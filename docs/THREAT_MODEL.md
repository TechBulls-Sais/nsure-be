# Nsure Life — Threat Model (STRIDE) — NS-SH11-007, NS-NFR-005

| | |
|---|---|
| Scope | One insurer installation: nsure-be (Spring Boot API), Nsure-fe (staff workspace, customer portal, partner portal), MySQL, document store, backups, provider interfaces |
| Method | STRIDE per trust boundary and data flow; each threat names its mitigation in code and the residual risk |
| Last reviewed | 2026-11-29 |
| Review cadence | Every release that adds an endpoint, interface, role or data store, and at least yearly (the CI gate in `.github/workflows/security.yml` fails when this date is older than 365 days) |
| Owner | Security Office (insurer) with the Nsure engineering lead |
| Independent test | **External penetration test: not yet performed.** It needs a third party engaged by the insurer (see §6); this document scopes it |

## 1. System and trust boundaries

```
 Internet ──TLS──> nginx ──> nsure-be (API, :8091) ──JDBC/TLS──> MySQL
   │  browsers: staff workspace, customer portal,      │──> document store (files, AES-GCM sealed)
   │  partner portal (agent / employer / lender)       │──> outbox ──> provider interfaces (simulated today)
   │                                                   │<── signed callbacks: payments, messaging (HMAC)
   └─ providers (bank, wallet, messaging) ─────────────┘    scheduled jobs, backups (ops/recovery)
```

| # | Boundary | Crossing it |
|---|---|---|
| B1 | Browser ↔ API | Session token (Bearer) after password + one-time code for staff/partners; customer password session |
| B2 | Provider ↔ API | `POST /integration/callbacks/payments`, `/integration/messaging/*`: public, HMAC-signed, replay window |
| B3 | API ↔ database | One installation, one database (InstallationGuard binds the database to the insurer) |
| B4 | API ↔ document store | Files sealed with the active key; SHA-256 recorded; single-use access links |
| B5 | API ↔ outbound interfaces | Outbox deliveries; `OutboundHttp` bounded timeouts, retries, circuit breaker |
| B6 | Host ↔ backups | Dumps, binlogs, document tarballs; optional GPG; SHA-256 sets |
| B7 | Administrator ↔ system | Super Admin, emergency (break-glass) access, configuration releases, exit export |

## 2. STRIDE by element

### Spoofing
| Threat | Mitigation in place | Residual |
|---|---|---|
| Stolen staff password used from anywhere | Second factor for every desk/partner role (`SecondFactorRequiredFilter`, `OneTimeCodes`); Basic auth refused outside `/auth/session` | No real SMS/e-mail code provider ships; `prod` cannot sign staff in until one exists (by design). Insurer SSO/IdP not integrated |
| Credential stuffing on sign-in | `RateLimitFilter` (sign-in, code, sign-up per 15 min), account lock on the published demo password (migration 079) | Per-IP limits only; no device fingerprinting |
| Forged provider callback (payment confirmed, message received) | HMAC-SHA256 over timestamp+body, replay window 300 s (`PaymentCallbacks`, `MessagingWebhooks`); unsigned or wrong signature changes nothing | Shared secret per installation; rotate under change control |
| Unverified sender of an inbound message gets policy data | TRIAGE + identity-verification task (AT-SH09B-03); attachments held in quarantine as INBOUND until verified (NS-SH09B-006) | Depends on staff following the verification methods |

### Tampering
| Threat | Mitigation | Residual |
|---|---|---|
| Altered payment/payout details | Payee verified by a second person; tamper events raise security events; maker-checker on payouts | — |
| Edited audit trail | Hash-chained `audit_evidence` (`EvidenceChain`), chain check endpoint; application never updates/deletes evidence | DBA with direct SQL can still rewrite; chain check detects, does not prevent. Ship evidence to WORM storage (insurer infra) |
| Malicious upload (malware, polyglot) | Content sniffing (PDF/JPG/PNG by magic bytes), 10 MB, quarantine, four-eyes release, never served before release; inbound email/WhatsApp attachments take the same path (`DocumentIntake.read(bytes, name)`) | **No real malware scanner** (only the simulated EICAR check); `UploadScanner` hook for one |
| Changed configuration or feature flags in production | Configuration releases maker-checker; feature-flag changes need MANAGE_CONFIG + reason, audit evidence; release manifest HMAC-signed with flags, templates and provider contracts | Signing key must be managed (KMS not integrated) |
| Migration loading bad financial data | Staged batches, row validation, control totals (declared vs extract vs loaded), second-person commit, CONTROL_BREAK blocks commit | Legacy extract correctness is the insurer's |

### Repudiation
| Threat | Mitigation | Residual |
|---|---|---|
| "I did not approve that" | Every decision and approval in the evidence chain with actor, roles, channel, before/after state; maker ≠ checker enforced | Shared accounts would defeat it: one person per login is an operating rule |
| Job reruns and overrides without trace | Manual job runs need a reason; dependency overrides recorded on the run and in the evidence | — |

### Information disclosure
| Threat | Mitigation | Residual |
|---|---|---|
| Broken object-level access (IDOR) | Every endpoint has one rule (`ApiAccessRules`, `EndpointCoverageTest`); services check ownership by `customer_ref`; portal partners scoped by `portal_account`; same 404 for "not yours" and "missing" on documents | Pen test must probe object access on every portal route (§6) |
| Health evidence seen by the wrong role | Sensitivity classification; medical evidence restricted to underwriters/assessors; employer cannot open member medical documents (AT-GL03-03) | — |
| Data leaving through exports | Report exports logged, masking without READ_CUSTOMER, `reports.export` flag can restrict by role; exit export only EXPORT_INSURER_DATA (Super Admin), reason, register, evidence; no passwords or secrets in it | An exit export is the whole book: protect the ZIP (encrypt at rest, controlled transfer) |
| Documents at rest | AES-GCM sealing with key ids, re-encryption job; backups optionally GPG-encrypted | Keys in configuration, not a managed KMS/HSM (insurer infra) |
| Errors leaking internals | `server.error.include-message: never`; structured `ApiError` with correlation id only | — |

### Denial of service
| Threat | Mitigation | Residual |
|---|---|---|
| Request floods by a signed-in user | `RequestBudgetFilter` per-user read/write budgets with 429 + Retry-After | No WAF/CDN in front (insurer infra) |
| Hanging provider ties up workers | `OutboundHttp`: connect 3 s, request 10 s, ≤ 3 attempts, circuit breaker per interface; outbox retries with backoff and dead-letters | — |
| Batch job crash leaves half-done work | Chunked, checkpointed billing run; idempotent instalments; job locks with stale take-over; failed runs alerted | Other jobs run in one transaction (all-or-nothing) |
| Large uploads | 10 MB limit, multipart limits, oversized base64 attachments refused before decoding | — |

### Elevation of privilege
| Threat | Mitigation | Residual |
|---|---|---|
| Administrator grants themselves more | Deny by default; nobody grants a code they lack; user/role changes maker-checker for everyone; break-glass codes held by no role; emergency access time-boxed, alerted, reviewed by someone else | Two colluding administrators |
| Customer role armed with staff permissions | Protected roles cannot hold permissions; a role held by a customer-linked user cannot be armed (A-19) | — |
| Feature hidden in UI but callable | Flags enforced in the backend (`FeatureFlags.require`), UI only hides | — |

## 3. Data flows reviewed in this round

| Flow | New control |
|---|---|
| Inbound Email/WhatsApp attachments | Validation + quarantine; INBOUND owner until sender verified; refused attachments recorded with reason |
| Operational alerts | Rules with owner and escalation; staff alerts only to permission holders; acknowledgement audited |
| Exit export | Permission, reason, register, SHA-256 manifest, reconciliation; no credentials exported |
| Backup status files | Read from a configured directory only, JSON validated, unknown files renamed `.rejected` |

## 4. Abuse cases to test (feed the pen test)

1. Read another customer's policy, claim, document or case by changing ids in portal and partner portal routes.
2. Replay or forge a payment callback; vary the timestamp, body and signature encoding.
3. Upload a polyglot (valid PDF header with active content), an oversized base64 attachment, a zip bomb inside a PDF.
4. Approve your own change through any maker-checker path (users, roles, journals, payouts, migration commit).
5. Escape the per-user budget with many sessions; exhaust sign-in codes for another user.
6. Use a feature switched off for your role/product directly through the API.
7. Inject through report filters, search boxes and census files (SQL, CSV formula injection in exports).

## 5. Security testing in the pipeline

| Gate | Where | Status |
|---|---|---|
| SAST (CodeQL) | `.github/workflows/security.yml` | In place |
| SBOM (CycloneDX) | same | In place |
| Dependency updates | `.github/dependabot.yml` | In place |
| RBAC coverage (every endpoint has one rule; codes seeded) | `EndpointCoverageTest`, `RbacMatrixTest` in the build | In place |
| Threat model freshness | `security.yml` job *Threat model and pen test gate*: fails when this file is missing or older than 365 days | In place |
| External penetration test | Same job: reads `docs/pentest/LATEST.md`; until a report reference exists it warns (placeholder) | **Placeholder — needs a third party** |

## 6. External penetration test (placeholder)

Not performed. Before go-live the insurer engages an accredited tester for: the API (authenticated as each role and
as each partner type), the three web apps, the provider callback endpoints, the upload paths, and the host (nginx,
TLS, MySQL exposure, backup storage). Scope §4 above. When the report is received, record it in
`docs/pentest/LATEST.md` (date, tester, scope, report reference, open findings with owners) — the CI gate then passes
and fails again once the report is older than a year or has open critical findings marked `OPEN-CRITICAL`.
