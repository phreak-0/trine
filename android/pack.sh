#!/bin/bash
# Builds the APK without the Android SDK.
# usage: ANDROID_JAR=.. DX=<compiled dx classes> APKSIG=<compiled apksig classes> pack.sh out.apk versionCode versionName
set -e; unset JAVA_TOOL_OPTIONS _JAVA_OPTIONS; here=$(cd "$(dirname "$0")"; pwd); w=$(mktemp -d); trap 'rm -rf "$w"' EXIT
mkdir "$w/c" "$w/s"
javac -nowarn -source 8 -target 8 -bootclasspath "$ANDROID_JAR" -d "$w/c" "$here"/app/src/main/java/app/trine/*.java 2>&1 | grep -v '^warning\|^Note\|warnings\?$' || true
if grep -rlq LambdaMetafactory "$w/c"; then echo "lambdas are not supported by this build"; exit 1; fi
java -cp "$DX" com.android.dx.command.Main --dex --min-sdk-version=26 --output="$w/classes.dex" "$w/c"
python3 "$here/pack.py" "$ANDROID_JAR" "$w/classes.dex" "$w/raw.apk" "$2" "$3"
javac -cp "$APKSIG" -d "$w/s" "$here/Sign.java"; java -cp "$APKSIG:$w/s" Sign "$here/app/personal.jks" "$w/raw.apk" "$1"
