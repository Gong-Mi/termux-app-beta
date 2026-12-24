#!/data/data/com.termux/files/usr/bin/bash
# Real app_process64 AOT(everything)+JIT probe for termux-shared StreamGobbler & AppShell.
set -euo pipefail
umask 077

HARNESS_NAME=shell-art-behavior
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$SCRIPT_DIR/../.." && pwd)"
source "$REPO/terminal-emulator/session-art-behavior/host-test-common.sh"
th_harness_init "$HARNESS_NAME"
MAIN_CLASS=com.termux.probe.ShellArtBehaviorProbe
CANARY_CLASS=com.termux.probe.HarnessCanary
DEX2OAT="${DEX2OAT:-/apex/com.android.art/bin/dex2oat64}"
UNZIP="${UNZIP:-$(command -v unzip)}"

fail() { printf 'FAIL | %s\n' "$1"; exit "${2:-1}"; }

if [[ $# -gt 1 ]]; then
    printf 'usage: %s [--preflight]\n' "$0" >&2
    exit 64
fi
if [[ "${1:-}" == --preflight ]]; then
    th_pf_begin
    th_pf_need_gradle
    th_pf_path 'dex2oat64' "$DEX2OAT" exec
    th_pf_path 'shell probe source' "$HERE/src/com/termux/probe/ShellArtBehaviorProbe.java" file
    th_pf_path 'ART receipt helper' "$HERE/src/com/termux/probe/HarnessReceipt.java" file
    th_pf_path 'ART canary source' "$HERE/src/com/termux/probe/HarnessCanary.java" file
    th_pf_path 'cached termux-am-library AAR' \
        "$(find "$GRADLE_USER_HOME/caches/modules-2/files-2.1/com.termux/termux-am-library/v2.0.0" -type f -name 'termux-am-library-v2.0.0.aar' -print -quit 2>/dev/null)" file
    th_pf_path 'cached hiddenapibypass AAR' \
        "$(find "$GRADLE_USER_HOME/caches/modules-2/files-2.1/org.lsposed.hiddenapibypass/hiddenapibypass/6.1" -type f -name 'hiddenapibypass-6.1.aar' -print -quit 2>/dev/null)" file
    th_pf_path 'cached guava jar' \
        "$(find "$GRADLE_USER_HOME/caches/modules-2/files-2.1/com.google.guava/guava/24.1-jre" -type f -name 'guava-24.1-jre.jar' -print -quit 2>/dev/null)" file
    th_pf_finish
    exit $?
fi

[[ -x "$DEX2OAT" ]] || fail "dex2oat64 not executable: $DEX2OAT" 2

mkdir -p "$WORK_ROOT"
RUN_DIR="$(mktemp -d "$WORK_ROOT/shell-art-behavior.XXXXXXXX")"
mkdir -p "$RUN_DIR"/{tmp,home,cache,in,classes,dexout,native,oat/arm64,android-data/dalvik-cache/arm64,cwd}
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

printf 'SHELL_ART_BEHAVIOR_START\n'
printf 'repo=%s\nbranch=%s\nhead=%s\n' "$REPO" "$(git -C "$REPO" branch --show-current)" "$(git -C "$REPO" rev-parse HEAD)"
printf 'receipt=%s\nwork_root=%s\nrun_uid=%s\n' "$RUN_DIR" "$WORK_ROOT" "$HOST_UID"
printf 'Android=%s sdk=%s SDK_ROOT=%s APP_PROCESS=%s DEX2OAT=%s\n' \
    "$ANDROID_RELEASE" "$ANDROID_API" "$SDK_ROOT" "$APP_PROCESS" "$DEX2OAT"

TERMUX_AM_AAR="$(find "$GRADLE_USER_HOME/caches/modules-2/files-2.1/com.termux/termux-am-library/v2.0.0" -type f -name 'termux-am-library-v2.0.0.aar' -print 2>/dev/null | sort | tail -n 1)"
HIDDEN_API_AAR="$(find "$GRADLE_USER_HOME/caches/modules-2/files-2.1/org.lsposed.hiddenapibypass/hiddenapibypass/6.1" -type f -name 'hiddenapibypass-6.1.aar' -print 2>/dev/null | sort | tail -n 1)"
GUAVA_JAR="$(find "$GRADLE_USER_HOME/caches/modules-2/files-2.1/com.google.guava/guava/24.1-jre" -type f -name 'guava-24.1-jre.jar' -print 2>/dev/null | sort | tail -n 1)"

if ! th_gradle :termux-shared:compileDebugJavaWithJavac >"$RUN_DIR/gradle-compile.log" 2>&1; then
    cat "$RUN_DIR/gradle-compile.log"
    fail 'locked offline Gradle compileDebugJavaWithJavac failed'
fi
cat "$RUN_DIR/gradle-compile.log"

SHARED_CLASSES="$REPO/termux-shared/build/intermediates/javac/debug/compileDebugJavaWithJavac/classes"
R_JAR="$REPO/termux-shared/build/intermediates/compile_r_class_jar/debug/generateDebugRFile/R.jar"
[[ -d "$SHARED_CLASSES" ]] || fail "compiled termux-shared classes missing: $SHARED_CLASSES" 2
[[ -f "$R_JAR" ]] || fail "generated termux-shared R.jar missing: $R_JAR" 2

"$JAR" cf "$RUN_DIR/in/termux-shared.jar" -C "$SHARED_CLASSES" .
"$UNZIP" -p "$TERMUX_AM_AAR" classes.jar > "$RUN_DIR/in/termux-am.jar"
"$UNZIP" -p "$HIDDEN_API_AAR" classes.jar > "$RUN_DIR/in/hiddenapibypass.jar"
cp "$GUAVA_JAR" "$RUN_DIR/in/guava.jar"

mapfile -t JAVA_SOURCES < <(find "$HERE/src/com/termux/probe" -type f -name '*.java' -print | sort)
"$JAVAC" -source 8 -target 8 -encoding UTF-8 -Xlint:-options \
    -cp "$SHARED_CLASSES:$R_JAR:$RUN_DIR/in/termux-am.jar:$RUN_DIR/in/guava.jar:$ANDROID_JAR" \
    -d "$RUN_DIR/classes" "${JAVA_SOURCES[@]}" >"$RUN_DIR/javac.log" 2>&1
cat "$RUN_DIR/javac.log"
"$JAR" cf "$RUN_DIR/in/probe.jar" -C "$RUN_DIR/classes" .

if ! th_d8_classes "$RUN_DIR/dexout" 26 "$RUN_DIR/in/termux-shared.jar" "$R_JAR" \
        "$RUN_DIR/in/termux-am.jar" "$RUN_DIR/in/hiddenapibypass.jar" "$RUN_DIR/in/guava.jar" "$RUN_DIR/in/probe.jar"; then
    fail 'all D8 candidates failed to emit a valid classes.dex' 2
fi
cp "$DEX_RESULT" "$RUN_DIR/classes.dex"
th_package_dex "$RUN_DIR/classes.dex" "$RUN_DIR/classes.jar"

env -i \
    BOOTCLASSPATH="${BOOTCLASSPATH:-}" \
    DEX2OATBOOTCLASSPATH="${DEX2OATBOOTCLASSPATH:-}" \
    ANDROID_ROOT=/system \
    ANDROID_DATA="$RUN_DIR/android-data" \
    ANDROID_ART_ROOT=/apex/com.android.art \
    ANDROID_I18N_ROOT=/apex/com.android.i18n \
    ANDROID_TZDATA_ROOT=/apex/com.android.tzdata \
    TMPDIR="$RUN_DIR/tmp" \
    "$DEX2OAT" \
        --dex-file="$RUN_DIR/classes.jar" \
        --oat-file="$RUN_DIR/oat/arm64/classes.odex" \
        --compiler-filter=everything \
        --instruction-set=arm64 \
        --runtime-arg -Xbootclasspath:"${DEX2OATBOOTCLASSPATH:-$BOOTCLASSPATH}" \
        --boot-image=/apex/com.android.art/javalib/boot.art:/system/framework/boot-framework.art \
        >"$RUN_DIR/dex2oat.log" 2>&1
chmod 0444 "$RUN_DIR/oat/arm64/classes.odex" "$RUN_DIR/oat/arm64/classes.vdex"

th_build_canary "$RUN_DIR" "$HERE/src/com/termux/probe/HarnessCanary.java" 26
th_run_canary "$RUN_DIR" "$HARNESS_NAME" "$CANARY_CLASS" "$RUN_DIR/native"
cat "$RUN_DIR/canary.receipt"

set +e
th_run_app_process "$RUN_DIR" "$RUN_DIR/classes.jar" "$RUN_DIR/native" \
    "$RUN_DIR/probe.receipt" "$RUN_DIR/app-process.log" 60 \
    --nice-name=shell-art-behavior "$MAIN_CLASS" "$RUN_DIR/cwd"
ART_RC=$?
set -e
printf 'ART_APP_PROCESS_EXIT=%s\n' "$ART_RC"
[[ -f "$RUN_DIR/probe.receipt" ]] || fail 'probe receipt missing after canary passed' 1
cat "$RUN_DIR/probe.receipt"
if [[ "$ART_RC" -ne 0 ]]; then
    cat "$RUN_DIR/app-process.log"
    fail "probe exited with rc=$ART_RC" "$ART_RC"
fi
