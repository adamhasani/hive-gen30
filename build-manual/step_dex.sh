#!/bin/bash
set -e
export JAVA_HOME=~/workspace/toolchain/jdk17
export PATH=$JAVA_HOME/bin:$PATH
BT=~/workspace/toolchain/android-sdk/build-tools/37.0.0
M=~/workspace/hive-src/manual
cd $M/classes && ~/workspace/toolchain/jdk17/bin/jar cf $M/app-classes.jar . && cd $M
rm -rf $M/dex; mkdir -p $M/dex
INPUTS="$M/app-classes.jar"
for j in $M/deps/*.jar $M/aar/*/classes.jar; do INPUTS="$INPUTS $j"; done
$BT/d8 --min-api 24 --output $M/dex $INPUTS 2>$M/d8.err || { echo D8 FAIL; head -20 $M/d8.err; exit 1; }
echo "d8 OK:"; ls -la $M/dex/
