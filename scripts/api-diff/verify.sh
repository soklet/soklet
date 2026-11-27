#!/bin/sh

set -eu

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd -P)
PROJECT_ROOT=$(CDPATH= cd -- "$SCRIPT_DIR/../.." && pwd -P)
MAVEN_EXECUTABLE=${SOKLET_API_DIFF_MAVEN:-mvn}
NODE_EXECUTABLE=${SOKLET_API_DIFF_NODE:-node}
usage() { echo "Usage: scripts/api-diff/verify.sh [--historical-3.5.1]" >&2; exit 64; }
[ "$#" -le 1 ] || usage
case "${1:-}" in
  '') set -- ;;
  --historical-3.5.1) set -- "-Dsoklet.apiDiff.baseline=3.5.1" ;;
  *) usage ;;
esac

(
  cd "$PROJECT_ROOT"
  "$MAVEN_EXECUTABLE" -B -ntp \
    -Papi-diff "$@" \
    -Dgpg.skip=true \
    -Dmaven.javadoc.skip=true \
    -DskipTests \
    clean package \
    com.github.siom79.japicmp:japicmp-maven-plugin:0.26.2:cmp@mcp-api-diff \
    com.github.siom79.japicmp:japicmp-maven-plugin:0.26.2:cmp@mcp-api-freeze \
    org.apache.maven.plugins:maven-help-plugin:3.5.2:evaluate \
    -Dexpression=soklet.apiDiff.baseline -Doutput=target/japicmp/baseline-version.txt
)

BASELINE=$(cat "$PROJECT_ROOT/target/japicmp/baseline-version.txt")

RAW_REPORT="$PROJECT_ROOT/target/japicmp/mcp-api-diff.xml"
FULL_REPORT="$PROJECT_ROOT/target/japicmp/mcp-api-freeze.xml"
GENERATED_SET="$PROJECT_ROOT/target/japicmp/mcp-api-diff.incompatibilities.jsonl"

[ -f "$FULL_REPORT" ] || {
  echo "Missing full API compatibility report: $FULL_REPORT" >&2
  exit 1
}

"$NODE_EXECUTABLE" "$SCRIPT_DIR/japicmp-symbols.mjs" --verify-report-pair \
  "$RAW_REPORT" "$FULL_REPORT" "$BASELINE"

"$NODE_EXECUTABLE" "$SCRIPT_DIR/japicmp-symbols.mjs" --extract \
  "$RAW_REPORT" "$GENERATED_SET"
if [ "$BASELINE" = "3.5.1" ]; then
  "$NODE_EXECUTABLE" "$SCRIPT_DIR/japicmp-symbols.mjs" --verify \
    "$RAW_REPORT" "$PROJECT_ROOT/api/mcp/current-incompatibilities.jsonl"
else
  "$NODE_EXECUTABLE" "$SCRIPT_DIR/summarize.mjs" --since "$BASELINE" \
    "$GENERATED_SET" "$PROJECT_ROOT/target/japicmp/api-diff-summary.md"
fi
