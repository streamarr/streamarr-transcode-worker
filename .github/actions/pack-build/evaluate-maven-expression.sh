#!/usr/bin/env bash
set -euo pipefail

expression=${1:?Usage: evaluate-maven-expression.sh <expression>}
cd "${WORKER_CHECKOUT:-$(dirname "$0")/../../..}"

# Maven prints its errors on stdout, which callers capture with $(...), so a
# failed evaluation sends that output to stderr to reach the job log.
status=0
output=$(./mvnw -q help:evaluate "-Dexpression=${expression}" -DforceStdout) || status=$?
if [[ ${status} -ne 0 ]]; then
  printf '%s\n' "${output}" >&2
  exit "${status}"
fi

printf '%s\n' "${output}"
