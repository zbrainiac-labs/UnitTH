#!/bin/bash
# -----------------------------------------------------------------------------
# Upload the CycloneDX SBOM (target/bom.json) to Dependency-Track, wait for the
# analysis and print the finding counts. Report-only unless DTRACK_ENFORCE=true.
#
# Usage: bash local-ci/dtrack-upload.sh
# Env:   DTRACK_URL          API server base URL (empty -> step skipped)
#        DTRACK_API_KEY      API key (empty -> step skipped); never printed
#        DTRACK_PROJECT      default UnitTH
#        DTRACK_VERSION      default: master/main on that branch, local otherwise
#        DTRACK_ENFORCE      true -> exit 1 above the limits below (default false)
#        DTRACK_MAX_CRITICAL default 0;  DTRACK_MAX_HIGH default unlimited
#        BOM                 default target/bom.json
# -----------------------------------------------------------------------------
set -Eeuo pipefail

REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
BOM="${BOM:-$REPO/target/bom.json}"
PROJECT="${DTRACK_PROJECT:-UnitTH}"
ENFORCE="${DTRACK_ENFORCE:-false}"
MAX_CRIT="${DTRACK_MAX_CRITICAL:-0}"
MAX_HIGH="${DTRACK_MAX_HIGH:--1}"

if [[ -z "${DTRACK_URL:-}" || -z "${DTRACK_API_KEY:-}" ]]; then
  echo "Dependency-Track: DTRACK_URL or DTRACK_API_KEY not set -- skipped"
  exit 0
fi
for cmd in curl jq; do
  command -v "$cmd" >/dev/null || { echo "ERROR: $cmd not found"; exit 1; }
done
[[ -f "$BOM" ]] || { echo "ERROR: $BOM not found (run mvn verify first)"; exit 1; }

if [[ -n "${DTRACK_VERSION:-}" ]]; then
  VERSION="$DTRACK_VERSION"
elif [[ "${GITHUB_REF:-}" =~ ^refs/heads/(main|master)$ && -z "${ACT:-}" ]]; then
  VERSION="${GITHUB_REF#refs/heads/}"
else
  VERSION="local"
fi
URL="${DTRACK_URL%/}"

# the key goes in via a header file, not the command line or the log
HDR="$(mktemp)"
trap 'rm -f "$HDR"' EXIT
printf 'X-Api-Key: %s\n' "$DTRACK_API_KEY" > "$HDR"

api() {
  curl -sfS -H @"$HDR" "$@" || {
    echo "ERROR: Dependency-Track API call failed (401/403: check DTRACK_API_KEY and its team permissions)" >&2
    return 1
  }
}

echo "Dependency-Track: uploading $PROJECT / $VERSION to $URL"
TOKEN=$(jq -n --arg n "$PROJECT" --arg v "$VERSION" --rawfile bom "$BOM" \
  '{projectName:$n, projectVersion:$v, autoCreate:true, isLatest:($v=="master" or $v=="main"), bom:($bom|@base64)}' 2>/dev/null \
  | api -X PUT -H 'Content-Type: application/json' --data-binary @- "$URL/api/v1/bom" \
  | jq -r '.token')
[[ -n "$TOKEN" && "$TOKEN" != "null" ]] || { echo "ERROR: upload returned no token"; exit 1; }

for _ in $(seq 1 60); do
  [[ "$(api "$URL/api/v1/bom/token/$TOKEN" | jq -r '.processing')" == "false" ]] && break
  sleep 2
done

PROJ_UUID=$(api -G --data-urlencode "name=$PROJECT" --data-urlencode "version=$VERSION" \
  "$URL/api/v1/project/lookup" | jq -r '.uuid')

# vulnerability analysis runs after BOM processing; give metrics a moment
for _ in $(seq 1 30); do
  M=$(api "$URL/api/v1/metrics/project/$PROJ_UUID/current")
  [[ "$(jq -r '.lastOccurrence // 0' <<<"$M")" != "0" ]] && break
  sleep 2
done
sleep 5
M=$(api "$URL/api/v1/metrics/project/$PROJ_UUID/current")

CRIT=$(jq -r '.critical // 0' <<<"$M")
HIGH=$(jq -r '.high // 0' <<<"$M")
# the values come from the remote response and are later used in Bash arithmetic,
# which evaluates variable contents recursively: accept plain decimal integers only
for _metric in "$CRIT" "$HIGH"; do
  [[ "$_metric" =~ ^[0-9]{1,9}$ ]] || { echo "ERROR: Dependency-Track returned a non-numeric critical/high metric"; exit 1; }
done
echo "Dependency-Track: components=$(jq -r '.components // 0' <<<"$M")" \
     "critical=$CRIT high=$HIGH medium=$(jq -r '.medium // 0' <<<"$M")" \
     "low=$(jq -r '.low // 0' <<<"$M") risk=$(jq -r '.inheritedRiskScore // 0' <<<"$M")"

if [[ "$ENFORCE" == "true" ]]; then
  if (( CRIT > MAX_CRIT )) || { (( MAX_HIGH >= 0 )) && (( HIGH > MAX_HIGH )); }; then
    echo "ERROR: Dependency-Track gate failed (critical=$CRIT > $MAX_CRIT or high=$HIGH > $MAX_HIGH)"
    exit 1
  fi
  echo "Dependency-Track gate passed"
else
  echo "Dependency-Track: report-only (set DTRACK_ENFORCE=true to gate)"
fi
