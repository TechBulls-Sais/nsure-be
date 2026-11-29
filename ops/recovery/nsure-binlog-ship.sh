#!/usr/bin/env bash
# NS-NFR-003 (RPO 15 minutes): ships MySQL binary logs off the database host. Run every 5 minutes (at most every 15)
# from cron or the systemd timer in nsure-binlog-ship.timer:
#
#   */5 * * * * /opt/nsure/ops/recovery/nsure-binlog-ship.sh
#
# Each run closes the current binlog (FLUSH BINARY LOGS), copies every closed binlog not yet shipped to
# NSURE_BINLOG_ARCHIVE (default /var/backups/nsure/binlogs, which the hourly off-site sync carries away) with its
# SHA-256 in SHIPPED.sha256, optionally to NSURE_BINLOG_REMOTE (rsync target, e.g. backup@vault:/srv/nsure/binlogs),
# and writes a status report for the backend's alerting (NS-NFR-007): a JSON file in NSURE_BACKUP_STATUS_DIR (default
# /opt/nsure/data/backup-status, the backend's nsure.ops.backup-status-dir). The backend raises BACKUP_FAILED on a
# failed run and BACKUP_STALE when no shipment succeeded for longer than the rule's threshold (30 minutes).
#
# Needs: log_bin on, the MySQL user in NSURE_BINLOG_USER (RELOAD and REPLICATION CLIENT privileges, password in
# NSURE_BINLOG_PASSWORD or ~/.my.cnf), read access to the binlog directory (NSURE_BINLOG_DIR, default from
# @@log_bin_basename). Exit 0 = shipped (or nothing new); non-zero = failed (reported as FAILED).
set -euo pipefail

ENV_FILE="${NSURE_ENV_FILE:-/etc/nsure/nsure.env}"
if [[ -r "$ENV_FILE" ]]; then
  set -a; . "$ENV_FILE"; set +a
fi

ARCHIVE="${NSURE_BINLOG_ARCHIVE:-/var/backups/nsure/binlogs}"
STATUS_DIR="${NSURE_BACKUP_STATUS_DIR:-/opt/nsure/data/backup-status}"
REMOTE="${NSURE_BINLOG_REMOTE:-}"
DB_URL="${NSURE_DB_URL:-jdbc:mysql://127.0.0.1:3306/nsure}"
DB_HOST="$(sed -E 's#^jdbc:mysql://([^:/]+).*#\1#' <<<"$DB_URL")"
DB_PORT="$(sed -nE 's#^jdbc:mysql://[^:/]+:([0-9]+).*#\1#p' <<<"$DB_URL")"; DB_PORT="${DB_PORT:-3306}"
USER_NAME="${NSURE_BINLOG_USER:-root}"
export MYSQL_PWD="${NSURE_BINLOG_PASSWORD:-${MYSQL_PWD:-}}"
RUN_REF="BINLOG-$(date -u +%Y%m%dT%H%M%SZ)-$$"
STARTED="$(date -u +%FT%TZ)"
umask 077
mkdir -p "$ARCHIVE" "$STATUS_DIR"

log() { echo "$(date -u +%FT%TZ) nsure-binlog-ship: $*"; }

report() { # status detail
  local file="$STATUS_DIR/$RUN_REF.json" tmp
  tmp="$(mktemp "$STATUS_DIR/.tmp.XXXXXX")"
  printf '{"runRef":"%s","kind":"BINLOG","status":"%s","startedAt":"%s","finishedAt":"%s","detail":"%s"}\n' \
    "$RUN_REF" "$1" "$STARTED" "$(date -u +%FT%TZ)" "$(sed 's/["\\]/ /g' <<<"$2" | tr -d '\n' | cut -c1-900)" > "$tmp"
  mv "$tmp" "$file"   # atomic: the backend never reads a half-written report
}

fail() { log "FAILED: $*"; report FAILED "$*"; exit 1; }
trap 'fail "unexpected error on line $LINENO"' ERR

q() { mysql --host="$DB_HOST" --port="$DB_PORT" --user="$USER_NAME" -N -B -e "$1"; }

[[ "$(q 'SELECT @@log_bin')" == "1" ]] || fail "binary logging is off (log_bin); point-in-time recovery is impossible"
BASENAME="$(q 'SELECT @@log_bin_basename')"
BINLOG_DIR="${NSURE_BINLOG_DIR:-$(dirname "$BASENAME")}"
PREFIX="$(basename "$BASENAME")"

# Close the current binlog so everything written up to now is in a closed file we can ship.
q 'FLUSH BINARY LOGS' >/dev/null || fail "FLUSH BINARY LOGS refused (needs RELOAD privilege)"
CURRENT="$(q 'SHOW MASTER STATUS' 2>/dev/null | awk 'NR==1{print $1}')"
[[ -n "$CURRENT" ]] || CURRENT="$(q 'SHOW BINARY LOG STATUS' | awk 'NR==1{print $1}')"

shipped=0
touch "$ARCHIVE/SHIPPED.sha256"
for f in "$BINLOG_DIR/$PREFIX".[0-9]*; do
  [[ -f "$f" ]] || continue
  name="$(basename "$f")"
  [[ "$name" == "$CURRENT" ]] && continue                    # still open
  grep -q "  $name\$" "$ARCHIVE/SHIPPED.sha256" && continue   # already shipped
  cp --preserve=timestamps "$f" "$ARCHIVE/$name.part"
  sum="$(sha256sum "$ARCHIVE/$name.part" | awk '{print $1}')"
  [[ "$sum" == "$(sha256sum "$f" | awk '{print $1}')" ]] || fail "copy of $name does not match its source"
  mv "$ARCHIVE/$name.part" "$ARCHIVE/$name"
  echo "$sum  $name" >> "$ARCHIVE/SHIPPED.sha256"
  shipped=$((shipped + 1))
done

if [[ -n "$REMOTE" ]]; then
  rsync -a --partial --timeout=120 "$ARCHIVE/" "$REMOTE/" || fail "rsync to $REMOTE failed"
fi

LAST="$(tail -1 "$ARCHIVE/SHIPPED.sha256" | awk '{print $2}')"
log "shipped $shipped binlog(s); latest closed $LAST; open $CURRENT"
trap - ERR
report SUCCEEDED "shipped $shipped binlog(s), latest $LAST, archive $ARCHIVE${REMOTE:+ and $REMOTE}"
