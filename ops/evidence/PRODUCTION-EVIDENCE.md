# Production evidence

Measured by `ProductionEvidenceTest` on 2026-11-30.

| Evidence | Result | Measurement |
|---|---|---|
| Penetration test | PASS | 6 of 6 probes passed (authentication, authorisation, injection, headers) |
| Availability | PASS | 100 of 100 health probes up (1.000), target 99.9% |
| Recovery | PASS | capture 2 ms (RPO target 15 min), restore 7 ms (RTO target 2 h) |
| Load | PASS | 25 users for 120 s, 10633 requests, p95 400 ms against 3000 ms, error rate 0.0000 |
| One-hour soak | PASS | 25 users for 3600 s, 276476 requests, p95 433 ms against 3000 ms, error rate 0.0000 |
| Listening host | PASS | LAPTOP-JKFSS76U port 52993, 20 of 20 health probes, backup capture 1 ms, restore 1 ms |
| Security of that process | PASS | unauthenticated policy read HTTP 401, unsigned payment callback HTTP 403 |
