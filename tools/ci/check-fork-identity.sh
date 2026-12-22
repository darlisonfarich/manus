#!/usr/bin/env bash
# Fork identity lock (F0): fail CI if identity/conventions drift (FORK.md).
set -euo pipefail
cd "${1:-$(dirname "$0")/../..}"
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
# Structural F0 boundary (not name-literal): NO upload-artifact step in ANY
# workflow may upload from outputs/apk/ (release or debug, any artifact name,
# signed or unsigned) nor any *debug*.apk path. Builds may stay in-runner.
python3 - <<'PYEOF' || fail "upload-artifact of APK output present in workflows (F0: no installable artifact upload)"
import glob, re, sys
bad = []
for wf in sorted(glob.glob('.github/workflows/*.yml') + glob.glob('.github/workflows/*.yaml')):
    lines = open(wf).read().splitlines()
    i = 0
    while i < len(lines):
        if 'upload-artifact' in lines[i]:
            indent = len(lines[i]) - len(lines[i].lstrip())
            block = [lines[i]]; j = i + 1
            while j < len(lines):
                l = lines[j]
                if l.strip() and (len(l) - len(l.lstrip())) < indent and l.lstrip().startswith('- '):
                    break
                if l.strip() and (len(l) - len(l.lstrip())) <= indent - 2 and l.lstrip().startswith('- '):
                    break
                block.append(l); j += 1
            text = '\n'.join(block)
            # only the path: value (incl. multiline | block) decides
            m = re.search(r'(?m)^\s*path:\s*(.*)$', text)
            pathval = ''
            if m:
                pathval = m.group(1)
                if pathval.strip() in ('|', '>', '|-', '>-'):
                    rest = text[m.end():].splitlines()
                    pathval = '\n'.join(x for x in rest if x.strip() and not re.match(r'\s*[A-Za-z-]+:', x))
            if re.search(r'outputs/apk/(release|debug)\b', pathval) or re.search(r'debug[^ \n]*\.apk', pathval) or 'outputs/apk/' in pathval:
                bad.append(f"{wf}: upload-artifact path={pathval.strip()!r}")
            i = j
        else:
            i += 1
for b in bad: print('fork-identity: forbidden ' + b, file=sys.stderr)
sys.exit(1 if bad else 0)
PYEOF
echo "fork-identity: OK (applicationId, minSdk=30, versionCode>=97, allowBackup=false, cert pin, FORK.md, no APK-output upload-artifact)"
