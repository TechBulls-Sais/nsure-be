# Nsure Life — Release, Go-Live and Rollback Checklist (NS-REL-001)

A release is one combination of **code** (the backend JAR and frontend build), **database** (the Liquibase changesets)
and **configuration** (config releases, product versions, operational controls). `GET /api/admin/release-manifest`
(READ_CONFIG) returns all three as one HMAC-signed document — including the approved message and document templates
and wordings, the provider interface contracts (data contract and connection mode per interface) and the feature
flags with their product and role scope. Take it before and after each step below and file it with
the change record.

Set `nsure.release.signing-key` (or `NSURE_RELEASE_SIGNING_KEY`) per environment. The manifest reports
`signedWithDemoKey: true` until you do. Set `NSURE_RELEASE_COMMIT` to the git commit being deployed and
`nsure.release.rollback-to` to the previous release's version.

## 1. Before promotion (test → UAT → production)

- [ ] CI green on the commit: build and tests (`ci-cd.yml`), CodeQL and dependency review (`security.yml`), SBOM kept.
- [ ] `docs/TRACE_MATRIX.md` regenerated from the CI test results (the CI job does it and keeps it as the
      `trace-matrix` artifact). Every requirement in scope has a PASS result, no open defect and its sign-offs
      (`docs/signoffs.json`).
- [ ] Backward compatibility with in-force product versions passed (`OpsGapClosureApiTest`
      `everyInForceProductVersionStillPricesAndReadsWithThisRelease`, part of the build): every approved version of
      every product with in-force policies still prices, and every in-force policy's terms still read.
- [ ] Feature flags reviewed (Configuration → Feature flags): what is on for which products and roles is what the
      release notes say; the manifest's `configuration.featureFlags` matches UAT.
- [ ] Accessibility: the frontend CI ran the axe checks (public screens on every PR; workspace with the backend).
- [ ] Configuration packages exported from UAT, signed and checksummed (`/configuration` releases, product packages).
- [ ] Database changes are additive (new tables and columns only) or come with a written down-migration and data plan.
- [ ] Backup taken and the restore drill passed within the last 30 days (`ops/recovery/nsure-restore-drill.sh`,
      RPO/RTO measured, queues and configuration reconciled).
- [ ] Release manifest from UAT saved as the target state.

## 2. Go-live gates (all must hold)

- [ ] Insurer decisions D01–D18 that the release depends on are signed. Their demo defaults are replaced.
- [ ] Real provider adapters configured for every interface the release uses (no `SIMULATED` row in the interface catalogue for production).
- [ ] Document encryption keys set (`NSURE_DOCUMENT_KEYS`, `NSURE_DOCUMENT_ACTIVE_KEY`). `GET /ops/documents/encryption` shows `encrypting: true`.
- [ ] Insurer staff roles assigned (D06), including privacy, fraud and migration codes. No shared accounts.
- [ ] Health and metrics monitored (`/api/actuator/health`, `/api/actuator/metrics`). Alert owners named.
- [ ] Scheduled jobs dashboard (Integration → Scheduled jobs) shows every job with an owner and no failures, the
      daily chain in order, nothing unposted from before the cut-off and no approval left from the old release.
- [ ] Alert rules (same page) have the insurer's thresholds, owner teams and escalation; BACKUP_STALE switched on once
      binlog shipping runs; the staff alerts reach the on-call paging tool.
- [ ] Synthetic journey probe scheduled from outside the network (`ops/monitoring/synthetic-probe.mjs`).

## 3. Deployment

1. Announce the window. Switch new business off with an operational control if the release touches issue or billing.
2. Take a backup (`ops/recovery/nsure-backup.sh`) and save the release manifest (the "before" state).
3. Deploy the backend JAR. Liquibase applies the changesets at start-up. Then deploy the frontend build.
4. Save the release manifest again (the "after" state). Compare it with the UAT target: code version, changeset count and last ID, config releases and product versions must match.
5. Smoke test: sign in, open a policy, run a quote, view the job dashboard, open the integration monitor.
6. Switch operational controls back on. Note the time in the change record.

## 4. Rollback

| Situation | Rollback |
|---|---|
| Code fault, schema unchanged | Redeploy the previous JAR and frontend build (the manifest's `rollbackTo`). |
| Code fault, additive schema change | Redeploy the previous JAR. The extra tables and columns are ignored by the older code. |
| Data damaged | Stop the backend and restore the pre-deployment backup (`RECOVERY_RUNBOOK.md` §3), then redeploy the previous JAR. |
| Configuration fault | Roll the config release back (`/configuration` rollback creates a new draft; issued contracts keep their pinned versions). |

Rehearse the rollback in UAT before the first production release and after any release with schema changes. Record
the rehearsal's before and after manifests. The step-by-step procedure, the database compatibility rule that makes a
JAR rollback safe, and the rehearsal record are in `ops/ROLLBACK.md`; the frontend's is in Nsure-fe `README.md`
"Releases and rollback".

## 5. Support handover

- Runbooks: `ops/recovery/RECOVERY_RUNBOOK.md`, this checklist, the interface catalogue's runbook column.
- Owners: job owners (`nsure.jobs.owners`), interface system and exception owners (`int_interface`), alert recipients.
- Evidence: release manifests, CI run links, the trace matrix with sign-offs, the restore-test log.
