#!/usr/bin/env bash
# Negative tests for check-fork-identity.sh F0 upload boundary:
# any upload-artifact of outputs/apk/{release,debug} (any name) must fail.
set -uo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
TMP="$(mktemp -d)"; trap 'rm -rf "$TMP"' EXIT
fails=0
setup() { # fresh minimal tree the checker reads
  rm -rf "$TMP/tree"; mkdir -p "$TMP/tree"
  (cd "$ROOT" && cp --parents -r FORK.md app/build.gradle.kts \
    app/src/main/AndroidManifest.xml tools/ci/check-apk-update-compatibility.sh \
    app/src/main/java/com/wangzan101/mika/about/Releases.kt \
    app/src/main/java/com/wangzan101/mika/about/MikaLinks.kt \
    .github/workflows/ci.yml "$TMP/tree/")
}
expect() { # $1 label, $2 want-exit(0|nonzero)
  if bash "$ROOT/tools/ci/check-fork-identity.sh" "$TMP/tree" >"$TMP/out" 2>&1; then got=0; else got=1; fi
  if [[ "$got" == "$2" ]]; then echo "ok: $1 (exit=$got)"; else
    echo "FAIL: $1 want exit-class $2 got $got"; cat "$TMP/out"; fails=$((fails+1)); fi
}
inject() { cat >> "$TMP/tree/.github/workflows/ci.yml"; }

setup; expect "baseline clean tree passes" 0

setup; inject <<'EOF'
      - name: Innocent name
        uses: actions/upload-artifact@v7
        with:
          name: totally-not-signed
          path: app/build/outputs/apk/release/*.apk
EOF
expect "release upload under new name barred" 1

setup; inject <<'EOF'
      - name: Whatever
        uses: actions/upload-artifact@v7
        with:
          name: x
          path: app/build/outputs/apk/debug/*.apk
EOF
expect "debug upload barred" 1

setup; inject <<'EOF'
      - name: Multiline path
        uses: actions/upload-artifact@v7
        with:
          name: x
          path: |
            app/build/test-results/
            app/build/outputs/apk/release/app-universal-unsigned.apk
EOF
expect "multiline release (unsigned) path barred" 1

setup; inject <<'EOF'
      - name: Debug apk elsewhere
        uses: actions/upload-artifact@v7
        with:
          name: x
          path: dist/app-debug.apk
EOF
expect "debug .apk outside outputs barred" 1

setup; mkdir -p "$TMP/tree/.github/workflows"
cat > "$TMP/tree/.github/workflows/other.yml" <<'EOF'
jobs:
  x:
    steps:
      - uses: actions/upload-artifact@v7
        with:
          name: sneaky
          path: app/build/outputs/apk/debug/app-debug.apk
EOF
expect "other workflow file also scanned" 1

setup; inject <<'EOF'
      - name: Reports only
        uses: actions/upload-artifact@v7
        with:
          name: reports
          path: app/build/reports/tests/testDebugUnitTest
EOF
expect "non-APK upload still allowed" 0

[[ $fails -eq 0 ]] || { echo "test-check-fork-identity: $fails failure(s)"; exit 1; }
echo "test-check-fork-identity: all cases pass"
