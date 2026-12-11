#!/data/data/com.termux/files/usr/bin/bash
# Build and run the row-cache contract under this device's Android ART.
set -euo pipefail
umask 077

HARNESS_NAME=row-cache-art-behavior
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$SCRIPT_DIR/../.." && pwd)"
source "$REPO/terminal-emulator/session-art-behavior/host-test-common.sh"
th_harness_init "$HARNESS_NAME"
MAIN_CLASS=com.termux.view.TerminalRowNodeCacheArtBehavior
CANARY_CLASS=com.termux.view.HarnessCanary
SOURCE="$HERE/src/com/termux/view/TerminalRowNodeCacheArtBehavior.java"
MODE=all
if [[ $# -gt 1 ]]; then printf 'usage: %s [--preflight|--negative-control]\n' "$0" >&2; exit 64; fi
if [[ $# -eq 1 ]]; then MODE="$1"; fi
case "$MODE" in
    all|--negative-control|--preflight) ;;
    *) printf 'usage: %s [--preflight|--negative-control]\n' "$0" >&2; exit 64 ;;
esac
if [[ "$MODE" == --preflight ]]; then
    th_pf_begin
    th_pf_need_gradle
    th_pf_path 'row-cache probe source' "$SOURCE" file
    th_pf_path 'row-cache receipt helper' "$HERE/src/com/termux/view/HarnessReceipt.java" file
    th_pf_path 'row-cache canary source' "$HERE/src/com/termux/view/HarnessCanary.java" file
    th_pf_finish
    exit $?
fi

mkdir -p "$WORK_ROOT"
OUT="$(mktemp -d "$WORK_ROOT/row-cache-art.XXXXXXXX")"
WORK="$OUT/build"
mkdir -p "$WORK/probe-classes" "$WORK/runtime" "$WORK/home" "$WORK/tmp" \
    "$WORK/android-data/dalvik-cache/arm64" "$OUT/cache" "$WORK/native"
export XDG_CACHE_HOME="$OUT/cache"
LOG="$OUT/run.log"
exec 3>&1 4>&2
exec >"$LOG" 2>&1
finish() {
    local rc=$?
    trap - EXIT
    exec 1>&3 2>&4
    printf 'RECEIPT_DIR=%s\n' "$OUT"
    if [[ -f "$LOG" ]]; then while IFS= read -r line || [[ -n "$line" ]]; do printf '%s\n' "$line"; done < "$LOG"; fi
    printf 'RUN_EXIT_CODE=%s\n' "$rc"
    exit "$rc"
}
trap finish EXIT
printf 'ROW_CACHE_ART_START\nrepo=%s\nhead=%s\nwork_root=%s\nrun_uid=%s\n' \
    "$REPO" "$(git -C "$REPO" rev-parse HEAD)" "$WORK_ROOT" "$HOST_UID"
printf 'Android=%s sdk=%s android_jar=%s app_process=%s mode=%s\n' \
    "$ANDROID_RELEASE" "$ANDROID_API" "$ANDROID_JAR" "$APP_PROCESS" "$MODE"

if ! th_gradle :terminal-view:compileDebugJavaWithJavac :terminal-emulator:compileDebugJavaWithJavac >"$OUT/gradle.log" 2>&1; then
    cat "$OUT/gradle.log"
    printf 'FAIL | locked offline Java compilation\n'
    exit 1
fi
cat "$OUT/gradle.log"
VIEW_CLASSES="$REPO/terminal-view/build/intermediates/javac/debug/compileDebugJavaWithJavac/classes"
EMULATOR_CLASSES="$REPO/terminal-emulator/build/intermediates/javac/debug/compileDebugJavaWithJavac/classes"
[[ -f "$VIEW_CLASSES/com/termux/view/TerminalRenderer.class" ]] || { printf 'FAIL | TerminalRenderer.class missing\n'; exit 2; }
[[ -f "$VIEW_CLASSES/com/termux/view/TerminalRowNodeCache.class" ]] || { printf 'FAIL | TerminalRowNodeCache.class missing\n'; exit 2; }
[[ -f "$EMULATOR_CLASSES/com/termux/terminal/TerminalEmulator.class" ]] || { printf 'FAIL | TerminalEmulator.class missing\n'; exit 2; }

"$JAVAC" -source 8 -target 8 -cp "$VIEW_CLASSES:$EMULATOR_CLASSES:$ANDROID_JAR" \
    -d "$WORK/probe-classes" "$SOURCE" "$HERE/src/com/termux/view/HarnessReceipt.java" \
    >"$OUT/javac.log" 2>&1
cat "$OUT/javac.log"
"$JAR" cf "$WORK/terminal-view-classes.jar" -C "$VIEW_CLASSES" .
"$JAR" cf "$WORK/terminal-emulator-classes.jar" -C "$EMULATOR_CLASSES" .
"$JAR" cf "$WORK/row-cache-probe-classes.jar" -C "$WORK/probe-classes" .
if ! th_d8_classes "$WORK/d8" 29 "$WORK/terminal-emulator-classes.jar" \
    "$WORK/terminal-view-classes.jar" "$WORK/row-cache-probe-classes.jar"; then
    printf 'FAIL | D8 candidates did not produce valid DEX\n'
    exit 2
fi
cp "$DEX_RESULT" "$WORK/runtime/classes.dex"
"$JAR" cf "$WORK/row-cache-art-runtime.jar" -C "$WORK/runtime" classes.dex
chmod 0444 "$WORK/runtime/classes.dex" "$WORK/row-cache-art-runtime.jar"
[[ -r "$WORK/row-cache-art-runtime.jar" && ! -w "$WORK/row-cache-art-runtime.jar" ]] || {
    printf 'FAIL | ART DEX JAR is writable\n'; exit 2;
}
th_build_canary "$WORK" "$HERE/src/com/termux/view/HarnessCanary.java" 29
th_run_canary "$WORK" "$HARNESS_NAME" "$CANARY_CLASS" "$WORK/native"
cat "$WORK/canary.receipt"

run_art() {
    local receipt="$1" log="$2"
    shift 2
    local rc=0
    set +e
    th_run_app_process "$WORK" "$WORK/row-cache-art-runtime.jar" "$WORK/native" \
        "$receipt" "$log" 60 "$MAIN_CLASS" "$@"
    rc=$?
    set -e
    printf '%s\n' "$rc"
}

if [[ "$MODE" == --negative-control ]]; then
    NEGATIVE_RC="$(run_art "$OUT/negative-control.receipt" "$OUT/negative-control.stdout.log" --negative-control)"
    cat "$OUT/negative-control.receipt"
    if [[ "$NEGATIVE_RC" -eq 0 ]] || ! grep -Fq 'NEGATIVE_CONTROL_ASSERTION_CAUGHT | paletteEqual=true' "$OUT/negative-control.receipt"; then
        printf 'FAIL | negative control | expected unchanged-palette assertion was not caught; child exit=%s\n' "$NEGATIVE_RC"
        exit 1
    fi
    printf 'NEGATIVE_CONTROL_INTENTIONAL_NONZERO_EXIT=%s\n' "$NEGATIVE_RC"
    exit "$NEGATIVE_RC"
fi

POSITIVE_RC="$(run_art "$OUT/positive.receipt" "$OUT/positive.stdout.log")"
cat "$OUT/positive.receipt"
if [[ "$POSITIVE_RC" -ne 0 ]] || ! grep -Fq 'TERMINAL_ROW_NODE_CACHE_ART_PASS' "$OUT/positive.receipt" || \
   ! grep -Fq 'PASS | renderer font metrics | char_width=' "$OUT/positive.receipt" || \
   grep -Fq 'TERMINAL_ROW_NODE_CACHE_ART_FAIL' "$OUT/positive.receipt"; then
    printf 'FAIL | positive ART receipt | missing required font/PASS witness or nonzero exit=%s\n' "$POSITIVE_RC"
    exit 1
fi
NEGATIVE_RC="$(run_art "$OUT/negative-control.receipt" "$OUT/negative-control.stdout.log" --negative-control)"
cat "$OUT/negative-control.receipt"
if [[ "$NEGATIVE_RC" -eq 0 ]] || ! grep -Fq 'NEGATIVE_CONTROL_ASSERTION_CAUGHT | paletteEqual=true' "$OUT/negative-control.receipt"; then
    printf 'FAIL | negative control | expected unchanged-palette assertion was not caught; child exit=%s\n' "$NEGATIVE_RC"
    exit 1
fi
printf 'PASS | negative control | unchanged palette triggered the intentionally false full-redraw assertion; child exit=%s\n' "$NEGATIVE_RC" | tee -a "$OUT/proof-summary.txt"
printf 'TERMINAL_ROW_NODE_CACHE_ART_PASS\n' | tee -a "$OUT/proof-summary.txt"
{
    printf 'RUN_UID=%s\n' "$HOST_UID"
    sha256sum "$SOURCE" "$WORK/runtime/classes.dex" "$WORK/row-cache-art-runtime.jar" \
        "$OUT/positive.receipt" "$OUT/negative-control.receipt" "$OUT/gradle.log"
} >"$OUT/SHA256SUMS"
printf 'ART_RECEIPT=%s/positive.receipt\n' "$OUT"
printf 'ART_SHA256SUMS=%s\n' "$OUT/SHA256SUMS"
exit 0
