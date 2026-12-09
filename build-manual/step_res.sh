#!/bin/bash
set -e
BT=~/workspace/toolchain/android-sdk/build-tools/37.0.0
AJAR=~/workspace/toolchain/android-sdk/platforms/android-37.0/android.jar
G=~/workspace/hive-src/repo/src-tauri/gen/android
M=~/workspace/hive-src/manual
W=$M/reswork
python3 $M/prep_res.py > $W-prep.log 2>&1 || mkdir -p $W
mkdir -p $W; python3 $M/prep_res.py > $W/prep.log; tail -1 $W/prep.log
rm -rf $W/flats $W/gen; mkdir -p $W/flats $W/gen
FLATS=""
for d in $W/src-res/r*/; do
  n=$(basename $d)
  $BT/aapt2 compile --dir "$d" -o $W/flats/$n.zip >/dev/null 2>$W/c-$n.err || { echo "COMPILE FAIL $d"; head -5 $W/c-$n.err; exit 1; }
  FLATS="$FLATS $W/flats/$n.zip"
done
echo "compiled: $(echo $FLATS | wc -w) res dirs"
link_pkg() { # $1 pkg, $2 outdir, $3 apkout
  mkdir -p "$2"
  $BT/aapt2 link -o "$3" --manifest $M/merged-manifest.xml -I $AJAR \
    --java "$2" --custom-package "$1" \
    --min-sdk-version 24 --target-sdk-version 37 \
    --version-code 5005 --version-name 0.5.5-hive \
    -A $G/app/src/main/assets --auto-add-overlay $FLATS 2>$W/link-$1.err || { echo "LINK FAIL $1"; head -15 $W/link-$1.err; exit 1; }
}
link_pkg mod.ldjx.accountmanager $W/gen/app $W/base.apk
echo "link app OK"
# R for every AAR package + plugin/lib packages (binary library code references its own R)
PKGS=$(for f in $M/aar/*/AndroidManifest.xml; do grep -o 'package="[^"]*"' $f | head -1 | sed 's/package="//;s/"//'; done | sort -u)
PKGS="$PKGS app.tauri.notification com.ldjx.accountmanager app.tauri"
for p in $PKGS; do
  [ "$p" = "mod.ldjx.accountmanager" ] && continue
  link_pkg "$p" "$W/gen/$p" "$W/tmp.apk"
done
echo "R generated for: $(find $W/gen -name R.java | wc -l) packages"
grep -rn "ic_transparent" $W/gen/app.tauri.notification/ | head -1
$BT/aapt2 dump resources $W/base.apk 2>/dev/null | grep -B0 -A1 "drawable/ic_transparent" | head -3
