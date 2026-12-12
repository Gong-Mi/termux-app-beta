#!/data/data/com.termux/files/usr/bin/bash
# Real app_process64 PTY/session behavior probe. Outputs stay in the configured work root.
set -euo pipefail
umask 077

HARNESS_NAME=session-art-behavior
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$SCRIPT_DIR/../.." && pwd)"
source "$REPO/terminal-emulator/session-art-behavior/host-test-common.sh"
th_harness_init "$HARNESS_NAME"
MAIN_CLASS=com.termux.terminal.SessionArtBehaviorProbe
CANARY_CLASS=com.termux.terminal.HarnessCanary
NEGATIVE_CONTROL=0

if [[ $# -gt 1 ]]; then
    printf 'usage: %s [--preflight|--negative-control]\n' "$0" >&2
    exit 64
fi
if [[ $# -eq 1 ]]; then
    case "$1" in
        --preflight) ;;
        --negative-control) NEGATIVE_CONTROL=1 ;;
        *) printf 'unknown argument: %s\n' "$1" >&2; exit 64 ;;
    esac
fi
if [[ "${1:-}" == --preflight ]]; then
    th_pf_begin
    th_pf_need_ndk
    th_pf_need_gradle
    th_pf_path 'session probe source' "$HERE/src/com/termux/terminal/SessionArtBehaviorProbe.java" file
    th_pf_path 'ART receipt helper' "$HERE/src/com/termux/terminal/HarnessReceipt.java" file
    th_pf_path 'ART canary source' "$HERE/src/com/termux/terminal/HarnessCanary.java" file
    th_pf_path 'cached androidx.annotation:annotation:1.3.0' \
        "$(find "$GRADLE_USER_HOME/caches/modules-2/files-2.1/androidx.annotation/annotation" -type f -name 'annotation-1.3.0.jar' -print -quit 2>/dev/null)" file
    th_pf_finish
    exit $?
fi

mkdir -p "$WORK_ROOT"
RUN_DIR="$(mktemp -d "$WORK_ROOT/session-art-behavior.XXXXXXXX")"
mkdir -p "$RUN_DIR"/{tmp,home,cache,classes,dex,native,android-data/dalvik-cache/arm64,cwd}
export XDG_CACHE_HOME="$RUN_DIR/cache"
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

printf 'SESSION_ART_BEHAVIOR_START\n'
printf 'repo=%s\nbranch=%s\nhead=%s\n' "$REPO" "$(git -C "$REPO" branch --show-current)" "$(git -C "$REPO" rev-parse HEAD)"
printf 'receipt=%s\nwork_root=%s\nrun_uid=%s\nnegative_control=%s\n' "$RUN_DIR" "$WORK_ROOT" "$HOST_UID" "$NEGATIVE_CONTROL"
printf 'Android=%s sdk=%s SDK_ROOT=%s NDK_ROOT=%s APP_PROCESS=%s\n' "$ANDROID_RELEASE" "$ANDROID_API" "$SDK_ROOT" "$NDK_ROOT" "$APP_PROCESS"

# The native canary and probe consume only arm64. Do not gate this on other
# ABIs' compiler runtimes. This does not change release or CI ABI filters.
if ! th_gradle ':terminal-emulator:buildNdkBuildDebug[arm64-v8a]' :terminal-emulator:compileDebugJavaWithJavac >"$RUN_DIR/gradle.log" 2>&1; then
    cat "$RUN_DIR/gradle.log"
    printf 'FAIL | locked offline Gradle compilation\n'
    exit 1
fi
cat "$RUN_DIR/gradle.log"

MODULE="$REPO/terminal-emulator"
CLASSES_DIR="$MODULE/build/intermediates/javac/debug/compileDebugJavaWithJavac/classes"
[[ -d "$CLASSES_DIR/com/termux/terminal" ]] || { printf 'FAIL | production classes missing: %s\n' "$CLASSES_DIR"; exit 2; }
mapfile -t PRODUCTION_CLASSES < <(find "$CLASSES_DIR" -type f -name '*.class' -print | sort)
[[ ${#PRODUCTION_CLASSES[@]} -gt 0 ]] || { printf 'FAIL | no compiled terminal-emulator classes\n'; exit 2; }
# Refuse an ambiguous stale build rather than choosing a sorted Release library.
shopt -s nullglob
native_outputs=("$MODULE"/build/intermediates/cxx/Debug/*/obj/local/arm64-v8a/libtermux.so)
shopt -u nullglob
if (( ${#native_outputs[@]} != 1 )); then
    printf 'FAIL | expected exactly one Debug arm64-v8a libtermux.so, found %d; use an isolated checkout\n' "${#native_outputs[@]}"
    exit 2
fi
LIB_SOURCE="${native_outputs[0]}"
printf 'NATIVE_INPUT=%s\n' "$LIB_SOURCE"
ANNOTATION_JAR="$(find "$GRADLE_USER_HOME/caches/modules-2/files-2.1/androidx.annotation/annotation" \
    -type f -name 'annotation-1.3.0.jar' -print 2>/dev/null | sort | tail -n 1)"
[[ -n "$ANNOTATION_JAR" && -f "$ANNOTATION_JAR" ]] || { printf 'FAIL | cached androidx annotation jar missing\n'; exit 2; }
mapfile -t PROBE_SOURCES < <(find "$HERE/src" -type f -name '*.java' -print | sort)
[[ ${#PROBE_SOURCES[@]} -gt 0 ]] || { printf 'FAIL | probe Java source missing\n'; exit 2; }
"$JAVAC" -source 8 -target 8 -encoding UTF-8 -nowarn -J-Duser.home="$RUN_DIR/home" \
    -cp "$CLASSES_DIR:$ANDROID_JAR:$ANNOTATION_JAR" -d "$RUN_DIR/classes" "${PROBE_SOURCES[@]}" \
    >"$RUN_DIR/javac.log" 2>&1
cat "$RUN_DIR/javac.log"
mapfile -t PROBE_CLASS_FILES < <(find "$RUN_DIR/classes" -type f -name '*.class' -print | sort)
[[ ${#PROBE_CLASS_FILES[@]} -gt 0 ]] || { printf 'FAIL | javac produced no probe classes\n'; exit 2; }
if ! th_d8_classes "$RUN_DIR/dex" 26 "${PRODUCTION_CLASSES[@]}" "${PROBE_CLASS_FILES[@]}"; then
    printf 'FAIL | no D8 candidate produced a valid DEX\n'
    exit 2
fi
cp "$DEX_RESULT" "$RUN_DIR/classes.dex"
th_package_dex "$RUN_DIR/classes.dex" "$RUN_DIR/runtime.jar"
cp "$LIB_SOURCE" "$RUN_DIR/native/libtermux.so"
chmod 0555 "$RUN_DIR/native/libtermux.so"
[[ -r "$RUN_DIR/runtime.jar" && ! -w "$RUN_DIR/runtime.jar" && -r "$RUN_DIR/native/libtermux.so" && ! -w "$RUN_DIR/native/libtermux.so" ]] || {
    printf 'FAIL | ART DEX JAR or native library is writable\n'; exit 2;
}

th_build_canary "$RUN_DIR" "$HERE/src/com/termux/terminal/HarnessCanary.java" 26
th_run_canary "$RUN_DIR" "$HARNESS_NAME" "$CANARY_CLASS" "$RUN_DIR/native"
cat "$RUN_DIR/canary.receipt"

set +e
th_run_app_process "$RUN_DIR" "$RUN_DIR/runtime.jar" "$RUN_DIR/native" \
    "$RUN_DIR/probe.receipt" "$RUN_DIR/app-process.log" 90 \
    --nice-name=session-art-probe "$MAIN_CLASS" "$RUN_DIR/cwd" "$NEGATIVE_CONTROL"
ART_RC=$?
set -e
printf 'ART_APP_PROCESS_EXIT=%s\n' "$ART_RC"
[[ -f "$RUN_DIR/probe.receipt" ]] || { printf 'ART_STARTUP_FAILURE | probe receipt missing after canary passed\n'; exit 1; }
cat "$RUN_DIR/probe.receipt"
if [[ "$NEGATIVE_CONTROL" -eq 0 ]]; then
    if [[ "$ART_RC" -ne 0 ]] || ! grep -Fxq 'SESSION_ART_BEHAVIOR_PASS proofs=10 failures=0' "$RUN_DIR/probe.receipt" || \
       grep -q 'SESSION_ART_BEHAVIOR_FAIL' "$RUN_DIR/probe.receipt"; then
        printf 'FAIL | session ART receipt | missing PASS or nonzero exit\n'
        exit 1
    fi
    printf 'SESSION_ART_BEHAVIOR_RUN_PASS\n'
    exit 0
fi
if [[ "$ART_RC" -ne 1 ]] || ! grep -Fq 'FAIL | screen ASCII+CJK cell positions' "$RUN_DIR/probe.receipt" || \
   ! grep -Fxq 'SESSION_ART_BEHAVIOR_FAIL proofs=10 failures=1' "$RUN_DIR/probe.receipt"; then
    printf 'FAIL | negative control receipt | expected screen assertion failure not observed\n'
    exit 1
fi
printf 'NEGATIVE_CONTROL_DETECTED=screen ASCII+CJK assertion rejected missing echo output\n'
exit 1
