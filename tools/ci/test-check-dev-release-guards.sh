#!/usr/bin/env bash
set -euo pipefail
root="$(cd "$(dirname "$0")/../.." && pwd)"
bash "$root/tools/ci/check-dev-release-guards.sh" "$root"
echo "test-check-dev-release-guards: OK"
