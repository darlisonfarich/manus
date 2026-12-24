#!/usr/bin/env bash
# Release Dev/Dev2: suíte inteira do app, PairingRescueTest incluso, secrets DEV
# separados da produção, e build sem secrets não assina com debug em silêncio.
set -euo pipefail
cd "${1:-$(dirname "$0")/../..}"
fail() { echo "dev-release-guards: $1" >&2; exit 1; }

wf=.github/workflows/dev-release.yml
gradle=app/build.gradle.kts
[[ -f "$wf" ]] || fail "$wf missing"
[[ -f "$gradle" ]] || fail "$gradle missing"

grep -q -- '--tests' "$wf" && fail "dev-release.yml still filters unit tests with --tests"
grep -q 'VirtualLaunchGuardTest' "$wf" && fail "dev-release.yml still names VirtualLaunchGuardTest as the only suite"
grep -q ':app:${{ steps.meta.outputs.test_task }}' "$wf" || fail "dev-release.yml does not run the full app unit suite"
grep -q 'testDebugUnitTest' "$wf" || fail "dev-release.yml test_task is not testDebugUnitTest"
grep -q './gradlew --stop' "$wf" || fail "dev-release.yml does not stop the Kotlin daemon between the suite and the variant compile"
python3 - <<'PY' || fail "dev-release.yml still compiles the variant in the same Gradle run as the unit suite"
from pathlib import Path
text = Path(".github/workflows/dev-release.yml").read_text()
for line in text.splitlines():
    if "test_task" in line and "compile_task" in line and "gradlew" in line:
        raise SystemExit("suite and variant compile share one gradlew invocation")
print("suite and variant compile: separate")
PY

grep -q 'MUSE_MANUS_DEV_KEYSTORE_B64' "$wf" || fail "dev-release.yml does not read MUSE_MANUS_DEV_* secrets"
grep -q 'b9f6be7f270ef124a867b2b7f6ac04cfe1d1bb874e35454c10bd7ca0f875dfc3' "$wf" || fail "DEV cert pin missing"
grep -q '2606cffcbb001a8d63b0f64eaad713cc4f537ec6389de8cdd0a921838822f855' "$wf" && fail "dev-release.yml pins the production cert"
grep -q 'abortando sem fallback debug' "$wf" || fail "dev-release.yml does not fail closed without signing secrets"

grep -q 'MUSE_MANUS_DEV_KEYSTORE_FILE' "$gradle" || fail "gradle does not read DEV signing env"
grep -q 'signingConfigs.create("devProject")' "$gradle" || fail "DEV signingConfig missing"
python3 - <<'PY' || fail "dev/dev2/release still fall back to the debug certificate"
from pathlib import Path
text = Path("app/build.gradle.kts").read_text()
# Isolate each named build type block roughly by create("name") / getByName.
for name in ("dev", "dev2", "release"):
    if f'getByName("{name}").signingConfig = signingConfigs.getByName("debug")' in text:
        raise SystemExit(f"{name} signs with debug")
    if f'create("{name}")' in text:
        start = text.index(f'create("{name}")')
        chunk = text[start:start+800]
        if 'signingConfig = signingConfigs.getByName("debug")' in chunk:
            raise SystemExit(f"{name} block signs with debug")
print("signing fallbacks: OK")
PY

echo "dev-release-guards: OK (full app suite, DEV secrets, no silent debug signing)"
