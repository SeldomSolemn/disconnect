#!/usr/bin/env bash
# Builds and signs the Android app without Gradle: aapt2 -> javac -> d8 -> zipalign -> apksigner.
#   ./build.sh            -> build/qwen-chat-<version>.apk   (intermediate files: build/work)
# Needs the Java compiler and Android SDK named in env.sh. The signing key is created on the first
# build in QWEN_CHAT_KEYDIR (default ~/.config/qwen-chat/android) and kept outside the repo; every later version must be signed with the same key or Android
# refuses to install it over the old one.
set -euo pipefail
cd "$(dirname "$(readlink -f "$0")")"
source ./env.sh
[ -x "$JAVA_HOME/bin/javac" ] || { echo "No Java compiler: set JAVA_HOME to a JDK 17 or newer"; exit 1; }
[ -f "$PLATFORM_JAR" ] && [ -x "$BUILD_TOOLS/aapt2" ] || { echo "Android SDK parts are missing under $ANDROID_SDK_ROOT"; exit 1; }
(cd libs && sha256sum -c --quiet SHA256SUMS) || { echo "A library in libs/ does not match its recorded checksum."; exit 1; }

MIN_SDK=26      # Android 8.0
TARGET_SDK=34
NAME=$(sed -n 's/.*NAME = "\(.*\)";/\1/p' src/local/qwenchat/Version.java)
CODE=$(sed -n 's/.*CODE = \([0-9]*\);/\1/p' src/local/qwenchat/Version.java)
DIST=build
OUT=$DIST/work
rm -rf "$OUT"; mkdir -p "$OUT/gen" "$OUT/classes" "$OUT/dex"

RES=res; LINK_EXTRA=(); SUFFIX=""
if [ -n "${QWEN_CHAT_TEST_CA:-}" ]; then
  # Test build, never for the phone: debuggable, and it also trusts the one certificate authority
  # given here, so the HTTPS and client-certificate path can be tried against a throwaway server.
  RES="$OUT/res-test"; cp -r res "$RES"; mkdir -p "$RES/raw"; cp "$QWEN_CHAT_TEST_CA" "$RES/raw/test_ca.pem"
  sed -i 's|</network-security-config>|    <debug-overrides><trust-anchors><certificates src="@raw/test_ca" /></trust-anchors></debug-overrides>\n</network-security-config>|' "$RES/xml/network_security_config.xml"
  LINK_EXTRA=(--debug-mode); SUFFIX="-test"
fi

KEYDIR="${QWEN_CHAT_KEYDIR:-$HOME/.config/qwen-chat/android}"
KS="$KEYDIR/signing.p12"; KSPASS="$KEYDIR/signing.pass"
if [ ! -f "$KS" ]; then
  mkdir -p "$KEYDIR"; chmod 700 "$KEYDIR"
  (umask 077; head -c 24 /dev/urandom | base64 | tr -d '/+=' > "$KSPASS")
  keytool -genkeypair -keystore "$KS" -storetype PKCS12 -storepass:file "$KSPASS" -alias app \
    -keyalg RSA -keysize 3072 -validity 10950 -dname "CN=qwen-chat app signing" >/dev/null 2>&1
  chmod 600 "$KS"
  echo "created the signing key: $KS (keep a copy; updates must be signed with it)"
fi

aapt2 compile --dir "$RES" -o "$OUT/res.zip"
aapt2 link -o "$OUT/unsigned.apk" -I "$PLATFORM_JAR" --manifest AndroidManifest.xml --java "$OUT/gen" \
  --min-sdk-version "$MIN_SDK" --target-sdk-version "$TARGET_SDK" --version-code "$CODE" --version-name "$NAME" \
  "${LINK_EXTRA[@]}" "$OUT/res.zip"
find src "$OUT/gen" -name '*.java' > "$OUT/sources.txt"
javac -source 8 -target 8 -Xlint:-options -Xlint:deprecation -encoding UTF-8 \
  -bootclasspath "$PLATFORM_JAR:$BUILD_TOOLS/core-lambda-stubs.jar" -classpath "$(ls libs/*.jar | tr '\n' ':')" -d "$OUT/classes" @"$OUT/sources.txt"
find "$OUT/classes" -name '*.class' > "$OUT/classes.txt"
d8 --release --min-api "$MIN_SDK" --lib "$PLATFORM_JAR" --output "$OUT/dex" @"$OUT/classes.txt" libs/*.jar
python3 check-api.py "$OUT/dex/classes.dex" "$ANDROID_SDK_ROOT/platforms/android-36/data/api-versions.xml" "$MIN_SDK"
(cd "$OUT/dex" && zip -q -X ../unsigned.apk classes.dex)
# data files the libraries read at run time (the Markdown parser's list of HTML entities)
mkdir -p "$OUT/libres"
for jar in libs/*.jar; do unzip -q -o "$jar" -x 'META-INF/*' '*.class' -d "$OUT/libres" 2>/dev/null || true; done
(cd "$OUT/libres" && find . -type f | sed 's|^\./||' | sort > ../libres.txt && [ ! -s ../libres.txt ] || zip -q -X ../unsigned.apk -@ < ../libres.txt)
zipalign -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"
APK="$DIST/qwen-chat-$NAME$SUFFIX.apk"
apksigner sign --ks "$KS" --ks-pass "file:$KSPASS" --ks-key-alias app --out "$APK" "$OUT/aligned.apk"
apksigner verify "$APK"
rm -f "$APK.idsig"
echo "built $APK ($(du -h "$APK" | cut -f1), version $NAME, code $CODE)"
