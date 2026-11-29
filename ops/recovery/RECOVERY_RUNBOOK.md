# Nsure Life — Backup and Recovery Runbook (NS-NFR-003)

Targets from the specification: **RPO 15 minutes, RTO 2 hours**. These are targets. They count as met only once a
restore test on the production host has measured them (section 5). This runbook and its scripts are the mechanism;
the insurer's hosting team owns the schedule, the off-site copy and the evidence.

## 1. What is backed up

| Item | Where | How |
|---|---|---|
| Database (all business, finance, audit and configuration data) | MySQL database in `NSURE_DB_URL` | `mysqldump --single-transaction`, gzip, SHA-256 |
| Binary log position | `binlog-position.txt` in each set | Recorded with the dump, for point-in-time recovery |
| Documents (schedules, claim and identity uploads) | `NSURE_DOCUMENTS_DIR` | tar.gz, SHA-256 |
| Configuration and secrets | `/etc/nsure/nsure.env` | **Not** in the set: kept in the insurer's secret store |

Each set lives in `/var/backups/nsure/<db>-<UTC timestamp>/` with `manifest.txt` (row counts of the control tables) and
`SHA256SUMS`. If `NSURE_BACKUP_GPG_RECIPIENT` is set, each file is encrypted to that public key (NS-SH11-004).

## 2. Schedule (meets the 15-minute RPO)

1. **Full set nightly**: `nsure-backup.sh` from root's crontab, e.g. `15 1 * * * /opt/nsure/ops/recovery/nsure-backup.sh`.
2. **Binary logs every 5 minutes**: enable `log_bin` and `binlog_expire_logs_seconds=604800` in
   `/etc/my.cnf.d/nsure.cnf`, then install `nsure-binlog-ship.sh` with its systemd timer
   (`cp nsure-binlog-ship.{service,timer} /etc/systemd/system/ && systemctl enable --now nsure-binlog-ship.timer`) or
   cron (`*/5 * * * *`). Each run flushes the binlog, copies every closed binlog with its SHA-256 into
   `NSURE_BINLOG_ARCHIVE` (and `NSURE_BINLOG_REMOTE` by rsync, if set). This is what bounds data loss to 15 minutes;
   the nightly dump alone bounds it to 24 hours.
3. **Off-site copy**: sync `/var/backups/nsure` and the binlog copies to storage outside the host every hour.
4. Retention on the host: `NSURE_BACKUP_KEEP_DAYS` (default 35). Off-site retention follows the insurer's policy.

Every backup, binlog shipment and restore drill writes a status file into `NSURE_BACKUP_STATUS_DIR` (the backend's
`nsure.ops.backup-status-dir`). The backend reads them every 5 minutes (Integration → Scheduled jobs → Backups) and
raises the **BACKUP_FAILED** alert on a failed run and **BACKUP_STALE** when no binlog shipment succeeded for 30
minutes (switch that rule on once shipping is installed), to the owning team, escalating if nobody acknowledges it
(NS-NFR-007).

## 3. Restore (RTO 2 hours)

1. Declare the incident and name the restore owner. Stop the backend: `systemctl stop nsure-be`.
2. Pick the set: the latest one before the incident (`ls -1dt /var/backups/nsure`).
3. Restore: `NSURE_RESTORE_OVERWRITE=yes nsure-restore.sh <set> nsure /opt/nsure/data/documents`.
   The script checks the checksums first and refuses a damaged set.
4. Point-in-time recovery (to within 15 minutes): replay the binlogs from the position in `binlog-position.txt`:
   `mysqlbinlog --start-position=<pos> <binlog files…> | mysql nsure`, stopping at the last good time with `--stop-datetime`.
5. Start the backend: `systemctl start nsure-be`. Liquibase checks the schema, and `InstallationGuard` checks that the
   database belongs to this insurer.
6. Check: `curl -k https://<host>/api/actuator/health` is UP, then sign in. Then compare the counts with the set's
   `manifest.txt`. Finance checks open period, unposted events and GL batches (Finance → Period close).
7. Replay held integrations: the outbox redelivers anything not yet delivered. Payment and payout `UNKNOWN` outcomes
   are re-queried before resubmission (NS-SH12-004).

## 4. Partial failures

| Failure | Action |
|---|---|
| Document store lost, database fine | `tar -C /opt/nsure/data -xzf documents.tar.gz`. Document seals (SHA-256) show any file that does not match its record. |
| One table corrupted | Restore the set into a scratch database (`nsure-restore.sh <set> nsure_scratch`) and copy the rows back under change control. |
| Backup set damaged | `nsure-restore.sh` refuses it on checksum. Use the previous set plus binlogs. |

## 5. Restore test (evidence)

Run `nsure-restore-test.sh` at least monthly and after every database upgrade. It restores the latest set into a
scratch database, compares row counts with the manifest, checks the schema changelog and audit evidence tables, prints
`restore_seconds`, and drops the scratch database. Record each run:

| Date | Set | restore_seconds | Result | Run by | Reviewed by |
|---|---|---|---|---|---|
| | | | | | |

The RTO target is met when restore + point-in-time replay + checks (section 3) complete within 7,200 seconds in a
rehearsal on production-sized data.

## 6. Restore drill (RPO/RTO evidence, queues and configuration)

`nsure-restore-drill.sh [backup-root] [binlog-archive] [stop-datetime]` runs the whole recovery into a scratch
database and measures it: restore of the latest set, replay of the shipped binlogs from the set's recorded position
(optionally to a point in time), then reconciliation — control-table counts against the manifest; the queues a
recovery must clear (undelivered and dead-lettered outbox deliveries, payment and payout outcomes UNKNOWN, uploads in
quarantine, job locks left by a run that died, job checkpoints a restart resumes from); and the configuration (feature
flags, alert rules, job chain, operational controls, interfaces, role grants, product versions, templates,
configuration releases) by checksum against the live installation. It prints `rpo_seconds` and `rto_seconds`, fails
when either target is missed, writes a report to `NSURE_DRILL_REPORT_DIR` and a RESTORE_DRILL status for the alerts.

After a real recovery, work the queues it listed: the outbox redelivers pending deliveries by itself; replay
dead letters with a reason (Integration → Dead letters); re-query UNKNOWN payments before resubmitting; stale job
locks are taken over after `nsure.jobs.stale-lock-minutes`; a checkpointed job resumes after its checkpoint when it is
run again (Integration → Scheduled jobs → Run now).

**What is and is not proven.** The scripts are tested for syntax and their status reports against the backend's
ingest; the targets themselves can only be proven on the production host (or a production-sized copy) with MySQL,
binlog shipping and the off-site copy in place. Until a drill there has passed, RPO 15 min / RTO 2 h are targets,
not evidence. Record each drill:

| Date | Set | rpo_seconds | rto_seconds | Queues found | Config differences | Result | Run by | Reviewed by |
|---|---|---|---|---|---|---|---|---|
| | | | | | | | | |
