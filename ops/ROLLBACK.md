# Nsure Life — Rollback procedure (NS-NFR-008, NS-REL-001)

A release is code (backend JAR, frontend build) + database (Liquibase changesets) + configuration (config releases,
product versions, operational controls, feature flags). Each is rolled back on its own path; the signed release
manifest (`GET /api/admin/release-manifest`) taken before and after is the evidence of where you started and ended.

## Why a JAR rollback is safe: expand, then contract

Liquibase migrations only move forward. Every release follows **expand/contract**:

1. *Expand* (release N): add tables, nullable columns, new codes and seed rows. Code N+1 may use them; code N ignores
   them. No column is renamed, re-typed or dropped, no NOT NULL column is added without a default.
2. *Contract* (release N+2 at the earliest): remove what no supported release reads, once N is no longer a rollback
   target.

So the previous JAR always runs on the newer schema. `EndpointCoverageTest`, `RbacMatrixTest` and the full test suite
run every changeset on a fresh database in CI; `OpsGapClosureApiTest.everyInForceProductVersionStillPricesAndReadsWithThisRelease`
checks that every in-force product version still prices and every in-force policy's terms still read.

## Procedure

| Step | Backend | Frontend | Configuration |
|---|---|---|---|
| 1. Decide | Incident owner decides to roll back; note the time and the reason in the change record | | |
| 2. Freeze | Switch new business off with an operational control if issue or billing is affected | | Feature flags: switch the faulty feature off first — often enough on its own |
| 3. Evidence | Save the release manifest ("before rollback") | | |
| 4. Roll back | Deploy the previous JAR (`rollbackTo` in the manifest; CI keeps `nsure-be-jar` 7 days, or re-run CI/CD on the previous tag). Do **not** run a down-migration | Re-run the frontend CI/CD workflow on the paired commit | Roll the config release back (Configuration → Releases: rollback creates a new draft → approve → activate); issued policies keep their pinned versions |
| 5. Data | Only if data is damaged: stop the backend, restore the pre-deployment backup and replay binlogs to just before the release (`ops/recovery/RECOVERY_RUNBOOK.md` §3) | | |
| 6. Verify | Manifest "after rollback" shows the previous code version; changeset count unchanged (expected); jobs dashboard green; synthetic probe passes | Sign in, open a policy | Manifest configuration matches the previous UAT target |
| 7. Close | Switch controls back on, record times, keep both manifests | | |

Target: steps 2–6 within 30 minutes for a code rollback; a data restore follows the 2-hour RTO.

## Rehearsal record

Rehearse in UAT before the first production release and after any release with schema changes.

| Date | From → to | Steps timed | Manifests kept | Result | Run by | Reviewed by |
|---|---|---|---|---|---|---|
| | | | | | | |

Not yet rehearsed: a rehearsal needs the UAT environment with the deployment pipeline (insurer infrastructure).
