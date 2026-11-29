#!/usr/bin/env bash
# NS-NFR-003: back up one Nsure installation — the MySQL database and the document store — into one dated,
# checksummed set. Run as root from cron on the server; see RECOVERY_RUNBOOK.md.
#
#   nsure-backup.sh [backup-dir]          default /var/backups/nsure
#
# Reads the database settings from /etc/nsure/nsure.env (NSURE_DB_URL, NSURE_DB_USER, NSURE_DB_PASSWORD) and the
# document folder from NSURE_DOCUMENTS_DIR (default /opt/nsure/data/documents). The dump is a consistent snapshot
# (--single-transaction), and the binary log position is recorded so point-in-time recovery can replay from it.
# Optional encryption: set NSURE_BACKUP_GPG_RECIPIENT to a public key id and each file is encrypted to it.
set -euo pipefail

ENV_FILE="${NSURE_ENV_FILE:-/etc/nsure/nsure.env}"
BACKUP_ROOT="${1:-/var/backups/nsure}"
KEEP_DAYS="${NSURE_BACKUP_KEEP_DAYS:-35}"

if [[ -r "$ENV_FILE" ]]; then
  set -a; . "$ENV_FILE"; set +a
fi

DB_URL="${NSURE_DB_URL:-jdbc:mysql://127.0.0.1:3306/nsure}"
DB_HOST="$(sed -E 's#^jdbc:mysql://([^:/]+).*#\1#' <<<"$DB_URL")"
DB_PORT="$(sed -nE 's#^jdbc:mysql://[^:/]+:([0-9]+).*#\1#p' <<<"$DB_URL")"; DB_PORT="${DB_PORT:-3306}"
DB_NAME="$(sed -E 's#^jdbc:mysql://[^/]+/([^?]+).*#\1#' <<<"$DB_URL")"
DB_USER="${NSURE_DB_USER:-nsure}"
DOCS_DIR="${NSURE_DOCUMENTS_DIR:-/opt/nsure/data/documents}"
[[ "$DOCS_DIR" = /* ]] || DOCS_DIR="/opt/nsure/$DOCS_DIR"

STAMP="$(date -u +%Y%m%dT%H%M%SZ)"
SET_DIR="$BACKUP_ROOT/$DB_NAME-$STAMP"
umask 077
mkdir -p "$SET_DIR"

log() { echo "$(date -u +%FT%TZ) nsure-backup: $*"; }

# NS-NFR-007: every run leaves a status report the backend ingests (nsure.ops.backup-status-dir); a FAILED run raises
# the BACKUP_FAILED alert to the owning team, escalating if nobody acknowledges it.
STATUS_DIR="${NSURE_BACKUP_STATUS_DIR:-/opt/nsure/data/backup-status}"
STARTED="$(date -u +%FT%TZ)"
report() { # status detail
  mkdir -p "$STATUS_DIR" 2>/dev/null || return 0
  local tmp; tmp="$(mktemp "$STATUS_DIR/.tmp.XXXXXX")" || return 0
  printf '{"runRef":"BACKUP-%s","kind":"BACKUP","status":"%s","startedAt":"%s","finishedAt":"%s","detail":"%s","sha256":"%s"}\n' \
    "$STAMP" "$1" "$STARTED" "$(date -u +%FT%TZ)" "$(sed 's/["\\]/ /g' <<<"$2" | tr -d '\n' | cut -c1-900)" "${3:-}" > "$tmp"
  mv "$tmp" "$STATUS_DIR/BACKUP-$STAMP.json"
}
trap 'report FAILED "backup aborted on line $LINENO"' ERR

log "database $DB_NAME on $DB_HOST:$DB_PORT -> $SET_DIR"
MYSQL_PWD="${NSURE_DB_PASSWORD:-}" mysqldump --host="$DB_HOST" --port="$DB_PORT" --user="$DB_USER" \
  --single-transaction --quick --routines --triggers --events --hex-blob --set-gtid-purged=OFF \
  --source-data=2 "$DB_NAME" 2>"$SET_DIR/mysqldump.err" | gzip -9 > "$SET_DIR/database.sql.gz" || {
    log "mysqldump failed: $(cat "$SET_DIR/mysqldump.err")"; trap - ERR
    report FAILED "mysqldump failed: $(cat "$SET_DIR/mysqldump.err")"; exit 1; }

# The binlog file and position the dump is consistent with (for point-in-time recovery to the RPO).
zcat "$SET_DIR/database.sql.gz" | grep -m1 -E "^-- CHANGE (MASTER|REPLICATION SOURCE) TO" > "$SET_DIR/binlog-position.txt" || true

if [[ -d "$DOCS_DIR" ]]; then
  log "documents $DOCS_DIR"
  tar -C "$(dirname "$DOCS_DIR")" -czf "$SET_DIR/documents.tar.gz" "$(basename "$DOCS_DIR")"
else
  log "no document folder at $DOCS_DIR (skipped)"
fi

# Manifest: what was backed up, from where, with row counts of the control tables a restore test compares.
{
  echo "installation_db=$DB_NAME"
  echo "taken_at_utc=$STAMP"
  echo "host=$(hostname)"
  echo "documents_dir=$DOCS_DIR"
  for t in ins_policy ins_claim fin_journal int_outbox_event audit_evidence; do
    n=$(MYSQL_PWD="${NSURE_DB_PASSWORD:-}" mysql --host="$DB_HOST" --port="$DB_PORT" --user="$DB_USER" -N -B \
          -e "SELECT COUNT(*) FROM \`$t\`" "$DB_NAME" 2>/dev/null || echo "n/a")
    echo "rows.$t=$n"
  done
} > "$SET_DIR/manifest.txt"

if [[ -n "${NSURE_BACKUP_GPG_RECIPIENT:-}" ]]; then
  for f in "$SET_DIR"/database.sql.gz "$SET_DIR"/documents.tar.gz; do
    [[ -f "$f" ]] || continue
    gpg --batch --yes --trust-model always --recipient "$NSURE_BACKUP_GPG_RECIPIENT" --output "$f.gpg" --encrypt "$f"
    shred -u "$f" 2>/dev/null || rm -f "$f"
  done
fi

( cd "$SET_DIR" && sha256sum -- * > SHA256SUMS )
log "checksums written; set complete"
trap - ERR
report SUCCEEDED "set $SET_DIR" "$(sha256sum "$SET_DIR/SHA256SUMS" | awk '{print $1}')"

# Retention: sets older than KEEP_DAYS are removed (keep off-site copies under the insurer's own policy).
find "$BACKUP_ROOT" -maxdepth 1 -type d -name "$DB_NAME-*" -mtime +"$KEEP_DAYS" -print -exec rm -rf {} + || true
echo "$SET_DIR"
