#!/usr/bin/env bash
# Prints the tools of the phone's model as JSON, as the app that ./build.sh built offers them: the file that
# `host_test --tools MODEL.gguf N_CTX TOOLS.json tests/tool-requests.txt` reads.
#   tests/tools-json.sh > /tmp/tools.json        every tool but the two that need notification access
#   tests/tools-json.sh all > /tmp/tools.json    with read_messages and reply_message
# Needs a phone or an emulator that adb reaches. Nothing is installed on it: the app's code is run there from
# /data/local/tmp, by app_process, because the list is made with Android's own JSON classes.
set -euo pipefail
cd "$(dirname "$(readlink -f "$0")")/.."
source ./env.sh
NAME=$(sed -n 's/.*NAME = "\(.*\)";/\1/p' src/com/seldomsolemn/disconnect/Version.java)
APK=build/disconnect-$NAME.apk
[ -f "$APK" ] && [ -d build/work/classes ] || { echo "Build the app first: ./build.sh" >&2; exit 1; }
OUT=build/work/tools-json
rm -rf "$OUT"; mkdir -p "$OUT/classes"
javac -source 8 -target 8 -Xlint:-options -encoding UTF-8 -bootclasspath "$PLATFORM_JAR" -classpath build/work/classes \
  -d "$OUT/classes" tests/ToolsDump.java
d8 --min-api 26 --lib "$PLATFORM_JAR" --classpath build/work/classes --output "$OUT" "$OUT/classes/com/seldomsolemn/disconnect/ToolsDump.class"
adb push "$OUT/classes.dex" /data/local/tmp/disconnect-tools.dex >/dev/null 2>&1
adb push "$APK" /data/local/tmp/disconnect-tools.apk >/dev/null 2>&1
adb shell "CLASSPATH=/data/local/tmp/disconnect-tools.dex:/data/local/tmp/disconnect-tools.apk app_process / com.seldomsolemn.disconnect.ToolsDump ${1:-}"
adb shell rm -f /data/local/tmp/disconnect-tools.dex /data/local/tmp/disconnect-tools.apk
