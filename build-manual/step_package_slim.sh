#!/bin/bash
# Slim repack of gen-4: identical contents/version to step_package.sh output,
# but the native .so is stored DEFLATE-compressed (manifest carries
# android:extractNativeLibs="true" via merged-manifest-slim.xml -> base-slim.apk),
# so Android extracts the library at install time.
set -e
export JAVA_HOME=~/workspace/toolchain/jdk17; export PATH=$JAVA_HOME/bin:$PATH
BT=~/workspace/toolchain/android-sdk/build-tools/37.0.0
M=~/workspace/hive-src/manual
SO=~/workspace/hive-src/repo/src-tauri/target/aarch64-linux-android/release/libmulti_agent_account_manager_lib.so
W=$M/pkg-slim; rm -rf $W; mkdir -p $W/lib/arm64-v8a
cp $M/reswork/base-slim.apk $W/unsigned.apk
cp $M/dex/classes*.dex $W/
cp $SO $W/lib/arm64-v8a/
cd $W
zip -q unsigned.apk lib/arm64-v8a/libmulti_agent_account_manager_lib.so
zip -q unsigned.apk classes*.dex
$BT/zipalign -f -p 4 unsigned.apk aligned.apk
# Signing: provide YOUR OWN keystore via env vars (never commit it):
#   HIVE_KEYSTORE=/path/to/your.jks HIVE_KS_PASS=... HIVE_KEY_ALIAS=...
MODKEY_PASS=${HIVE_KS_PASS:?set HIVE_KS_PASS}
export MODKEY_PASS
$BT/apksigner sign --ks ${HIVE_KEYSTORE:?set HIVE_KEYSTORE} --ks-key-alias ${HIVE_KEY_ALIAS:-modkey} \
  --ks-pass env:MODKEY_PASS --key-pass env:MODKEY_PASS \
  --v2-signing-enabled true --v3-signing-enabled true \
  --out $W/hive-source-slim.apk aligned.apk
echo "== verify =="
$BT/apksigner verify --verbose $W/hive-source-slim.apk | head -8
echo "== badging =="
$BT/aapt2 dump badging $W/hive-source-slim.apk | head -4
cp $W/hive-source-slim.apk ~/workspace/hive-src/output/hive-source-slim.apk
ls -la ~/workspace/hive-src/output/; md5sum ~/workspace/hive-src/output/hive-source-slim.apk
