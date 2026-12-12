#!/data/data/com.termux/files/usr/bin/bash
# Build and run the TerminalRenderer display-list timing harness under Android ART.
set -euo pipefail
umask 077

HARNESS_NAME=renderer-art-perf
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$SCRIPT_DIR/../.." && pwd)"
source "$REPO/terminal-emulator/session-art-behavior/host-test-common.sh"
th_harness_init "$HARNESS_NAME"
MAIN_CLASS=com.termux.view.TerminalRendererArtPerf
CANARY_CLASS=com.termux.view.HarnessCanary
SOURCE="$HERE/src/com/termux/view/TerminalRendererArtPerf.java"
REPEATS="${RENDER_PERF_REPEATS:-24}"
WARMUPS="${RENDER_PERF_WARMUPS:-6}"
MODE=all
if [[ $# -gt 1 ]]; then printf 'usage: %s [--preflight]\n' "$0" >&2; exit 64; fi
if [[ $# -eq 1 ]]; then MODE="$1"; fi
case "$MODE" in
    all|--preflight) ;;
    *) printf 'usage: %s [--preflight]\n' "$0" >&2; exit 64 ;;
esac
if [[ ! "$REPEATS" =~ ^[0-9]+$ || ! "$WARMUPS" =~ ^[0-9]+$ ]] || \
   (( REPEATS < 5 || REPEATS > 100 || WARMUPS < 1 || WARMUPS > 50 )); then
    printf 'RENDER_PERF_REPEATS must be 5..100 and RENDER_PERF_WARMUPS must be 1..50\n' >&2
    exit 64
fi
if [[ "$MODE" == --preflight ]]; then
    th_pf_begin
    th_pf_need_gradle
    th_pf_path 'renderer timing probe source' "$SOURCE" file
    th_pf_path 'receipt helper source' "$HERE/src/com/termux/view/HarnessReceipt.java" file
    th_pf_path 'ART canary source' "$HERE/src/com/termux/view/HarnessCanary.java" file
    set +e
    th_pf_finish
    rc=$?
    set -e
    exit "$rc"
fi

mkdir -p "$WORK_ROOT"
OUT="$(mktemp -d "$WORK_ROOT/renderer-art-perf.XXXXXXXX")"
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
printf 'RENDERER_ART_PERF_START\nrepo=%s\nhead=%s\nwork_root=%s\nrun_uid=%s\n' \
    "$REPO" "$(git -C "$REPO" rev-parse HEAD)" "$WORK_ROOT" "$HOST_UID"
printf 'Android=%s sdk=%s android_jar=%s app_process=%s repeats=%s warmups=%s\n' \
    "$ANDROID_RELEASE" "$ANDROID_API" "$ANDROID_JAR" "$APP_PROCESS" "$REPEATS" "$WARMUPS"
printf 'Gradle lock=%s (flock waits for an existing holder)\n' "$GRADLE_LOCK"

if ! th_gradle :terminal-view:compileDebugJavaWithJavac :terminal-emulator:compileDebugJavaWithJavac >"$OUT/gradle.log" 2>&1; then
    cat "$OUT/gradle.log"
    printf 'FAIL | locked offline Java compilation\n'
    exit 1
fi
cat "$OUT/gradle.log"
VIEW_CLASSES="$REPO/terminal-view/build/intermediates/javac/debug/compileDebugJavaWithJavac/classes"
EMULATOR_CLASSES="$REPO/terminal-emulator/build/intermediates/javac/debug/compileDebugJavaWithJavac/classes"
[[ -f "$VIEW_CLASSES/com/termux/view/TerminalRenderer.class" ]] || { printf 'FAIL | TerminalRenderer.class missing\n'; exit 2; }
[[ -f "$VIEW_CLASSES/com/termux/view/TerminalFrameDiagnostics.class" ]] || { printf 'FAIL | debug TerminalFrameDiagnostics.class missing\n'; exit 2; }
[[ -f "$EMULATOR_CLASSES/com/termux/terminal/TerminalEmulator.class" ]] || { printf 'FAIL | TerminalEmulator.class missing\n'; exit 2; }
[[ -f "$EMULATOR_CLASSES/com/termux/terminal/TerminalModelFrame.class" ]] || { printf 'FAIL | TerminalModelFrame.class missing\n'; exit 2; }

"$JAVAC" -source 8 -target 8 -encoding UTF-8 -cp "$VIEW_CLASSES:$EMULATOR_CLASSES:$ANDROID_JAR" \
    -d "$WORK/probe-classes" "$SOURCE" "$HERE/src/com/termux/view/HarnessReceipt.java" \
    "$HERE/src/com/termux/view/HarnessCanary.java" >"$OUT/javac.log" 2>&1
cat "$OUT/javac.log"
"$JAR" cf "$WORK/terminal-view-classes.jar" -C "$VIEW_CLASSES" .
"$JAR" cf "$WORK/terminal-emulator-classes.jar" -C "$EMULATOR_CLASSES" .
"$JAR" cf "$WORK/renderer-art-perf-probe-classes.jar" -C "$WORK/probe-classes" .
if ! th_d8_classes "$WORK/d8" 29 "$WORK/terminal-emulator-classes.jar" \
    "$WORK/terminal-view-classes.jar" "$WORK/renderer-art-perf-probe-classes.jar"; then
    printf 'FAIL | D8 did not produce valid renderer probe DEX\n'
    exit 2
fi
cp "$DEX_RESULT" "$WORK/runtime/classes.dex"
"$JAR" cf "$WORK/renderer-art-perf-runtime.jar" -C "$WORK/runtime" classes.dex
chmod 0444 "$WORK/runtime/classes.dex" "$WORK/renderer-art-perf-runtime.jar"
[[ -r "$WORK/runtime/classes.dex" && ! -w "$WORK/runtime/classes.dex" && \
   -r "$WORK/renderer-art-perf-runtime.jar" && ! -w "$WORK/renderer-art-perf-runtime.jar" ]] || {
    printf 'FAIL | ART DEX or JAR is writable\n'; exit 2;
}
printf 'DEX_SELECTED=%s\n' "$D8_SELECTED"
sha256sum "$SOURCE" "$WORK/runtime/classes.dex" "$WORK/renderer-art-perf-runtime.jar"
th_build_canary "$WORK" "$HERE/src/com/termux/view/HarnessCanary.java" 29
if ! th_run_canary "$WORK" "$HARNESS_NAME" "$CANARY_CLASS" "$WORK/native"; then
    printf 'FAIL | app_process64 canary did not pass\n'
    exit 3
fi
cat "$WORK/canary.receipt"

PROBE_RC=0
set +e
th_run_app_process "$WORK" "$WORK/renderer-art-perf-runtime.jar" "$WORK/native" \
    "$OUT/render.receipt" "$OUT/render.stdout.log" 180 "$MAIN_CLASS" "$REPEATS" "$WARMUPS"
PROBE_RC=$?
set -e
[[ -f "$OUT/render.receipt" ]] && cat "$OUT/render.receipt"
EXPECTED_TIMINGS=$((5 * REPEATS))
ACTUAL_TIMINGS=0
SUMMARY_COUNT=0
if [[ -f "$OUT/render.receipt" ]]; then
    ACTUAL_TIMINGS="$(grep -Fc 'RENDER_TIMING |' "$OUT/render.receipt" || true)"
    SUMMARY_COUNT="$(grep -Fc 'RENDER_SUMMARY |' "$OUT/render.receipt" || true)"
fi
if (( PROBE_RC != 0 )) || [[ ! -f "$OUT/render.receipt" ]] || \
   ! grep -Fq "TERMINAL_RENDERER_ART_PERF_PASS | scenarios=5 | repeatsPerScenario=$REPEATS | warmupsPerScenario=$WARMUPS" "$OUT/render.receipt" || \
   grep -Fq 'TERMINAL_RENDERER_ART_PERF_FAIL' "$OUT/render.receipt" || \
   (( ACTUAL_TIMINGS != EXPECTED_TIMINGS || SUMMARY_COUNT != 5 )); then
    printf 'FAIL | renderer ART receipt | child_exit=%s timings=%s expected=%s summaries=%s\n' \
        "$PROBE_RC" "$ACTUAL_TIMINGS" "$EXPECTED_TIMINGS" "$SUMMARY_COUNT"
    exit 4
fi
{
    printf 'RUN_UID=%s\n' "$HOST_UID"
    sha256sum "$SOURCE" "$HERE/src/com/termux/view/HarnessReceipt.java" \
        "$HERE/src/com/termux/view/HarnessCanary.java" "$WORK/runtime/classes.dex" \
        "$WORK/renderer-art-perf-runtime.jar" "$WORK/canary.receipt" \
        "$OUT/render.receipt" "$OUT/gradle.log"
} >"$OUT/SHA256SUMS"
printf 'PASS | renderer timing receipt | scenarios=5 samples=%s repeats_per_scenario=%s\n' \
    "$ACTUAL_TIMINGS" "$REPEATS"
printf 'ART_RECEIPT=%s/render.receipt\nART_SHA256SUMS=%s/SHA256SUMS\n' "$OUT" "$OUT"
exit 0
