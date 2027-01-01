#!/usr/bin/env bash
# Signs an unsigned release APK from CI with the maintainer's key, which never leaves this computer.
# Usage: mobile/scripts/sign-android.sh unsigned.apk signed.apk
set -euo pipefail
keys="$HOME/.tide/android-signing.properties"
sdk="${ANDROID_HOME:-$HOME/AndroidSdk}"
tools=$(ls -d "$sdk"/build-tools/* | sort -V | tail -1)
store=$(sed -n 's/^storeFile=//p' "$keys")
TIDE_KEY_PASSWORD=$(sed -n 's/^password=//p' "$keys"); export TIDE_KEY_PASSWORD
"$tools"/zipalign* -P 16 -f 4 "$1" "$2"
java -Xmx256m -jar "$tools/lib/apksigner.jar" sign --ks "$store" --ks-key-alias tide --ks-pass env:TIDE_KEY_PASSWORD --key-pass env:TIDE_KEY_PASSWORD "$2"
java -Xmx256m -jar "$tools/lib/apksigner.jar" verify "$2" && echo "Signed: $2"
