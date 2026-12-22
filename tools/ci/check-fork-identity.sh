#!/usr/bin/env bash
# Fork identity lock (F0): fail CI if identity/conventions drift (FORK.md).
set -euo pipefail
cd "$(dirname "$0")/../.."
fail() { echo "fork-identity: $1" >&2; exit 1; }
[[ -f FORK.md ]] || fail "FORK.md missing"
grep -q 'applicationId = "com.darlisonfarich.musemanus"' app/build.gradle.kts || fail "applicationId diverged"
grep -Eq 'minSdk = 30([^0-9]|$)' app/build.gradle.kts || fail "minSdk != 30 (fork floor)"
grep -q '?: "97"' app/build.gradle.kts || fail "default versionCode != 97"
grep -q 'code < 97' app/build.gradle.kts || fail "versionCode>=97 guard missing"
grep -q 'android:allowBackup="false"' app/src/main/AndroidManifest.xml || fail "allowBackup != false"
CERT=2606cffcbb001a8d63b0f64eaad713cc4f537ec6389de8cdd0a921838822f855
grep -q "$CERT" tools/ci/check-apk-update-compatibility.sh || fail "pinned cert missing in compat check"
grep -q "$CERT" FORK.md || fail "pinned cert missing in FORK.md"
grep -q 'build-<n>-<sha>' FORK.md || fail "tag convention missing in FORK.md"
grep -q 'muse-manus-<n>-<sha>.apk' FORK.md || fail "asset convention missing in FORK.md"
grep -q 'muse-manus-' app/src/main/java/com/wangzan101/mika/about/Releases.kt || fail "pickAsset fork pattern missing"
grep -q 'darlisonfarich/manus/issues/new' app/src/main/java/com/wangzan101/mika/about/MikaLinks.kt || fail "issue link not fork"
grep -q 'muse-manus-project-signed-release-apk' .github/workflows/ci.yml && fail "signed APK upload present in CI (not deliverable)"
echo "fork-identity: OK (applicationId, minSdk=30, versionCode>=97, allowBackup=false, cert pin, FORK.md, no signed upload)"
