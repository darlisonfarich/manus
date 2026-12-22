#!/usr/bin/env bash
# Negative/positive tests for check-apk-update-compatibility.sh with mocked
# apksigner/apkanalyzer. Fake APK = 3 lines: cert-sha256, versionCode, applicationId.
set -uo pipefail
cd "$(dirname "$0")/../.."
CERT=2606cffcbb001a8d63b0f64eaad713cc4f537ec6389de8cdd0a921838822f855
WRONG=0000000000000000000000000000000000000000000000000000000000000000
TMP=$(mktemp -d); trap 'rm -rf "$TMP"' EXIT
mkdir -p "$TMP/bin"
cat > "$TMP/bin/apksigner" <<'MOCK'
#!/usr/bin/env bash
echo "Signer #1 certificate SHA-256 digest: $(sed -n 1p "${@: -1}")"
MOCK
cat > "$TMP/bin/apkanalyzer" <<'MOCK'
#!/usr/bin/env bash
# apkanalyzer manifest version-code|application-id <apk>
case "$2" in
  version-code) sed -n 2p "$3" ;;
  application-id) sed -n 3p "$3" ;;
  *) exit 2 ;;
esac
MOCK
chmod +x "$TMP/bin/"*
export PATH="$TMP/bin:$PATH"
mk() { printf '%s\n%s\n%s\n' "$2" "$3" "$4" > "$TMP/$1"; }
ID=com.darlisonfarich.musemanus
run() { bash tools/ci/check-apk-update-compatibility.sh "$TMP/$1" "$TMP/$2" "$TMP/$3" >/dev/null 2>&1; }
fails=0
expect() { # name expected(0|1) older newer debug
  run "$3" "$4" "$5"; rc=$?
  if [[ "$2" == 0 && $rc -ne 0 ]] || [[ "$2" == 1 && $rc -eq 0 ]]; then
    echo "FAIL: $1 (rc=$rc, expected $2)"; fails=$((fails+1))
  else echo "ok: $1 (rc=$rc)"; fi
}
mk older.apk "$CERT" 96 "$ID"; mk newer.apk "$CERT" 97 "$ID"; mk debug.apk "$WRONG" 97 "$ID.dev"
expect "happy path pinned cert 96->97" 0 older.apk newer.apk debug.apk
mk badcert.apk "$WRONG" 97 "$ID"
expect "wrong cert rejected" 1 older.apk badcert.apk debug.apk
mk badid.apk "$CERT" 97 com.example.other
expect "wrong applicationId rejected" 1 older.apk badid.apk debug.apk
mk samedebug.apk "$CERT" 97 "$ID"
expect "debug==release cert rejected" 1 older.apk newer.apk samedebug.apk
mk downgrade.apk "$CERT" 96 "$ID"
expect "non-increasing versionCode rejected" 1 older.apk downgrade.apk debug.apk
expect "missing file rejected" 1 older.apk nope.apk debug.apk
[[ $fails -eq 0 ]] || { echo "test-check-compat: $fails failure(s)"; exit 1; }
echo "test-check-compat: all cases pass"
