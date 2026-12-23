#!/usr/bin/env bash
set -euo pipefail

if [[ $# -ne 3 ]]; then
  echo "Usage: $0 <older-project-signed.apk> <newer-project-signed.apk> <debug-apk>" >&2
  exit 2
fi

older_apk=$1
newer_apk=$2
debug_apk=$3

# Pinned identity of the Manus already installed on the owner's device (FORK.md).
# Comparing the two CI-built APKs only with each other is tautological: a wrong
# key in the MUSE_MANUS_* secrets would pass and still not update in place.
EXPECTED_CERT_SHA256="2606cffcbb001a8d63b0f64eaad713cc4f537ec6389de8cdd0a921838822f855"
EXPECTED_APPLICATION_ID="com.darlisonfarich.musemanus"

# CI runners keep apksigner/apkanalyzer under the SDK, not on PATH.
for tool in apksigner apkanalyzer; do
  if ! command -v "$tool" >/dev/null; then
    for cand in "${ANDROID_HOME:-}"/build-tools/*/"$tool" "${ANDROID_SDK_ROOT:-}"/build-tools/*/"$tool" "${ANDROID_HOME:-}"/cmdline-tools/latest/bin/"$tool"; do
      [[ -x "$cand" ]] && { export PATH="$(dirname "$cand"):$PATH"; break; }
    done
  fi
done

for apk in "$older_apk" "$newer_apk" "$debug_apk"; do
  [[ -f "$apk" ]] || { echo "APK not found: $apk" >&2; exit 1; }
done

cert_digest() {
  apksigner verify --print-certs "$1" \
    | sed -n 's/^Signer #1 certificate SHA-256 digest: //p' \
    | head -n 1
}

version_code() {
  apkanalyzer manifest version-code "$1"
}

application_id() {
  apkanalyzer manifest application-id "$1"
}

for apk in "$older_apk" "$newer_apk"; do
  actual_id=$(application_id "$apk")
  [[ "$actual_id" == "$EXPECTED_APPLICATION_ID" ]] || {
    echo "applicationId mismatch in $apk: '$actual_id' != '$EXPECTED_APPLICATION_ID'" >&2
    exit 1
  }
done

older_cert=$(cert_digest "$older_apk")
newer_cert=$(cert_digest "$newer_apk")
debug_cert=$(cert_digest "$debug_apk")
[[ -n "$older_cert" && "$older_cert" == "$newer_cert" ]] || {
  echo "Project-signed APK certificates do not match" >&2
  exit 1
}
[[ "$newer_cert" == "$EXPECTED_CERT_SHA256" ]] || {
  echo "Signer certificate is not the pinned Manus certificate: $newer_cert != $EXPECTED_CERT_SHA256" >&2
  exit 1
}
[[ -n "$debug_cert" && "$debug_cert" != "$newer_cert" ]] || {
  echo "Expected debug APK to have a different certificate" >&2
  exit 1
}

older_version=$(version_code "$older_apk")
newer_version=$(version_code "$newer_apk")
[[ "$older_version" =~ ^[0-9]+$ && "$newer_version" =~ ^[0-9]+$ ]] || {
  echo "Could not read APK version codes" >&2
  exit 1
}
(( newer_version > older_version )) || {
  echo "Newer APK version code ($newer_version) must exceed older ($older_version)" >&2
  exit 1
}

echo "Compatible update candidate: same SHA-256 signer $newer_cert; versionCode $older_version -> $newer_version."
echo "Rollback candidate: installing versionCode $older_version over $newer_version is a downgrade and Android rejects it without an explicit downgrade override."
echo "Certificate-mismatch candidate: debug signer differs; Android rejects an update across signing certificates."
echo "Metadata only: this check does not perform PackageInstaller/device installation or prove data retention."
