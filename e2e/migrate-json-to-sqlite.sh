#!/bin/bash
# One-time migration of the per-project JSON run stores (UnitTH 3) into the
# SQLite run store unitth.db (UnitTH 4), one project per file.
#
# Usage: migrate-json-to-sqlite.sh [--apply] [--on-copy] [--into SRC=TARGET]... [STORE_DIR] [JAR]
#   STORE_DIR  JSON stores; unitth.db is created here
#              (default: ~/workspace/DataOpsBackbone/unitth-store)
#   JAR        unitth.jar 4.x (default: target/unitth.jar of this repository)
#   --apply    migrate; without it only the plan is printed
#   --on-copy  work on a temporary copy of STORE_DIR (rehearsal, the original is not touched)
#   --into     merge the store SRC.json into project TARGET instead of its own project,
#              e.g. --into zBrainiac_mother-of-all-Projects=zbrainiac-labs_mother-of-all-Projects
#
# With --apply: STORE_DIR is backed up to BACKUP_DIR (default
# ~/workspace/DataOpsBackbone/backups, never backup/ = postgres initdb), a
# baseline report is built from the JSON stores, every file is migrated (the jar
# verifies each copy before deleting the JSON file), and the report built from
# unitth.db must equal the baseline.
set -u

APPLY=false
ON_COPY=false
INTO=()
while [[ $# -gt 0 ]]; do
  case "$1" in
    --apply) APPLY=true; shift ;;
    --on-copy) ON_COPY=true; shift ;;
    --into) INTO+=("$2"); shift 2 ;;
    *) break ;;
  esac
done
HERE="$(cd "$(dirname "$0")/.." && pwd)"
STORE_DIR="${1:-$HOME/workspace/DataOpsBackbone/unitth-store}"
JAR="${2:-$HERE/target/unitth.jar}"
BACKUP_DIR="${BACKUP_DIR:-$HOME/workspace/DataOpsBackbone/backups}"

[[ -d "$STORE_DIR" ]] || { echo "No store directory: $STORE_DIR"; exit 1; }
[[ -f "$JAR" ]] || { echo "No jar: $JAR"; exit 1; }
command -v sqlite3 > /dev/null || { echo "sqlite3 is needed for the checks"; exit 1; }

WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT
if $ON_COPY; then
  cp -a "$STORE_DIR" "$WORK/store"
  STORE_DIR="$WORK/store"
  echo "Working on a copy: $STORE_DIR"
fi
DB="$STORE_DIR/unitth.db"
[[ -e "$DB" ]] && { echo "$DB exists already; this script is for the initial migration"; exit 1; }

FAILS=0
pass() { echo "  PASS: $1"; }
fail() { echo "  FAIL: $1"; FAILS=$((FAILS + 1)); }

# Target project of a JSON store file (honours --into).
target_of() {
  local src
  src="$(basename "$1" .json)"
  for m in "${INTO[@]+"${INTO[@]}"}"; do
    [[ "${m%%=*}" == "$src" ]] && { echo "${m#*=}"; return; }
  done
  echo "$src"
}

# Counts <tr> rows in the <tbody> of the table with the given id.
table_rows() {
  awk -v id="id=\"$2\"" '
    index($0, id) { intable = 1 }
    intable && /<tbody>/ { inbody = 1 }
    inbody && /<tr/ { n++ }
    inbody && /<\/tbody>/ { print n + 0; exit }
    END { if (!inbody) print 0 }' "$1"
}

# Runs, pages and per-page table rows of a generated report (as deploy-e2e.sh).
metrics() {
  echo "runs=$(grep -o 'kpi-value accent">[0-9]*' "$1/index.html" | head -1 | grep -o '[0-9]*$')"
  for p in "$1"/th-*.html; do
    [[ -e "$p" ]] || continue
    echo "$(basename "$p") testcases=$(table_rows "$p" testcase_table) spread=$(table_rows "$p" spread_table)"
  done
}

# Same properties as the runners (relative run paths, exec time graphs).
report() {
  (cd "$WORK" && java -Dunitth.report.dir="$1" -Dunitth.generate.exectimegraphs=true -jar "$JAR" "${@:2}") > "$1.log" 2>&1
}

FILES=()
while IFS= read -r f; do FILES+=("$f"); done < <(find "$STORE_DIR" -maxdepth 1 -name '*.json' | sort)
echo "=== Plan: ${#FILES[@]} JSON store(s) in $STORE_DIR -> $DB ==="
for f in "${FILES[@]}"; do
  runs=$(python3 -c 'import json,sys; d=json.load(open(sys.argv[1])); print(len(d["runs"]), len(d["seen"]))' "$f" 2>/dev/null)
  echo "  $(basename "$f"): runs/seen=${runs:-unreadable} -> project $(target_of "$f")"
done
if ! $APPLY; then
  java -jar "$JAR" --store "$DB" --migrate-json "$STORE_DIR" | grep -E "Migrate|ERROR"
  echo "Dry run only; re-run with --apply (rehearse with --apply --on-copy first)."
  exit 0
fi

echo "=== 1. Baseline report from the JSON stores ==="
if report "$WORK/baseline" --store-type json --store-dir "$STORE_DIR"; then
  metrics "$WORK/baseline" > "$WORK/baseline.txt"
  pass "baseline $(head -1 "$WORK/baseline.txt")"
else
  fail "baseline report failed"; tail -5 "$WORK/baseline.log"; exit 1
fi

if ! $ON_COPY; then
  echo "=== 2. Backup ==="
  BACKUP="$BACKUP_DIR/unitth-store-$(date -u +%Y%m%dT%H%M%SZ)"
  mkdir -p "$BACKUP_DIR" && cp -a "$STORE_DIR" "$BACKUP" && pass "backup in $BACKUP" || { fail "backup failed"; exit 1; }
fi

echo "=== 3. Migrate ==="
DONE=" "
for f in "${FILES[@]}"; do
  target="$(target_of "$f")"
  merge=()
  [[ "$DONE" == *" $target "* ]] && merge=(--merge)
  out=$(java -jar "$JAR" --store "$DB" --project "$target" --migrate-json "$f" --apply "${merge[@]+"${merge[@]}"}" 2>&1)
  echo "$out" | grep -E "Migrate|ERROR" | sed 's/^/  /'
  if echo "$out" | grep -q "status=migrated"; then DONE="$DONE$target "; else fail "$(basename "$f") not migrated"; fi
done

echo "=== 4. Verify ==="
LEFT=$(find "$STORE_DIR" -maxdepth 1 \( -name '*.json' -o -name '*.lock' -o -name '*.tmp' \) -exec basename {} \; | tr '\n' ' ')
if [[ -z "$LEFT" ]]; then pass "no JSON, lock or temporary files left"; else fail "left in $STORE_DIR: $LEFT"; fi
sqlite3 -readonly "$DB" "SELECT p.project_id, (SELECT count(*) FROM run r WHERE r.project_id = p.project_id),
  (SELECT count(*) FROM seen s WHERE s.project_id = p.project_id) FROM project p ORDER BY 1" | sed 's/^/  runs|seen: /'
if report "$WORK/migrated" --store "$DB"; then
  metrics "$WORK/migrated" > "$WORK/migrated.txt"
  if diff "$WORK/baseline.txt" "$WORK/migrated.txt" > "$WORK/diff.txt"; then
    pass "report from unitth.db equals the baseline ($(head -1 "$WORK/migrated.txt"))"
  else
    fail "report differs from the baseline:"; head -20 "$WORK/diff.txt"
  fi
else
  fail "report from unitth.db failed"; tail -5 "$WORK/migrated.log"
fi

echo ""
echo "=== $FAILS failure(s) ==="
if [[ $FAILS -ne 0 ]] && ! $ON_COPY; then
  echo "Rollback: rm -f '$DB' && cp -a '$BACKUP'/. '$STORE_DIR'/ (and redeploy the UnitTH 3 jar)"
fi
[[ $FAILS -eq 0 ]]
