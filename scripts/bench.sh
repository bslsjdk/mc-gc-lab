#!/usr/bin/env bash
# Local benchmark run with an explicit allocation budget.
set -euo pipefail
budget="${1:-0}"
gradle --no-daemon bench -PgclabBudget="$budget"
