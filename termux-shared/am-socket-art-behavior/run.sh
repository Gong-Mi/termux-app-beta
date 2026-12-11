#!/data/data/com.termux/files/usr/bin/bash
# Run the real termux-shared am/local-socket path under Android app_process64.
set -euo pipefail
umask 077

HARNESS_NAME=am-socket-art-behavior
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$SCRIPT_DIR/../.." && pwd)"
source "$REPO/terminal-emulator/session-art-behavior/host-test-common.sh"
th_harness_init "$HARNESS_NAME"
UNZIP="$(th_resolve_tool UNZIP unzip)"
MAIN_CLASS=com.termux.probe.AmSocketArtProbe
CANARY_CLASS=com.termux.probe.HarnessCanary

if [[ $# -gt 1 || ( $# -eq 1 && "$1" != --preflight ) ]]; then
    printf 'usage: %s [--preflight]\n' "$0" >&2
    exit 64
fi
if [[ "${1:-}" == --preflight ]]; then
    th_pf_begin
    th_pf_need_ndk
    th_pf_need_clang
    th_pf_need_gradle
    th_pf_path 'unzip' "$UNZIP" exec
    th_pf_path 'abstract socket native source' "$HERE/src/native/abstract_socket_client.c" file
    th_pf_path 'generated termux-shared R.jar' "$REPO/termux-shared/build/intermediates/compile_r_class_jar/debug/generateDebugRFile/R.jar" file
    th_pf_path 'prebuilt arm64 liblocal-socket.so' "$(find "$REPO/termux-shared/build/intermediates/cxx/Debug" -type f -path '*/obj/local/arm64-v8a/liblocal-socket.so' -print -quit 2>/dev/null)" file
    th_pf_path 'cached termux-am-library v2.0.0' "$(find "$GRADLE_USER_HOME/caches/modules-2/files-2.1/com.termux/termux-am-library/v2.0.0" -type f -name 'termux-am-library-v2.0.0.aar' -print -quit 2>/dev/null)" file
    th_pf_path 'cached hiddenapibypass 6.1' "$(find "$GRADLE_USER_HOME/caches/modules-2/files-2.1/org.lsposed.hiddenapibypass/hiddenapibypass/6.1" -type f -name 'hiddenapibypass-6.1.aar' -print -quit 2>/dev/null)" file
    th_pf_path 'cached Guava 24.1-jre' "$(find "$GRADLE_USER_HOME/caches/modules-2/files-2.1/com.google.guava/guava/24.1-jre" -type f -name 'guava-24.1-jre.jar' -print -quit 2>/dev/null)" file
    th_pf_path 'am ART probe source' "$HERE/src/com/termux/probe/AmSocketArtProbe.java" file
    th_pf_path 'am package manager fixture' "$HERE/src/com/termux/probe/ProbePackageManager.java" file
    th_pf_path 'ART receipt helper' "$HERE/src/com/termux/probe/HarnessReceipt.java" file
    th_pf_path 'ART canary source' "$HERE/src/com/termux/probe/HarnessCanary.java" file
    th_pf_finish
    exit $?
fi

mkdir -p "$WORK_ROOT"
RUN_DIR="$(mktemp -d "$WORK_ROOT/am-socket-art-behavior.XXXXXXXX")"
mkdir -p "$RUN_DIR"/{tmp,home,cache,classes,dexout,native,in,android-data/dalvik-cache/arm64}
export XDG_CACHE_HOME="$RUN_DIR/cache"
LOG="$RUN_DIR/run.log"
exec 3>&1 4>&2
exec >"$LOG" 2>&1
finish() {
    local rc=$?
    trap - EXIT
    printf 'RECEIPT_DIR=%s\n' "$RUN_DIR" >&3
    if [[ -f "$LOG" ]]; then while IFS= read -r line || [[ -n "$line" ]]; do printf '%s\n' "$line" >&3; done < "$LOG"; fi
    printf 'RUN_EXIT_CODE=%s\n' "$rc" >&3
    exit "$rc"
}
trap finish EXIT

fail() { printf 'FAIL | %s\n' "$*"; exit 2; }
printf 'AM_SOCKET_ART_BEHAVIOR_START\n'
printf 'repo=%s\nbranch=%s\nhead=%s\nreceipt=%s\nwork_root=%s\nrun_uid=%s\n' \
    "$REPO" "$(git -C "$REPO" branch --show-current)" "$(git -C "$REPO" rev-parse HEAD)" "$RUN_DIR" "$WORK_ROOT" "$HOST_UID"
printf 'Android=%s sdk=%s SDK_ROOT=%s NDK_ROOT=%s ANDROID_JAR=%s APP_PROCESS=%s\n' \
    "$ANDROID_RELEASE" "$ANDROID_API" "$SDK_ROOT" "$NDK_ROOT" "$ANDROID_JAR" "$APP_PROCESS"

TERMUX_AM_AAR="$(find "$GRADLE_USER_HOME/caches/modules-2/files-2.1/com.termux/termux-am-library/v2.0.0" \
    -type f -name 'termux-am-library-v2.0.0.aar' -print 2>/dev/null | sort | tail -n 1)"
HIDDEN_API_AAR="$(find "$GRADLE_USER_HOME/caches/modules-2/files-2.1/org.lsposed.hiddenapibypass/hiddenapibypass/6.1" \
    -type f -name 'hiddenapibypass-6.1.aar' -print 2>/dev/null | sort | tail -n 1)"
GUAVA_JAR="$(find "$GRADLE_USER_HOME/caches/modules-2/files-2.1/com.google.guava/guava/24.1-jre" \
    -type f -name 'guava-24.1-jre.jar' -print 2>/dev/null | sort | tail -n 1)"
[[ -n "$TERMUX_AM_AAR" ]] || fail 'cached termux-am-library v2.0.0 AAR missing; network access is disabled'
[[ -n "$HIDDEN_API_AAR" ]] || fail 'cached hiddenapibypass 6.1 AAR missing; network access is disabled'
[[ -n "$GUAVA_JAR" ]] || fail 'cached Guava 24.1-jre jar missing; network access is disabled'
R_JAR="$REPO/termux-shared/build/intermediates/compile_r_class_jar/debug/generateDebugRFile/R.jar"
[[ -f "$R_JAR" ]] || fail "generated termux-shared R.jar missing: $R_JAR"
NATIVE_LIBRARY="$(find "$REPO/termux-shared/build/intermediates/cxx/Debug" -type f \
    -path '*/obj/local/arm64-v8a/liblocal-socket.so' -print 2>/dev/null | sort | tail -n 1)"
[[ -n "$NATIVE_LIBRARY" && -f "$NATIVE_LIBRARY" ]] || fail 'prebuilt termux-shared arm64 liblocal-socket.so missing'

if ! th_gradle :termux-shared:compileDebugJavaWithJavac >"$RUN_DIR/gradle-compile.log" 2>&1; then
    cat "$RUN_DIR/gradle-compile.log"
    fail 'locked offline Gradle compileDebugJavaWithJavac failed'
fi
cat "$RUN_DIR/gradle-compile.log"
SHARED_CLASSES="$REPO/termux-shared/build/intermediates/javac/debug/compileDebugJavaWithJavac/classes"
[[ -d "$SHARED_CLASSES" ]] || fail "compiled termux-shared classes missing: $SHARED_CLASSES"
"$JAR" cf "$RUN_DIR/in/termux-shared.jar" -C "$SHARED_CLASSES" .
"$UNZIP" -p "$TERMUX_AM_AAR" classes.jar > "$RUN_DIR/in/termux-am.jar"
"$UNZIP" -p "$HIDDEN_API_AAR" classes.jar > "$RUN_DIR/in/hiddenapibypass.jar"
cp "$GUAVA_JAR" "$RUN_DIR/in/guava.jar"
[[ -s "$RUN_DIR/in/termux-am.jar" && -s "$RUN_DIR/in/hiddenapibypass.jar" && -s "$RUN_DIR/in/guava.jar" ]] || fail 'could not stage cached runtime dependencies'

mapfile -t JAVA_SOURCES < <(find "$HERE/src/com/termux/probe" -type f -name '*.java' -print | sort)
[[ ${#JAVA_SOURCES[@]} -ge 4 ]] || fail "expected production probe, receipt, canary, and package-manager Java sources; found ${#JAVA_SOURCES[@]}"
"$JAVAC" -source 8 -target 8 -Xlint:-options \
    -cp "$SHARED_CLASSES:$R_JAR:$RUN_DIR/in/termux-am.jar:$RUN_DIR/in/guava.jar:$ANDROID_JAR" \
    -d "$RUN_DIR/classes" "${JAVA_SOURCES[@]}" >"$RUN_DIR/javac.log" 2>&1
cat "$RUN_DIR/javac.log"
"$JAR" cf "$RUN_DIR/in/probe.jar" -C "$RUN_DIR/classes" .

if ! th_d8_classes "$RUN_DIR/dexout" 26 "$RUN_DIR/in/termux-shared.jar" "$R_JAR" \
        "$RUN_DIR/in/termux-am.jar" "$RUN_DIR/in/hiddenapibypass.jar" "$RUN_DIR/in/guava.jar" "$RUN_DIR/in/probe.jar"; then
    fail 'all D8 candidates failed to emit a valid classes.dex'
fi
cp "$DEX_RESULT" "$RUN_DIR/classes.dex"
th_package_dex "$RUN_DIR/classes.dex" "$RUN_DIR/classes.jar"
cp "$NATIVE_LIBRARY" "$RUN_DIR/native/liblocal-socket.so"
if ! "$CC" --target="aarch64-unknown-linux-android$COMPILE_SDK_VERSION" -std=c11 -O2 -fPIC -shared \
    -I"$JNI_INCLUDE" "$HERE/src/native/abstract_socket_client.c" \
    -o "$RUN_DIR/native/libam-socket-client.so" >"$RUN_DIR/native-client-build.log" 2>&1; then
    cat "$RUN_DIR/native-client-build.log"
    fail 'abstract socket client connector build failed'
fi
chmod 0444 "$RUN_DIR/classes.dex" "$RUN_DIR/classes.jar" "$RUN_DIR/native/liblocal-socket.so" "$RUN_DIR/native/libam-socket-client.so"
for readonly_file in "$RUN_DIR/classes.dex" "$RUN_DIR/classes.jar" "$RUN_DIR/native/liblocal-socket.so" "$RUN_DIR/native/libam-socket-client.so"; do
    mode="$(stat -c %a "$readonly_file")"
    [[ "$mode" == 444 ]] || fail "ART input is not read-only: $readonly_file mode=$mode"
done
printf 'ART_INPUTS_READ_ONLY=true dex=%s local_socket_native=%s abstract_client_native=%s\n' \
    "$(stat -c %s "$RUN_DIR/classes.dex")" "$(stat -c %s "$RUN_DIR/native/liblocal-socket.so")" \
    "$(stat -c %s "$RUN_DIR/native/libam-socket-client.so")"
printf 'native_source=%s\n' "$NATIVE_LIBRARY"
printf 'native_sha256=%s\n' "$(sha256sum "$RUN_DIR/native/liblocal-socket.so" | cut -d ' ' -f 1)"
printf 'client_native_sha256=%s\n' "$(sha256sum "$RUN_DIR/native/libam-socket-client.so" | cut -d ' ' -f 1)"
printf 'dex_sha256=%s\n' "$(sha256sum "$RUN_DIR/classes.dex" | cut -d ' ' -f 1)"

th_build_canary "$RUN_DIR" "$HERE/src/com/termux/probe/HarnessCanary.java" 26
th_run_canary "$RUN_DIR" "$HARNESS_NAME" "$CANARY_CLASS" "$RUN_DIR/native"
cat "$RUN_DIR/canary.receipt"

set +e
th_run_app_process "$RUN_DIR" "$RUN_DIR/classes.jar" "$RUN_DIR/native" \
    "$RUN_DIR/probe.receipt" "$RUN_DIR/app-process.log" 45 "$MAIN_CLASS" \
    "$RUN_DIR/native/liblocal-socket.so" "$RUN_DIR/native/libam-socket-client.so"
APP_PROCESS_RC=$?
set -e
if [[ -s "$RUN_DIR/probe.receipt" ]]; then cat "$RUN_DIR/probe.receipt"; fi
if (( APP_PROCESS_RC != 0 )); then fail "app_process64 exit=$APP_PROCESS_RC; receipt=$RUN_DIR/probe.receipt"; fi
for proof in \
    'PASS | complete am response |' \
    'PASS | early-close write failure |' \
    'PASS | next client after early close |' \
    'PASS | socket descriptors return to baseline |'; do
    grep -qF "$proof" "$RUN_DIR/probe.receipt" || fail "missing receipt witness: $proof"
done
grep -qF 'AM_SOCKET_ART_BEHAVIOR_PASS' "$RUN_DIR/probe.receipt" || fail 'ART probe receipt omitted PASS marker'
cp "$RUN_DIR/probe.receipt" "$RUN_DIR/proof-summary.txt"
printf 'AM_SOCKET_ART_RUN_PASS\n' >> "$RUN_DIR/proof-summary.txt"
printf 'AM_SOCKET_ART_RUN_PASS\n'
exit 0
