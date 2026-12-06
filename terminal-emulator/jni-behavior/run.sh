#!/data/data/com.termux/files/usr/bin/bash
# Device-side behavior probe for the Java<->native PTY boundary.
#
# Builds the terminal-emulator native lib and classes, compiles the harness, dexes it,
# then runs it under app_process against the real libtermux.so.
#
#   ./terminal-emulator/jni-behavior/run.sh
#   CHECKJNI=1 ./terminal-emulator/jni-behavior/run.sh   # setprop debug.checkjni=1 for the run
#
# Requires: Termux with NDK 30.0.15729638, Android SDK build-tools (d8), root for su.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
MODULE="$(cd "$HERE/.." && pwd)"
REPO="$(cd "$MODULE/.." && pwd)"

SDK="$(sed -n 's/^sdk.dir=//p' "$REPO/local.properties")"
[ -n "$SDK" ] || { echo "sdk.dir missing in $REPO/local.properties" >&2; exit 2; }
ANDROID="$SDK/platforms/android-36/android.jar"
# Some build-tools d8 versions silently produce nothing on this host (36.0.0 observed);
# keep trying newest-first until a classes.dex actually appears.
dex_classes() {
  local out="$1" candidate
  rm -rf "$out"
  mkdir -p "$out"
  for candidate in $(ls -d "$SDK"/build-tools/*/d8 2>/dev/null | sort -V -r); do
    "$candidate" --lib "$ANDROID" --min-api 26 --output "$out" "$WORK"/app/com/termux/terminal/*.class
    [ -f "$out/classes.dex" ] && return 0
  done
  return 1
}

cd "$REPO"
./gradlew :terminal-emulator:externalNativeBuildDebug :terminal-emulator:compileDebugJavaWithJavac \
    --offline -q -PndkVersion=30.0.15729638

CLASSES="$MODULE/build/intermediates/javac/debug/compileDebugJavaWithJavac/classes"
LIB="$(find "$MODULE/build/intermediates/cxx/Debug" -path '*/arm64-v8a/libtermux.so' 2>/dev/null | head -1)"
[ -f "$CLASSES/com/termux/terminal/JNI.class" ] || { echo "JNI.class missing" >&2; exit 2; }
[ -n "$LIB" ] && [ -f "$LIB" ] || { echo "arm64-v8a libtermux.so missing" >&2; exit 2; }

WORK="$HERE/.work"
rm -rf "$WORK"
mkdir -p "$WORK/app"
javac -source 8 -target 8 -cp "$CLASSES:$ANDROID" -d "$WORK/app" \
    $(find "$HERE/src" -name '*.java')
cp "$CLASSES/com/termux/terminal/JNI.class" "$WORK/app/com/termux/terminal/"
dex_classes "$WORK/dexout" || { echo "no working d8 produced classes.dex" >&2; exit 2; }
cp "$WORK/dexout/classes.dex" "$WORK/classes.dex"
cp "$LIB" "$WORK/libtermux.so"

RUN="cd '$WORK' && CLASSPATH=classes.dex LD_LIBRARY_PATH='$WORK' /system/bin/app_process /system/bin com.termux.terminal.JniBehaviorHarness"

if [ "${CHECKJNI:-0}" = "1" ]; then
  if [ "$(id -u)" = "0" ]; then
    bash -c "setprop debug.checkjni 1; $RUN; rc=\$?; setprop debug.checkjni 0; exit \$rc"
  else
    su -c "setprop debug.checkjni 1; $RUN; rc=\$?; setprop debug.checkjni 0; exit \$rc"
  fi
else
  if [ "$(id -u)" = "0" ]; then
    bash -c "$RUN"
  else
    su -c "$RUN"
  fi
fi