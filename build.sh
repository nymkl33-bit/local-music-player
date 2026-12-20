#!/usr/bin/env bash
# Build the APK with only the Android SDK build-tools + a JDK.
# No Gradle, no third-party dependencies.
#
# Env overrides:
#   VERSION_NAME      e.g. 1.0.1   (default: contents of ./VERSION)
#   VERSION_CODE      e.g. 10001   (default: derived from VERSION_NAME)
#   DEFAULT_GITHUB_REPO  owner/repo baked in for update checks
#   KEYSTORE_PATH / KEYSTORE_PASSWORD / KEY_ALIAS / KEY_PASSWORD
#                     release signing; without them a local debug key is used
#   ANDROID_HOME / ANDROID_SDK_ROOT, JAVA_HOME
set -euo pipefail
cd "$(dirname "$0")"

VERSION_NAME="${VERSION_NAME:-$(tr -d ' \n' < VERSION)}"
VERSION_NAME="${VERSION_NAME#v}"
if [ -z "${VERSION_CODE:-}" ]; then
  IFS='.' read -r MA MI PA <<< "$VERSION_NAME"
  VERSION_CODE=$(( ${MA:-1} * 10000 + ${MI:-0} * 100 + ${PA:-0} ))
fi
DEFAULT_GITHUB_REPO="${DEFAULT_GITHUB_REPO:-}"

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
if [ ! -d "$SDK" ]; then echo "Android SDK not found at $SDK (set ANDROID_HOME)"; exit 1; fi
BUILD_TOOLS="$(ls -d "$SDK"/build-tools/*/ | sort -V | tail -1)"
PLATFORM_JAR="$(ls "$SDK"/platforms/*/android.jar | sort -V | tail -1)"
AAPT2="$BUILD_TOOLS/aapt2"; D8="$BUILD_TOOLS/d8"
ZIPALIGN="$BUILD_TOOLS/zipalign"; APKSIGNER="$BUILD_TOOLS/apksigner"
JAVAC="${JAVA_HOME:+$JAVA_HOME/bin/}javac"
KEYTOOL="${JAVA_HOME:+$JAVA_HOME/bin/}keytool"
# d8 / apksigner are shell wrappers that look for `java` on PATH
if [ -n "${JAVA_HOME:-}" ]; then export PATH="$JAVA_HOME/bin:$PATH"; fi

echo ">> Building LocalMusic v$VERSION_NAME (code $VERSION_CODE)"
echo ">> SDK: $SDK  build-tools: $BUILD_TOOLS"

rm -rf build
mkdir -p build/gen build/classes build/dex dist

# Generated BuildInfo (default update repo)
mkdir -p build/gen-src/com/xuetong/localmusic
cat > build/gen-src/com/xuetong/localmusic/BuildInfo.java <<EOF
package com.xuetong.localmusic;
public final class BuildInfo {
    public static final String VERSION_NAME = "$VERSION_NAME";
    public static final String DEFAULT_GITHUB_REPO = "$DEFAULT_GITHUB_REPO";
    private BuildInfo() {}
}
EOF

# Manifest with real version numbers
sed -e "s/__VERSION_CODE__/$VERSION_CODE/" -e "s/__VERSION_NAME__/$VERSION_NAME/" \
  app/AndroidManifest.xml > build/AndroidManifest.xml

"$AAPT2" compile --dir app/res -o build/res.zip
"$AAPT2" link -o build/unsigned.apk \
  -I "$PLATFORM_JAR" \
  --manifest build/AndroidManifest.xml \
  --java build/gen \
  --min-sdk-version 26 --target-sdk-version 34 \
  build/res.zip

find app/src build/gen-src build/gen -name '*.java' > build/sources.txt
"$JAVAC" -encoding UTF-8 -source 17 -target 17 -cp "$PLATFORM_JAR" \
  -d build/classes @build/sources.txt

find build/classes -name '*.class' > build/classes.txt
"$D8" --lib "$PLATFORM_JAR" --min-api 26 --output build/dex @build/classes.txt

cp build/unsigned.apk build/with-dex.apk
(cd build/dex && zip -q ../with-dex.apk classes.dex)
"$ZIPALIGN" -f 4 build/with-dex.apk build/aligned.apk

if [ -n "${KEYSTORE_PATH:-}" ]; then
  KS="$KEYSTORE_PATH"; KS_PASS="${KEYSTORE_PASSWORD:?}"; ALIAS="${KEY_ALIAS:?}"; KEY_PASS="${KEY_PASSWORD:-$KS_PASS}"
else
  KS="build/debug.keystore"; KS_PASS="android"; ALIAS="androiddebugkey"; KEY_PASS="android"
  if [ ! -f "$KS" ]; then
    "$KEYTOOL" -genkeypair -keystore "$KS" -storepass "$KS_PASS" -keypass "$KEY_PASS" \
      -alias "$ALIAS" -keyalg RSA -keysize 2048 -validity 10000 \
      -dname "CN=LocalMusic Debug" >/dev/null 2>&1
  fi
  echo "!! No KEYSTORE_PATH set: signed with a throwaway debug key."
  echo "!! Updates only install over an APK signed with the SAME key."
fi

OUT="dist/LocalMusic-v$VERSION_NAME.apk"
"$APKSIGNER" sign --ks "$KS" --ks-pass "pass:$KS_PASS" \
  --ks-key-alias "$ALIAS" --key-pass "pass:$KEY_PASS" \
  --out "$OUT" build/aligned.apk
"$APKSIGNER" verify --print-certs "$OUT" | head -3
echo ">> Done: $OUT"
ls -lh "$OUT"
