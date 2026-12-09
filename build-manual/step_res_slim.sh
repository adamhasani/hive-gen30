#!/bin/bash
# Slim variant of step_res.sh's app link: same resources/assets/version as
# base.apk, but linked against merged-manifest-slim.xml (extractNativeLibs=true)
# -> reswork/base-slim.apk. Run AFTER step_res.sh (reuses its compiled flats).
set -e
BT=~/workspace/toolchain/android-sdk/build-tools/37.0.0
AJAR=~/workspace/toolchain/android-sdk/platforms/android-37.0/android.jar
G=~/workspace/hive-src/repo/src-tauri/gen/android
M=~/workspace/hive-src/manual
W=$M/reswork
FLATS=""
for f in $W/flats/*.zip; do FLATS="$FLATS $f"; done
[ -n "$FLATS" ] || { echo "no flats - run step_res.sh first"; exit 1; }
$BT/aapt2 link -o "$W/base-slim.apk" --manifest $M/merged-manifest-slim.xml -I $AJAR \
  --java "$W/gen/app" --custom-package mod.ldjx.accountmanager \
  --min-sdk-version 24 --target-sdk-version 37 \
  --version-code 5046 --version-name 0.5.36-hive \
  -A $G/app/src/main/assets --auto-add-overlay $FLATS 2>$W/link-slim.err || { echo "LINK SLIM FAIL"; head -15 $W/link-slim.err; exit 1; }
echo "link slim OK"
$BT/aapt2 dump badging "$W/base-slim.apk" | head -3
