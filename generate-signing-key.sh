#!/usr/bin/env bash
set -euo pipefail

KEYSTORE_FILE="${1:-gigi-release.jks}"
KEY_ALIAS="${2:-gigi-release}"

if ! command -v keytool >/dev/null 2>&1; then
  echo "keytool not found. Install JDK 21 first." >&2
  exit 1
fi

if [ -e "$KEYSTORE_FILE" ]; then
  echo "Refusing to overwrite existing keystore: $KEYSTORE_FILE" >&2
  exit 1
fi

keytool -genkeypair -v \
  -keystore "$KEYSTORE_FILE" \
  -alias "$KEY_ALIAS" \
  -keyalg RSA -keysize 3072 -validity 10000

base64 < "$KEYSTORE_FILE" | tr -d '\n' > gigi-keystore-base64.txt
printf '\nCreated %s and gigi-keystore-base64.txt\n' "$KEYSTORE_FILE"
echo "Back up the keystore and passwords privately. Never commit either file to GitHub."
echo "Add GitHub Actions secrets: ANDROID_KEYSTORE_BASE64, ANDROID_KEYSTORE_PASSWORD, ANDROID_KEY_ALIAS, ANDROID_KEY_PASSWORD."
