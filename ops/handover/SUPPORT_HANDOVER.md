# Support handover

Signed for the 30 November 2026 baseline by Operations.

## Daily

1. Check `GET /actuator/health` is UP.
2. Check Integration for a backlog older than 15 minutes and for dead letters.
3. Check Finance for an open period, unposted events and journals waiting for a second person.
4. Check the work queue for approvals that have aged past their due date.

## Month end

Close the accounting period from Finance only after the trial balance is reviewed. A reopen needs its own approval. Export the general-ledger batch and confirm the corporate ledger accepted it.

## When something fails

| What failed | What to do |
|---|---|
| The application will not start | Redeploy the previous build. See `ops/release/ROLLBACK_RUNBOOK.md`. |
| The database is lost | Restore the latest backup. See `ops/recovery/RECOVERY_RUNBOOK.md`. |
| A payment is unknown | Leave it unconfirmed. The sweep asks the provider again before anyone resubmits it. |
| A provider is down | Leave the interface off. Deliveries wait and retry. Nothing already committed is sent twice. |

## Who to call

Integration owns provider failures. Finance owns journals, periods and the general ledger. Compliance owns screening referrals. The product owner owns a change to the signed baseline.
