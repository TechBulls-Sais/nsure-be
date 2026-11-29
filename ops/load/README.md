# Load, soak and journey monitoring (NS-NFR-001, NS-NFR-002, NS-NFR-004)

Two dependency-free Node scripts (Node 18+), sharing `nsure-client.mjs`:

| Script | Requirement | What it does |
|---|---|---|
| `ops/load/nsure-load.mjs` | NS-NFR-002 p95 ≤ 3 s at agreed load; NS-NFR-004 load/soak | Virtual users run weighted journeys from `workload.json`; per-step and per-minute p50/p95/p99, error rate, throughput, JVM heap; exits 1 when the thresholds are broken |
| `ops/monitoring/synthetic-probe.mjs` | NS-NFR-001 99.9 % availability with journey monitoring | Runs the user journeys once end to end (public config, health, staff sign-in with code, overview, search, quote, customer portal); appends results to a monthly JSONL file; `--report` gives availability per journey |

## Workload (`workload.json`)

| Journey | Weight | Calls | Users |
|---|---|---|---|
| staff.overview | 20 | `/me`, `/me/alerts`, `/ops/queue` | every staff role |
| staff.customer-search | 20 | `/portfolio/customers`, `/portfolio/policies` | admin, support, compliance |
| staff.claims | 15 | `/portfolio/claims` | admin, assessor, support, compliance |
| staff.quote | 15 | `POST /portfolio/calculation-test` | admin, compliance |
| staff.reports | 5 | `/reports/management` | admin, compliance |
| customer.portal | 25 | `/portfolio/shop`, `/me/features` | customer |
| background | every 600 s | `POST /collections/billing-run?async=true` (202, runs in the background) | admin |

Profiles: **smoke** (4 VUs, 30 s; checks the harness), **peak** (60 VUs, 15 min, 1–4 s think time ≈ 20–30 requests/s)
and **soak** (25 VUs, 4 h; p95 per minute must not drift and the heap must settle). The volumes are assumptions until
the insurer agrees its peak concurrency and daily volumes; change the profiles, not the script.

```sh
node ops/load/nsure-load.mjs --base http://127.0.0.1:8091 --profile smoke
node ops/load/nsure-load.mjs --base https://uat.example/api --profile peak --out peak-$(date +%F).json
node ops/load/nsure-load.mjs --base https://uat.example/api --profile soak --out soak-$(date +%F).json
```

**Test installation settings.** The API protects itself, so a load test must run on an installation set up for it:
`nsure.rate-limit.requests-per-minute` (default 600 per user) and `nsure.rate-limit.sign-in-code-per-15-minutes`
(default 30) must be raised, or the workload given more users, otherwise the run measures the rate limiter (HTTP 429)
instead of the system. Staff sign-in needs the one-time code: a dev/demo backend returns it; elsewhere set
`NSURE_ONE_TIME_CODE` or use load accounts with a code delivery the harness can read.

## Results recorded so far

| Date | Where | Profile | Result |
|---|---|---|---|
| 2026-11-29 | Developer laptop, backend on H2 in memory, demo data, 4 shared CPUs | smoke, 4 VUs, 30 s | 326 requests, 10.6/s, 0 errors, p50 5 ms, p95 14 ms, p99 23 ms — `results/2026-11-29-local-h2-smoke-4vu-30s.json` |
| 2026-11-29 | Same | 20 VUs, 60 s | 3,495 requests, 57.5/s, p95 18 ms, **519 × HTTP 429** from the per-user budget (7 demo users at 600/min each): shows the limiter works and why a load installation needs the settings above — `results/2026-11-29-local-h2-20vu-60s.json` |

These are harness checks, **not** capacity evidence: H2 in memory, a handful of demo rows and one laptop say nothing
about MySQL with production volumes. NS-NFR-002/004 are proven only by the peak and soak profiles on a
production-sized environment (MySQL, the production JVM settings, the insurer's data volumes), with the reports kept
here and in the release checklist.

## Journey probe

```sh
node ops/monitoring/synthetic-probe.mjs --base https://nsure.example/api --out-dir /var/lib/nsure/probe --quiet
node ops/monitoring/synthetic-probe.mjs --report --out-dir /var/lib/nsure/probe
```

Schedule it every 1–5 minutes from outside the installation's network. Availability per journey = successful runs /
runs over the month; 99.9 % allows about 43 minutes of failed probes a month. A failed run exits 1, so the scheduler
(or the monitoring agent) alerts on it. The probe uses `NSURE_PROBE_STAFF` (read-only staff, default the demo
`compliance`) and `NSURE_PROBE_CUSTOMER` (default the demo `customer`); on a real installation create dedicated probe
accounts. A local run on 2026-11-29 passed all seven journeys. The 99.9 % target itself can only be shown by months of
probe results from production.
