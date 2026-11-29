#!/usr/bin/env bash
# NS-NFR-003 restore drill: the full recovery as it would run in an incident, measured, into a scratch database.
#
#   nsure-restore-drill.sh [backup-root] [binlog-archive] [stop-datetime]
#     backup-root     default /var/backups/nsure                (sets from nsure-backup.sh)
#     binlog-archive  default /var/backups/nsure/binlogs        (from nsure-binlog-ship.sh)
#     stop-datetime   optional 'YYYY-MM-DD HH:MM:SS' (UTC) to recover to a point in time; default: everything shipped
#
# Steps, each timed:
#   1. restore the latest full set into a scratch database (nsure-restore.sh: checksums first);
#   2. replay the shipped binlogs from the set's recorded position (binlog-position.txt) up to the stop time;
#   3. reconcile: control-table row counts against the set's manifest (rows can only grow after the dump), the
#      queues a recovery must deal with (undelivered and dead-lettered outbox deliveries, payment and payout outcomes
#      UNKNOWN, uploads waiting in quarantine, job locks left by a run that died, job checkpoints a restart resumes
#      from), and the configuration (feature flags, alert rules, job chain, operational controls, interfaces, role
#      grants, approved product versions and templates, active configuration releases) by checksum against the live
#      installation;
#   4. measure RPO (drill start minus the last replayed transaction) and RTO (restore + replay + checks), compare with
#      the targets (RPO 900 s, RTO 7200 s), write a report and a RESTORE_DRILL status for the backend's alerting.
# The scratch database is dropped at the end. Exit 0 = drill passed (targets met, reconciliation clean).
#
# This proves the targets only when run on the production host (or a production-sized copy) with real binlog
# shipping in place: run it monthly and after each database upgrade, and keep the reports (RECOVERY_RUNBOOK.md §5).
set -euo pipefail

BACKUP_ROOT="${1:-/var/backups/nsure}"
ARCHIVE="${2:-${NSURE_BINLOG_ARCHIVE:-/var/backups/nsure/binlogs}}"
STOP_AT="${3:-}"
HERE="$(cd "$(dirname "$0")" && pwd)"
ENV_FILE="${NSURE_ENV_FILE:-/etc/nsure/nsure.env}"
if [[ -r "$ENV_FILE" ]]; then
  set -a; . "$ENV_FILE"; set +a
fi
DB_URL="${NSURE_DB_URL:-jdbc:mysql://127.0.0.1:3306/nsure}"
DB_HOST="$(sed -E 's#^jdbc:mysql://([^:/]+).*#\1#' <<<"$DB_URL")"
DB_PORT="$(sed -nE 's#^jdbc:mysql://[^:/]+:([0-9]+).*#\1#p' <<<"$DB_URL")"; DB_PORT="${DB_PORT:-3306}"
LIVE_DB="$(sed -E 's#^jdbc:mysql://[^/]+/([^?]+).*#\1#' <<<"$DB_URL")"
ADMIN_USER="${NSURE_RESTORE_DB_USER:-root}"
export MYSQL_PWD="${NSURE_RESTORE_DB_PASSWORD:-}"
STATUS_DIR="${NSURE_BACKUP_STATUS_DIR:-/opt/nsure/data/backup-status}"
REPORT_DIR="${NSURE_DRILL_REPORT_DIR:-/var/backups/nsure/drills}"
RPO_TARGET="${NSURE_RPO_SECONDS:-900}"
RTO_TARGET="${NSURE_RTO_SECONDS:-7200}"
SCRATCH="nsure_drill_$(date -u +%Y%m%d%H%M%S)"
RUN_REF="DRILL-$(date -u +%Y%m%dT%H%M%SZ)"
DRILL_START=$(date -u +%s)
STARTED="$(date -u +%FT%TZ)"
umask 077
mkdir -p "$STATUS_DIR" "$REPORT_DIR"
REPORT="$REPORT_DIR/$RUN_REF.txt"
FAIL=0

say() { echo "$*" | tee -a "$REPORT"; }
mysqlc() { mysql --host="$DB_HOST" --port="$DB_PORT" --user="$ADMIN_USER" "$@"; }
status() { # status detail
  local tmp; tmp="$(mktemp "$STATUS_DIR/.tmp.XXXXXX")"
  printf '{"runRef":"%s","kind":"RESTORE_DRILL","status":"%s","startedAt":"%s","finishedAt":"%s","detail":"%s"}\n' \
    "$RUN_REF" "$1" "$STARTED" "$(date -u +%FT%TZ)" "$(sed 's/["\\]/ /g' <<<"$2" | tr -d '\n' | cut -c1-900)" > "$tmp"
  mv "$tmp" "$STATUS_DIR/$RUN_REF.json"
}
cleanup() { mysqlc -e "DROP DATABASE IF EXISTS \`$SCRATCH\`" >/dev/null 2>&1 || true; }
trap cleanup EXIT
trap 'status FAILED "drill aborted on line $LINENO"; exit 1' ERR

say "Nsure restore drill $RUN_REF on $(hostname) at $STARTED"
LATEST="$(ls -1dt "$BACKUP_ROOT"/*-20* 2>/dev/null | head -1)"
[[ -n "$LATEST" ]] || { status FAILED "no backup sets under $BACKUP_ROOT"; exit 2; }
say "set: $LATEST"

# ── 1. restore ───────────────────────────────────────────────────────────────────────────────────────
T0=$(date +%s)
"$HERE/nsure-restore.sh" "$LATEST" "$SCRATCH" >> "$REPORT" 2>&1
RESTORE_S=$(( $(date +%s) - T0 ))
say "restore_seconds=$RESTORE_S"

# ── 2. point-in-time replay ──────────────────────────────────────────────────────────────────────────
T1=$(date +%s)
POS_LINE="$(cat "$LATEST/binlog-position.txt" 2>/dev/null || true)"
START_FILE="$(sed -nE "s/.*(MASTER|SOURCE)_LOG_FILE='([^']+)'.*/\2/p" <<<"$POS_LINE")"
START_POS="$(sed -nE "s/.*(MASTER|SOURCE)_LOG_POS=([0-9]+).*/\2/p" <<<"$POS_LINE")"
LAST_EVENT=""
if [[ -z "$START_FILE" || ! -d "$ARCHIVE" ]]; then
  say "replay: SKIPPED (no binlog position in the set or no archive at $ARCHIVE): recovery point = the dump"
  LAST_EVENT="$(sed -nE 's/^taken_at_utc=([0-9]{8})T([0-9]{2})([0-9]{2})([0-9]{2})Z/\1 \2:\3:\4/p' "$LATEST/manifest.txt")"
  FAIL=1
else
  ( cd "$ARCHIVE" && sha256sum --check --quiet SHIPPED.sha256 ) || { say "binlog archive checksum mismatch"; FAIL=1; }
  FILES=()
  for f in $(ls -1 "$ARCHIVE" | grep -E '\.[0-9]+$' | sort); do
    [[ "$f" < "$START_FILE" ]] && continue
    FILES+=("$ARCHIVE/$f")
  done
  if [[ ${#FILES[@]} -eq 0 ]]; then
    say "replay: no shipped binlog at or after $START_FILE"; FAIL=1
  else
    ARGS=(--start-position="$START_POS")
    [[ -n "$STOP_AT" ]] && ARGS+=(--stop-datetime="$STOP_AT")
    # The first file starts at the recorded position; mysqlbinlog applies --start-position to the first file only.
    mysqlbinlog "${ARGS[@]}" --database="$LIVE_DB" --rewrite-db="$LIVE_DB->$SCRATCH" "${FILES[@]}" | mysqlc "$SCRATCH"
    LAST_EVENT="$(mysqlbinlog ${STOP_AT:+--stop-datetime="$STOP_AT"} "${FILES[-1]}" 2>/dev/null \
      | grep -oE '^#[0-9]{6} +[0-9]{1,2}:[0-9]{2}:[0-9]{2}' | tail -1 \
      | sed -E 's/^#([0-9]{2})([0-9]{2})([0-9]{2}) +/20\1-\2-\3 /')"
    say "replayed ${#FILES[@]} binlog(s) from $START_FILE:$START_POS; last transaction $LAST_EVENT"
  fi
fi
REPLAY_S=$(( $(date +%s) - T1 ))
say "replay_seconds=$REPLAY_S"

# ── 3. reconciliation ────────────────────────────────────────────────────────────────────────────────
T2=$(date +%s)
say "-- control tables (restored >= manifest; rows are only added after the dump)"
while IFS='=' read -r key expected; do
  [[ "$key" == rows.* ]] || continue
  table="${key#rows.}"; [[ "$expected" == "n/a" ]] && continue
  actual=$(mysqlc -N -B -e "SELECT COUNT(*) FROM \`$table\`" "$SCRATCH")
  if (( actual < expected )); then say "MISMATCH $table: manifest $expected, restored $actual"; FAIL=1
  else say "ok $table: $actual (manifest $expected)"; fi
done < "$LATEST/manifest.txt"

say "-- queues to deal with after the recovery (RECOVERY_RUNBOOK.md §3.7)"
queue() { # label sql
  local n; n=$(mysqlc -N -B -e "$2" "$SCRATCH" 2>/dev/null || echo "n/a"); say "queue $1: $n"
}
queue "outbox deliveries pending or failed" "SELECT COUNT(*) FROM int_event_delivery WHERE status IN ('PENDING','FAILED')"
queue "dead-lettered deliveries" "SELECT COUNT(*) FROM int_event_delivery WHERE dead_lettered_at IS NOT NULL AND status <> 'DELIVERED'"
queue "events without any delivery row" "SELECT COUNT(*) FROM int_outbox_event e WHERE NOT EXISTS (SELECT 1 FROM int_event_delivery d WHERE d.outbox_event_id = e.id)"
queue "payment confirmations UNKNOWN" "SELECT COUNT(*) FROM int_inbound_message WHERE status = 'UNKNOWN'"
queue "payout instructions UNKNOWN" "SELECT COUNT(*) FROM pay_instruction WHERE status = 'UNKNOWN'"
queue "uploads in quarantine" "SELECT COUNT(*) FROM doc_quarantine WHERE status = 'PENDING'"
queue "job locks held (taken over after nsure.jobs.stale-lock-minutes)" "SELECT COUNT(*) FROM ops_job_lock"
queue "job checkpoints (restart resumes after them)" "SELECT COUNT(*) FROM ops_job_checkpoint"
ORPHAN=$(mysqlc -N -B -e "SELECT COUNT(*) FROM int_event_delivery d WHERE NOT EXISTS (SELECT 1 FROM int_outbox_event e WHERE e.id = d.outbox_event_id)" "$SCRATCH" 2>/dev/null || echo 0)
if [[ "$ORPHAN" != "0" ]]; then say "MISMATCH deliveries without their event: $ORPHAN"; FAIL=1; fi

say "-- configuration (checksum restored vs live; a difference is a change made after the recovery point)"
CONFIG_SQL=(
  "feature flags|SELECT flag_key, enabled, coalesce(products,''), coalesce(roles,'') FROM ops_feature_flag ORDER BY flag_key"
  "alert rules|SELECT code, threshold, owner_team, notify_permission, escalate_after_minutes, escalate_permission, enabled FROM ops_alert_rule ORDER BY code"
  "job chain|SELECT job_name, chain_name, step_no, coalesce(depends_on,''), cutoff_time, requires_posted_input FROM ops_job_chain ORDER BY job_name"
  "operational controls|SELECT control_key, enabled, coalesce(numeric_value,'') FROM operational_control ORDER BY control_key"
  "interfaces|SELECT code, connection_mode, coalesce(data_contract,'') FROM int_interface ORDER BY code"
  "role grants|SELECT r.name, p.code FROM app_role r JOIN app_role_permission rp ON rp.role_id = r.id JOIN app_permission p ON p.id = rp.permission_id ORDER BY r.name, p.code"
  "product versions|SELECT product_name, version_no, approval_status FROM ins_product_version ORDER BY product_name, version_no"
  "message templates|SELECT code, channel, version, status FROM com_template ORDER BY code, channel, version"
  "config releases|SELECT code, status FROM config_release ORDER BY code"
)
for entry in "${CONFIG_SQL[@]}"; do
  label="${entry%%|*}"; sql="${entry#*|}"
  restored=$(mysqlc -N -B -e "$sql" "$SCRATCH" 2>/dev/null | sha256sum | cut -c1-16)
  live=$(mysqlc -N -B -e "$sql" "$LIVE_DB" 2>/dev/null | sha256sum | cut -c1-16)
  if [[ "$restored" == "$live" ]]; then say "config ok $label ($restored)"
  else say "config DIFFERS $label (restored $restored, live $live): review the changes made after the recovery point"; fi
done
for t in DATABASECHANGELOG audit_evidence; do
  [[ "$(mysqlc -N -B -e "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='$SCRATCH' AND table_name='$t'")" == "1" ]] \
    || { say "MISSING table $t"; FAIL=1; }
done
CHECK_S=$(( $(date +%s) - T2 ))

# ── 4. targets ───────────────────────────────────────────────────────────────────────────────────────
RTO_S=$(( RESTORE_S + REPLAY_S + CHECK_S ))
if [[ -n "$LAST_EVENT" ]]; then
  RPO_S=$(( DRILL_START - $(date -u -d "$LAST_EVENT" +%s) ))
else
  RPO_S=-1; FAIL=1
fi
say "rpo_seconds=$RPO_S (target $RPO_TARGET) rto_seconds=$RTO_S (target $RTO_TARGET)"
(( RPO_S >= 0 && RPO_S <= RPO_TARGET )) || { say "RPO NOT MET"; FAIL=1; }
(( RTO_S <= RTO_TARGET )) || { say "RTO NOT MET"; FAIL=1; }
trap - ERR
if [[ $FAIL -eq 0 ]]; then
  say "RESTORE DRILL PASSED"
  status SUCCEEDED "rpo_seconds=$RPO_S rto_seconds=$RTO_S restore=$RESTORE_S replay=$REPLAY_S; report $REPORT"
else
  say "RESTORE DRILL FAILED"
  status FAILED "rpo_seconds=$RPO_S rto_seconds=$RTO_S; see $REPORT"
  exit 1
fi
