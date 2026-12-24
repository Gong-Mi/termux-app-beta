#!/data/data/com.termux/files/usr/bin/bash
# Real app_process64 AOT(everything)+JIT probe for support_ui policies, ExtraKeysInfo,
# and Android 17 StoragePermissionCapabilities / TermuxDataPathUtils.
set -euo pipefail
umask 077

HARNESS_NAME=ui-art-behavior
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$SCRIPT_DIR/../.." && pwd)"
source "$REPO/terminal-emulator/session-art-behavior/host-test-common.sh"
th_harness_init "$HARNESS_NAME"
MAIN_CLASS=com.termux.app.UiArtBehaviorProbe
CANARY_CLASS=com.termux.view.HarnessCanary
DEX2OAT="${DEX2OAT:-/apex/com.android.art/bin/dex2oat64}"

if [[ $# -gt 1 ]]; then
    printf 'usage: %s [--preflight]\n' "$0" >&2
    exit 64
fi
if [[ "${1:-}" == --preflight ]]; then
    th_pf_begin
    th_pf_need_gradle
    th_pf_path 'dex2oat64' "$DEX2OAT" exec
    th_pf_path 'ui probe source' "$HERE/src/com/termux/app/UiArtBehaviorProbe.java" file
    th_pf_path 'ART receipt helper' "$HERE/src/com/termux/view/HarnessReceipt.java" file
    th_pf_path 'ART canary source' "$HERE/src/com/termux/view/HarnessCanary.java" file
    th_pf_path 'cached androidx.annotation:annotation:1.3.0' \
        "$(find "$GRADLE_USER_HOME/caches/modules-2/files-2.1/androidx.annotation/annotation" -type f -name 'annotation-1.3.0.jar' -print -quit 2>/dev/null)" file
    th_pf_path 'cached guava jar' \
        "$(find "$GRADLE_USER_HOME/caches/modules-2/files-2.1/com.google.guava/guava/24.1-jre" -type f -name 'guava-24.1-jre.jar' -print -quit 2>/dev/null)" file
    th_pf_finish
    exit $?
fi

[[ -x "$DEX2OAT" ]] || { printf 'MISSING | dex2oat64 not executable: %s\n' "$DEX2OAT" >&2; exit 2; }

mkdir -p "$WORK_ROOT"
RUN_DIR="$(mktemp -d "$WORK_ROOT/ui-art-behavior.XXXXXXXX")"
mkdir -p "$RUN_DIR"/{tmp,home,cache,classes,dex,native,oat/arm64,android-data/dalvik-cache/arm64,cwd}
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

printf 'UI_ART_BEHAVIOR_START\n'
printf 'repo=%s\nbranch=%s\nhead=%s\n' "$REPO" "$(git -C "$REPO" branch --show-current)" "$(git -C "$REPO" rev-parse HEAD)"
printf 'receipt=%s\nwork_root=%s\nrun_uid=%s\n' "$RUN_DIR" "$WORK_ROOT" "$HOST_UID"
printf 'Android=%s sdk=%s SDK_ROOT=%s APP_PROCESS=%s DEX2OAT=%s\n' \
    "$ANDROID_RELEASE" "$ANDROID_API" "$SDK_ROOT" "$APP_PROCESS" "$DEX2OAT"

if ! th_gradle :support_ui:compileDebugJavaWithJavac :termux-shared:compileDebugJavaWithJavac >"$RUN_DIR/gradle.log" 2>&1; then
    cat "$RUN_DIR/gradle.log"
    printf 'FAIL | locked offline Gradle compilation\n'
    exit 1
fi
cat "$RUN_DIR/gradle.log"

UI_CLASSES="$REPO/support_ui/build/intermediates/javac/debug/compileDebugJavaWithJavac/classes"
SHARED_CLASSES="$REPO/termux-shared/build/intermediates/javac/debug/compileDebugJavaWithJavac/classes"
ANNOTATION_JAR="$(find "$GRADLE_USER_HOME/caches/modules-2/files-2.1/androidx.annotation/annotation" \
    -type f -name 'annotation-1.3.0.jar' -print 2>/dev/null | sort | tail -n 1)"
GUAVA_JAR="$(find "$GRADLE_USER_HOME/caches/modules-2/files-2.1/com.google.guava/guava/24.1-jre" \
    -type f -name 'guava-24.1-jre.jar' -print 2>/dev/null | sort | tail -n 1)"

mapfile -t PROBE_SOURCES < <(find "$HERE/src" -type f -name '*.java' -print | sort)
"$JAVAC" -source 8 -target 8 -encoding UTF-8 -nowarn -J-Duser.home="$RUN_DIR/home" \
    -cp "$UI_CLASSES:$SHARED_CLASSES:$ANDROID_JAR:$ANNOTATION_JAR:$GUAVA_JAR" \
    -d "$RUN_DIR/classes" "${PROBE_SOURCES[@]}" >"$RUN_DIR/javac.log" 2>&1
cat "$RUN_DIR/javac.log"

# Package only the exercised support_ui + termux-shared classes + guava + probe
"$JAR" cf "$RUN_DIR/shared-classes.jar" -C "$SHARED_CLASSES" .
"$JAR" cf "$RUN_DIR/ui-classes.jar" \
    -C "$UI_CLASSES" com/termux/app/terminal \
    -C "$UI_CLASSES" com/termux/shared/termux/extrakeys
"$JAR" cf "$RUN_DIR/probe-classes.jar" -C "$RUN_DIR/classes" .

if ! th_d8_classes "$RUN_DIR/dex" 26 \
        "$RUN_DIR/shared-classes.jar" "$RUN_DIR/ui-classes.jar" "$GUAVA_JAR" "$RUN_DIR/probe-classes.jar"; then
    printf 'FAIL | no D8 candidate produced a valid DEX\n'
    exit 2
fi
cp "$DEX_RESULT" "$RUN_DIR/classes.dex"
th_package_dex "$RUN_DIR/classes.dex" "$RUN_DIR/runtime.jar"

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
        --dex-file="$RUN_DIR/runtime.jar" \
        --oat-file="$RUN_DIR/oat/arm64/runtime.odex" \
        --compiler-filter=everything \
        --instruction-set=arm64 \
        --runtime-arg -Xbootclasspath:"${DEX2OATBOOTCLASSPATH:-$BOOTCLASSPATH}" \
        --boot-image=/apex/com.android.art/javalib/boot.art:/system/framework/boot-framework.art \
        >"$RUN_DIR/dex2oat.log" 2>&1
chmod 0444 "$RUN_DIR/oat/arm64/runtime.odex" "$RUN_DIR/oat/arm64/runtime.vdex"

th_build_canary "$RUN_DIR" "$HERE/src/com/termux/view/HarnessCanary.java" 26
th_run_canary "$RUN_DIR" "$HARNESS_NAME" "$CANARY_CLASS" "$RUN_DIR/native"
cat "$RUN_DIR/canary.receipt"

set +e
th_run_app_process "$RUN_DIR" "$RUN_DIR/runtime.jar" "$RUN_DIR/native" \
    "$RUN_DIR/probe.receipt" "$RUN_DIR/app-process.log" 60 \
    --nice-name=ui-art-behavior "$MAIN_CLASS"
ART_RC=$?
set -e
printf 'ART_APP_PROCESS_EXIT=%s\n' "$ART_RC"
[[ -f "$RUN_DIR/probe.receipt" ]] || { printf 'ART_STARTUP_FAILURE | probe receipt missing after canary passed\n'; exit 1; }
cat "$RUN_DIR/probe.receipt"
if [[ "$ART_RC" -ne 0 ]]; then
    cat "$RUN_DIR/app-process.log"
    exit "$ART_RC"
fi
