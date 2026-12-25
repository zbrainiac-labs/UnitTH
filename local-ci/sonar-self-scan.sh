#!/bin/bash
# -----------------------------------------------------------------------------
# Scan this repo with the DataOpsBackbone SonarQube and fail on scanner errors,
# a failed quality gate, or any HIGH/BLOCKER/CRITICAL issue. Used locally and in CI.
#
# Steps: Trivy fs (vuln/misconfig/secret), gitleaks (history), ShellCheck,
#        sonar-scanner with qualitygate.wait on the Maven build output
#        (target/classes, target/dependency, JaCoCo XML from `mvn verify`).
#
# Local: builds with Maven if target/classes is missing; tools run as pinned
#        containers; Sonar runs in a throwaway runner container on the stack's network.
# CI:    on a DataOpsBackbone self-hosted runner (/sonar mounted, on sonarnet) the
#        build output comes from the test job; tools are pinned release binaries
#        and Sonar runs inline.
#
# Usage: bash local-ci/sonar-self-scan.sh
# Env:   SONAR_HOST (default http://sonarqube:9000)
#        SONAR_PROJECT_KEY (default unitth-local; ci.yml sets it per stream)
#        RUNNER_IMAGE (default brainiac/local-github-runner)
#        SKIP_TRIVY=1, SKIP_GITLEAKS=1 to skip those steps
#        TRIVY_SHA256, GITLEAKS_SHA256, SHELLCHECK_SHA256: release archive checksums,
#        required (CI) when a *_VERSION is overridden
# Out:   .sonar-issues.tsv (severity, rule, file, line, message) in the repo root
# -----------------------------------------------------------------------------
set -Eeuo pipefail

REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$REPO"

TRIVY_VERSION="${TRIVY_VERSION:-0.76.2}"
GITLEAKS_VERSION="${GITLEAKS_VERSION:-8.30.1}"
SHELLCHECK_VERSION="${SHELLCHECK_VERSION:-0.11.0}"

# Container images are pinned by digest for the default versions so that a
# repointed mutable tag cannot change the executed image. A digest is only
# applied when the version has not been overridden through the environment.
TRIVY_DIGEST="@sha256:8f6bb947dbc528902e11f2f5be52f7b519f6a39d5d148f41166f2040499768fb"
GITLEAKS_DIGEST="@sha256:c00b6bd0aeb3071cbcb79009cb16a60dd9e0a7c60e2be9ab65d25e6bc8abbb7f"
SHELLCHECK_DIGEST="@sha256:61862eba1fcf09a484ebcc6feea46f1782532571a34ed51fedf90dd25f925a8d"
[[ "$TRIVY_VERSION" == "0.76.2" ]] || TRIVY_DIGEST=""
[[ "$GITLEAKS_VERSION" == "8.30.1" ]] || GITLEAKS_DIGEST=""
[[ "$SHELLCHECK_VERSION" == "0.11.0" ]] || SHELLCHECK_DIGEST=""

INLINE=false
[[ -r /sonar/.sonar_env ]] && command -v sonar-scanner >/dev/null && INLINE=true

BIN=$(mktemp -d)
trap 'rm -rf "$BIN"' EXIT

# Run a pinned tool: release binary when inline, container otherwise.
# Download a release archive and verify its SHA-256 before anything reads it.
fetch() {  # $1 = url, $2 = expected sha256, $3 = output file
  [[ -n "$2" ]] || { echo "ERROR: no pinned SHA-256 for $1 (set the matching *_SHA256)"; exit 1; }
  curl -sfL -o "$3" "$1"
  echo "$2  $3" | sha256sum -c --quiet - || { echo "ERROR: SHA-256 mismatch for $1"; exit 1; }
}

fetch_bins() {
  # release asset names and SHA-256 per architecture (the DataOpsBackbone runner is aarch64);
  # trivy/gitleaks from the upstream checksums.txt, shellcheck publishes none: hashed
  # from the v0.11.0 release download
  local t g s ts gs ss
  case "$(uname -m)" in
    aarch64|arm64) t=ARM64; g=arm64; s=aarch64
                   ts=ab9d51f86e6a5fb936f605faff6b593ac51bc378fff4d3e8b9d58358b9c367c3
                   gs=e4a487ee7ccd7d3a7f7ec08657610aa3606637dab924210b3aee62570fb4b080
                   ss=12b331c1d2db6b9eb13cfca64306b1b157a86eb69db83023e261eaa7e7c14588 ;;
    *)             t=64bit; g=x64;   s=x86_64
                   ts=bc0fc726e017b8927a62b2d3531d7a84ee01769daf5c99ed866dced54089fdbf
                   gs=551f6fc83ea457d62a0d98237cbad105af8d557003051f41f3e7ca7b3f2470eb
                   ss=8c3be12b05d5c177a04c29e3c78ce89ac86f1595681cab149b65b97c4e227198 ;;
  esac
  [[ "$TRIVY_VERSION" == "0.76.2" ]] || ts=""
  [[ "$GITLEAKS_VERSION" == "8.30.1" ]] || gs=""
  [[ "$SHELLCHECK_VERSION" == "0.11.0" ]] || ss=""
  fetch "https://github.com/aquasecurity/trivy/releases/download/v${TRIVY_VERSION}/trivy_${TRIVY_VERSION}_Linux-${t}.tar.gz" \
    "${TRIVY_SHA256:-$ts}" "$BIN/trivy.tar.gz"
  tar -xzf "$BIN/trivy.tar.gz" -C "$BIN" trivy
  fetch "https://github.com/gitleaks/gitleaks/releases/download/v${GITLEAKS_VERSION}/gitleaks_${GITLEAKS_VERSION}_linux_${g}.tar.gz" \
    "${GITLEAKS_SHA256:-$gs}" "$BIN/gitleaks.tar.gz"
  tar -xzf "$BIN/gitleaks.tar.gz" -C "$BIN" gitleaks
  rm -f "$BIN/trivy.tar.gz" "$BIN/gitleaks.tar.gz"
  # .tar.xz without needing xz on the runner (python3 has lzma)
  fetch "https://github.com/koalaman/shellcheck/releases/download/v${SHELLCHECK_VERSION}/shellcheck-v${SHELLCHECK_VERSION}.linux.${s}.tar.xz" \
    "${SHELLCHECK_SHA256:-$ss}" "$BIN/shellcheck.tar.xz"
  python3 - "$BIN" "$SHELLCHECK_VERSION" <<'PY'
import sys, tarfile, os
bindir, ver = sys.argv[1], sys.argv[2]
with tarfile.open(os.path.join(bindir, "shellcheck.tar.xz"), "r:xz") as t:
    member = t.getmember(f"shellcheck-v{ver}/shellcheck")
    member.name = "shellcheck"
    t.extract(member, bindir, filter="data")
PY
  chmod +x "$BIN/shellcheck"
  rm -f "$BIN/shellcheck.tar.xz"
}

trivy() {
  if $INLINE; then "$BIN/trivy" "$@"
  else docker run --rm -v "$REPO:/src" -w /src -v trivy-cache:/root/.cache/trivy "aquasec/trivy:${TRIVY_VERSION}${TRIVY_DIGEST}" "$@"; fi
}
gitleaks() {
  if $INLINE; then "$BIN/gitleaks" "$@"
  else docker run --rm -v "$REPO:/src" -w /src "zricethezav/gitleaks:v${GITLEAKS_VERSION}${GITLEAKS_DIGEST}" "$@"; fi
}
shellcheck() {
  if $INLINE; then "$BIN/shellcheck" "$@"
  else docker run --rm -v "$REPO:/src" -w /src "koalaman/shellcheck:v${SHELLCHECK_VERSION}${SHELLCHECK_DIGEST}" "$@"; fi
}

$INLINE && fetch_bins

# Build output for the Java analysis (CI: downloaded from the test job)
if [[ ! -d target/classes || ! -d target/dependency ]]; then
  $INLINE && { echo "ERROR: target/classes or target/dependency missing -- the test job must provide them"; exit 1; }
  echo "=== Maven build (mvn verify + dependency:copy-dependencies)"
  ./mvnw -B -q verify dependency:copy-dependencies -DincludeScope=test
fi

if [[ "${SKIP_TRIVY:-0}" != 1 ]]; then
  echo "=== Trivy $TRIVY_VERSION"
  trivy fs --scanners vuln,misconfig,secret --severity HIGH,CRITICAL --exit-code 1 \
    --ignorefile .trivyignore --skip-dirs target --skip-dirs local-ci/logs \
    --skip-dirs .snowflake --no-progress .
fi

if [[ "${SKIP_GITLEAKS:-0}" != 1 ]]; then
  echo "=== gitleaks $GITLEAKS_VERSION (git history)"
  git config --global --add safe.directory "$REPO" 2>/dev/null || true
  gitleaks git --no-banner --redact .
fi

echo "=== shellcheck $SHELLCHECK_VERSION"
SH_FILES=()
while IFS= read -r f; do SH_FILES+=("$f"); done < <(git ls-files --cached --others --exclude-standard '*.sh')  # bash 3.2 (macOS): no mapfile
shellcheck --severity=warning "${SH_FILES[@]}"

[[ -f target/site/jacoco/jacoco.xml ]] \
  || echo "WARN: target/site/jacoco/jacoco.xml missing -- coverage will be 0"

# shellcheck disable=SC2016  # expanded by the inner shell
SCAN='
  set -Eeuo pipefail
  source /sonar/.sonar_env
  git config --global --add safe.directory "$SRC"
  cd "$SRC"
  WORK=$(mktemp -d)
  trap "rm -rf $WORK" EXIT
  COV=target/site/jacoco/jacoco.xml
  [[ -f target/site/jacoco-it/jacoco.xml ]] && COV="$COV,target/site/jacoco-it/jacoco.xml"
  RC=0
  # sonar-scanner does not read the pom: pass the project version (first 4-space <version> = project)
  VERSION=$(sed -n "s#^    <version>\(.*\)</version>#\1#p" pom.xml | head -1)
  sonar-scanner -Dsonar.host.url="$H" -Dsonar.token="$SONAR_TOKEN" -Dsonar.projectKey="$KEY" \
    -Dsonar.projectName="$NAME" -Dsonar.projectVersion="${VERSION:-unknown}" \
    -Dsonar.sources=src/main/java,src/main/resources -Dsonar.tests=src/test/java \
    -Dsonar.java.source=21 \
    -Dsonar.java.binaries=target/classes -Dsonar.java.test.binaries=target/test-classes \
    -Dsonar.java.libraries="target/dependency/*.jar" \
    -Dsonar.java.test.libraries="target/dependency/*.jar" \
    -Dsonar.coverage.jacoco.xmlReportPaths="$COV" \
    -Dsonar.coverage.exclusions="src/main/resources/**" \
    -Dsonar.sourceEncoding=UTF-8 \
    -Dsonar.working.directory="$WORK/.scannerwork" -Dsonar.qualitygate.wait=true \
    >"$WORK/scanner.log" 2>&1 || RC=$?
  grep -E "ERROR|WARN.*(coverage|jacoco)|ANALYSIS SUCCESSFUL|QUALITY GATE|EXECUTION" "$WORK/scanner.log" || true
  # token is an env var from /sonar/.sonar_env, not a secret in git (.gitleaksignore)
  q() { curl -sf -u "$SONAR_TOKEN:" "$H/api/issues/search?componentKeys=$KEY&issueStatuses=OPEN,CONFIRMED&ps=500&$1"; } # gitleaks:allow
  ALL=$(q "")
  echo "Open issues (all severities): $(jq .total <<<"$ALL")"
  jq -r ".issues[] | [(.impacts|map(.severity)|join(\"/\")) + \"|\" + .severity, .rule,
    (.component|sub(\"^[^:]*:\";\"\")), (.line//0|tostring), .message] | @tsv" <<<"$ALL" \
    | sort -k3,3 -k4,4n | tee .sonar-issues.tsv
  ISSUES=$(jq -s "[.[].issues[]] | unique_by(.key)" \
    <(q "impactSeverities=BLOCKER,HIGH") <(q "severities=BLOCKER,CRITICAL"))
  COUNT=$(jq length <<<"$ISSUES")
  echo "HIGH/BLOCKER/CRITICAL issues: $COUNT"
  # informational: the shared sonar-init token may lack hotspot browse permission (403)
  HOT_JSON=$(curl -sf -u "$SONAR_TOKEN:" "$H/api/hotspots/search?project=$KEY&status=TO_REVIEW&ps=500" || true) # gitleaks:allow
  HOT=$(jq -e .paging.total <<<"$HOT_JSON" 2>/dev/null || echo "n/a (token cannot read hotspots)")
  echo "Security hotspots to review: $HOT"
  [[ "$RC" -eq 0 ]] || { echo "sonar-scanner or quality gate failed (exit $RC)"; tail -n 20 "$WORK/scanner.log"; exit "$RC"; }
  [[ "$COUNT" -eq 0 ]]
'

export H="${SONAR_HOST:-http://sonarqube:9000}"
export KEY="${SONAR_PROJECT_KEY:-unitth-local}"
case "$KEY" in
  unitth) NAME="unitth (main)" ;;
  *-local-pr) NAME="unitth (pull requests)" ;;
  *) NAME="unitth (self-scan)" ;;
esac
export NAME

echo "=== SonarQube ($KEY)"
if $INLINE; then
  SRC="$REPO" bash -c "$SCAN"
  exit
fi

NETWORK=$(docker network ls --format '{{.Name}}' | grep -m1 'sonarnet$' || true)
VOLUME=$(docker volume ls --format '{{.Name}}' | grep -m1 'sonar_env$' || true)
[[ -n "$NETWORK" && -n "$VOLUME" ]] || { echo "ERROR: DataOpsBackbone stack not running -- run its ./start.sh first"; exit 1; }

docker run --rm --network "$NETWORK" \
  -v "$VOLUME:/sonar:ro" -v "$REPO:/src" -w /src \
  -e H -e KEY -e NAME -e SRC=/src \
  --user root --entrypoint bash "${RUNNER_IMAGE:-brainiac/local-github-runner}" -c "$SCAN"
