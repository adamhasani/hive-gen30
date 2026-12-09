#!/bin/bash
set -e
export JAVA_HOME=~/workspace/toolchain/jdk17
M=~/workspace/hive-src/manual
T=~/workspace/toolchain/cargo/registry/src/index.crates.io-1949cf8c6b5b557f
G=~/workspace/hive-src/repo/src-tauri/gen/android
AJAR=~/workspace/toolchain/android-sdk/platforms/android-37.0/android.jar
CP="$AJAR"
for j in $M/deps/*.jar $M/aar/*/classes.jar; do CP="$CP:$j"; done
SRC=""
for d in $G/app/src/main/java \
         $T/tauri-2.12.6/mobile/android/src/main/java \
         ~/workspace/hive-src/repo/src-tauri/plugins/account-session/android/src/main/java \
         $T/tauri-plugin-notification-2.8.1/android/src/main/java; do
  SRC="$SRC $(find $d -name '*.kt' -o -name '*.java')"
done
SRC="$SRC $(find $M/reswork/gen -name 'R.java') $M/gensrc/mod/ldjx/accountmanager/BuildConfig.java $M/gensrc/app/tauri/BuildConfig.java"
echo "sources: $(echo $SRC | wc -w) files"
rm -rf $M/classes; mkdir -p $M/classes
JAVA_OPTS="-Xmx3g" ~/workspace/toolchain/kotlinc/bin/kotlinc \
  -jvm-target 1.8 -nowarn -d $M/classes -cp "$CP" $SRC 2>$M/kotlinc.err || { echo KOTLINC FAIL; grep -m10 "error:" $M/kotlinc.err; exit 1; }
echo "kotlinc OK: $(find $M/classes -name '*.class' | wc -l) classes"
# javac step (gen-7.1 fix): kotlinc uses .java sources (aapt2-generated R.java +
# BuildConfig.java) for symbol resolution only and emits NO bytecode for them.
# Without this step the DEX defines zero R classes -> NoClassDefFoundError
# (androidx/appcompat/R$attr) in Activity.onCreate -> instant FC on open.
JAVAC_CP="$AJAR:$M/classes"
for j in $M/deps/*.jar $M/aar/*/classes.jar; do JAVAC_CP="$JAVAC_CP:$j"; done
$JAVA_HOME/bin/javac -source 8 -target 8 -nowarn -cp "$JAVAC_CP" -d $M/classes \
  $(find $M/reswork/gen -name 'R.java') \
  $M/gensrc/mod/ldjx/accountmanager/BuildConfig.java \
  $M/gensrc/app/tauri/BuildConfig.java 2>$M/javac.err || { echo JAVAC FAIL; head -20 $M/javac.err; exit 1; }
echo "javac OK: $(find $M/classes -name 'R$*.class' -o -name 'R.class' | wc -l) R class files, $(find $M/classes -name 'BuildConfig.class' | wc -l) BuildConfig classes"
