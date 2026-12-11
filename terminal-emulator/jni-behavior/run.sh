#!/data/data/com.termux/files/usr/bin/bash
# Device-side behavior probe for the Java<->native PTY boundary.
set -euo pipefail

HARNESS_NAME="jni-behavior"
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$SCRIPT_DIR/../.." && pwd)"
source "$REPO/terminal-emulator/session-art-behavior/host-test-common.sh"
th_harness_init "$HARNESS_NAME"
CANARY_CLASS=com.termux.terminal.HarnessCanary
MAIN_CLASS=com.termux.terminal.JniBehaviorHarness

if [[ $# -gt 1 || ( $# -eq 1 && "$1" != --preflight ) ]]; then
    printf 'usage: %s [--preflight]\n' "$0" >&2
    exit 64
fi
if [[ "${1:-}" == --preflight ]]; then
    th_pf_begin
    th_pf_need_ndk
    th_pf_need_gradle
    th_pf_path 'JNI behavior probe source' "$HERE/src/com/termux/terminal/JniBehaviorHarness.java" file
    th_pf_path 'ART receipt helper' "$HERE/src/com/termux/terminal/HarnessReceipt.java" file
    th_pf_path 'ART canary source' "$HERE/src/com/termux/terminal/HarnessCanary.java" file
    th_pf_finish
    exit $?
fi

if [[ "${CHECKJNI:-0}" == 1 ]]; then
    printf 'CHECKJNI=1 is not supported by this rootless, no-su harness; use the normal run.\n' >&2
    exit 64
fi
umask 077
mkdir -p "$WORK_ROOT"
RUN_DIR="$(mktemp -d "$WORK_ROOT/jni-behavior.XXXXXXXX")"
mkdir -p "$RUN_DIR"/{tmp,home,classes,dex,native,android-data/dalvik-cache/arm64,app}
LOG="$RUN_DIR/run.log"
exec 3>&1 4>&2
exec >"$LOG" 2>&1
finish() {
    local rc=$?
    trap - EXIT
    exec 1>&3 2>&4
    printf 'RECEIPT_DIR=%s\n' "$RUN_DIR"
    if [[ -f "$LOG" ]]; then while IFS= read -r line || [[ -n "$line" ]]; do printf '%s\n' "$line"; done < "$LOG"; fi
    printf 'RUN_EXIT_CODE=%s\n' "$rc"
    exit "$rc"
}
trap finish EXIT

printf 'JNI_BEHAVIOR_START\n'
printf 'repo=%s\nbranch=%s\nhead=%s\n' "$REPO" "$(git -C "$REPO" branch --show-current)" "$(git -C "$REPO" rev-parse HEAD)"
printf 'work_root=%s\nreceipt=%s\nrun_uid=%s\n' "$WORK_ROOT" "$RUN_DIR" "$HOST_UID"
printf 'sdk=%s android_jar=%s ndk=%s app_process=%s\n' "$SDK_ROOT" "$ANDROID_JAR" "$NDK_ROOT" "$APP_PROCESS"

if ! th_gradle :terminal-emulator:externalNativeBuildDebug :terminal-emulator:compileDebugJavaWithJavac >"$RUN_DIR/gradle.log" 2>&1; then
    cat "$RUN_DIR/gradle.log"
    printf 'FAIL | Gradle compile | allowed offline tasks failed\n'
    exit 1
fi
cat "$RUN_DIR/gradle.log"

MODULE="$REPO/terminal-emulator"
CLASSES="$MODULE/build/intermediates/javac/debug/compileDebugJavaWithJavac/classes"
[[ -f "$CLASSES/com/termux/terminal/JNI.class" ]] || { printf 'FAIL | JNI.class missing\n'; exit 2; }
LIB_SOURCE=""
while IFS= read -r candidate; do LIB_SOURCE="$candidate"; done < <(
    find "$MODULE/build/intermediates/cxx/Debug" -type f -path '*/arm64-v8a/libtermux.so' -print 2>/dev/null | sort
)
[[ -n "$LIB_SOURCE" && -f "$LIB_SOURCE" ]] || { printf 'FAIL | arm64-v8a libtermux.so missing\n'; exit 2; }

mapfile -t PROBE_SOURCES < <(find "$HERE/src" -type f -name '*.java' -print | sort)
[[ ${#PROBE_SOURCES[@]} -gt 0 ]] || { printf 'FAIL | probe Java source missing\n'; exit 2; }
"$JAVAC" -source 8 -target 8 -encoding UTF-8 -cp "$CLASSES:$ANDROID_JAR" \
    -d "$RUN_DIR/classes" "${PROBE_SOURCES[@]}" >"$RUN_DIR/javac.log" 2>&1
cat "$RUN_DIR/javac.log"
mkdir -p "$RUN_DIR/classes/com/termux/terminal"
cp "$CLASSES/com/termux/terminal/JNI.class" "$RUN_DIR/classes/com/termux/terminal/"
mapfile -t DEX_INPUTS < <(find "$RUN_DIR/classes" -type f -name '*.class' -print | sort)
[[ ${#DEX_INPUTS[@]} -gt 0 ]] || { printf 'FAIL | no probe class files\n'; exit 2; }
if ! th_d8_classes "$RUN_DIR/dex" 26 "${DEX_INPUTS[@]}"; then
    printf 'FAIL | D8 produced no valid classes.dex\n'
    exit 2
fi
cp "$DEX_RESULT" "$RUN_DIR/classes.dex"
th_package_dex "$RUN_DIR/classes.dex" "$RUN_DIR/runtime.jar"
cp "$LIB_SOURCE" "$RUN_DIR/native/libtermux.so"
chmod 0555 "$RUN_DIR/native/libtermux.so"
[[ -r "$RUN_DIR/runtime.jar" && ! -w "$RUN_DIR/runtime.jar" && -r "$RUN_DIR/native/libtermux.so" && ! -w "$RUN_DIR/native/libtermux.so" ]] || {
    printf 'FAIL | ART inputs are not read-only\n'; exit 2;
}

th_build_canary "$RUN_DIR" "$HERE/src/com/termux/terminal/HarnessCanary.java" 26
th_run_canary "$RUN_DIR" "$HARNESS_NAME" "$CANARY_CLASS" "$RUN_DIR/native"
cat "$RUN_DIR/canary.receipt"

set +e
th_run_app_process "$RUN_DIR" "$RUN_DIR/runtime.jar" "$RUN_DIR/native" \
    "$RUN_DIR/probe.receipt" "$RUN_DIR/app-process.log" 90 \
    "$MAIN_CLASS"
ART_RC=$?
set -e
printf 'ART_APP_PROCESS_EXIT=%s\n' "$ART_RC"
if [[ -s "$RUN_DIR/probe.receipt" ]]; then cat "$RUN_DIR/probe.receipt"; fi
if [[ "$ART_RC" -ne 0 ]] || ! grep -Fq 'JNI_BEHAVIOR_PASS' "$RUN_DIR/probe.receipt" || \
   grep -q '^FAIL ' "$RUN_DIR/probe.receipt"; then
    printf 'FAIL | JNI behavior receipt | missing PASS or nonzero ART exit; see %s\n' "$RUN_DIR/probe.receipt"
    exit 1
fi
printf 'JNI_BEHAVIOR_RUN_PASS\n'
exit 0
