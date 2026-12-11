#!/data/data/com.termux/files/usr/bin/bash
# Run the real termux-shared am/local-socket path under Android app_process64.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../.." && pwd)"
ORIGINAL_HOME="${HOME:?HOME must be set}"
PREFIX_DIR="${PREFIX:-/data/data/com.termux/files/usr}"
SDK_ROOT="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$ORIGINAL_HOME/android-sdk}}"
RECEIPT_ROOT="$ORIGINAL_HOME/.hermes/cache/scratch/sa-i"
APP_PROCESS="${APP_PROCESS:-/system/bin/app_process64}"
JAVAC="${JAVAC:-$PREFIX_DIR/bin/javac}"
JAR="${JAR:-$PREFIX_DIR/bin/jar}"
JAVA="${JAVA:-$PREFIX_DIR/bin/java}"
CC="${CC:-$PREFIX_DIR/bin/clang}"
NDK_ROOT="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-$SDK_ROOT/ndk/30.0.15729638}}"
JNI_INCLUDE="$NDK_ROOT/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/include"
ANDROID_JAR=""
D8_CANDIDATES=()

mkdir -p "$RECEIPT_ROOT"
RUN_DIR="$(mktemp -d "$RECEIPT_ROOT/am-socket-art-XXXXXXXX")"
mkdir -p "$RUN_DIR/tmp" "$RUN_DIR/home" "$RUN_DIR/cache" "$RUN_DIR/classes" \
    "$RUN_DIR/dexout" "$RUN_DIR/native" "$RUN_DIR/in" "$RUN_DIR/android-data/dalvik-cache"
export TMPDIR="$RUN_DIR/tmp"
export XDG_CACHE_HOME="$RUN_DIR/cache"
LOG="$RUN_DIR/run.log"
exec 3>&1
exec >"$LOG" 2>&1

finish() {
    local rc=$?
    trap - EXIT
    printf 'RUN_EXIT_CODE=%s\n' "$rc" >> "$LOG"
    printf 'RECEIPT_DIR=%s\n' "$RUN_DIR" >&3
    while IFS= read -r line || [[ -n "$line" ]]; do printf '%s\n' "$line" >&3; done < "$LOG"
    exit "$rc"
}
trap finish EXIT

fail() {
    printf 'FAIL | %s\n' "$*"
    exit 2
}

printf 'AM_SOCKET_ART_BEHAVIOR_START\n'
printf 'repo=%s\n' "$REPO"
printf 'receipt=%s\n' "$RUN_DIR"
printf 'tmpdir=%s\n' "$TMPDIR"

repo_root="$(git -C "$REPO" rev-parse --show-toplevel 2>&1)" || fail "git root lookup failed: $repo_root"
[[ "$repo_root" == "$REPO" ]] || fail "git root mismatch: $repo_root"
repo_head="$(git -C "$REPO" rev-parse HEAD 2>&1)" || fail "could not record repo HEAD: $repo_head"
printf 'repo_head=%s\n' "$repo_head"

for candidate in \
    "$SDK_ROOT/platforms/android-36/android.jar" \
    "$SDK_ROOT/platforms/android-36.1/android.jar" \
    "$SDK_ROOT/platforms/android-35/android.jar"; do
    if [[ -f "$candidate" ]]; then ANDROID_JAR="$candidate"; break; fi
done
[[ -n "$ANDROID_JAR" ]] || fail "no supported android.jar under $SDK_ROOT/platforms"

if [[ -n "${D8:-}" ]]; then
    D8_CANDIDATES=("$D8")
else
    while IFS= read -r candidate; do D8_CANDIDATES+=("$candidate"); done < <(
        find "$SDK_ROOT/build-tools" -maxdepth 2 -type f -name d8 -print 2>/dev/null | sort -V -r
    )
fi
((${#D8_CANDIDATES[@]} > 0)) || fail "no d8 found under $SDK_ROOT/build-tools"

TERMUX_AM_AAR=""
for candidate in "$ORIGINAL_HOME"/.gradle/caches/modules-2/files-2.1/com.termux/termux-am-library/v2.0.0/*/termux-am-library-v2.0.0.aar; do
    if [[ -f "$candidate" ]]; then TERMUX_AM_AAR="$candidate"; break; fi
done
[[ -n "$TERMUX_AM_AAR" ]] || fail "cached termux-am-library v2.0.0 AAR missing; network access is intentionally disabled"

HIDDEN_API_AAR=""
for candidate in "$ORIGINAL_HOME"/.gradle/caches/modules-2/files-2.1/org.lsposed.hiddenapibypass/hiddenapibypass/6.1/*/hiddenapibypass-6.1.aar; do
    if [[ -f "$candidate" ]]; then HIDDEN_API_AAR="$candidate"; break; fi
done
[[ -n "$HIDDEN_API_AAR" ]] || fail "cached hiddenapibypass 6.1 AAR missing; network access is intentionally disabled"

GUAVA_JAR=""
for candidate in "$ORIGINAL_HOME"/.gradle/caches/modules-2/files-2.1/com.google.guava/guava/24.1-jre/*/guava-24.1-jre.jar; do
    if [[ -f "$candidate" ]]; then GUAVA_JAR="$candidate"; break; fi
done
[[ -n "$GUAVA_JAR" ]] || fail "cached Guava 24.1-jre jar missing; network access is intentionally disabled"

mapfile -t NATIVE_CANDIDATES < <(
    find "$REPO/termux-shared/build/intermediates/cxx/Debug" -type f \
        -path '*/obj/local/arm64-v8a/liblocal-socket.so' -print 2>/dev/null | sort
)
((${#NATIVE_CANDIDATES[@]} > 0)) || fail "prebuilt termux-shared arm64 liblocal-socket.so missing (native Gradle builds are outside this probe)"
NATIVE_LIBRARY="${NATIVE_CANDIDATES[${#NATIVE_CANDIDATES[@]}-1]}"

preflight_error=0
for executable in "$JAVAC" "$JAR" "$CC" "$APP_PROCESS"; do
    if [[ ! -x "$executable" ]]; then
        printf 'missing executable: %s\n' "$executable"
        preflight_error=1
    fi
done
for executable in "$PREFIX_DIR/bin/unzip" "$PREFIX_DIR/bin/timeout" "$PREFIX_DIR/bin/flock" "$PREFIX_DIR/bin/chmod"; do
    if [[ ! -x "$executable" ]]; then
        printf 'missing executable: %s\n' "$executable"
        preflight_error=1
    fi
done
if [[ ! -f "$REPO/gradlew" || ! -f "$REPO/termux-shared/build/intermediates/compile_r_class_jar/debug/generateDebugRFile/R.jar" || ! -f "$JNI_INCLUDE/jni.h" || ! -f "$HERE/src/native/abstract_socket_client.c" ]]; then
    printf 'missing gradlew, generated termux-shared R.jar, NDK jni.h, or abstract socket client source\n'
    preflight_error=1
fi
if (( preflight_error )); then
    printf 'FAIL | preflight | required tool or generated resource missing\n'
    exit 2
fi

cd "$REPO"
set +e
flock "$ORIGINAL_HOME/.hermes/cache/scratch/gradle-b4.lock" \
    bash ./gradlew --offline --console=plain -PndkVersion=30.0.15729638 \
    :termux-shared:compileDebugJavaWithJavac > "$RUN_DIR/gradle-compile.log" 2>&1
gradle_rc=$?
set -e
if (( gradle_rc != 0 )); then
    printf 'FAIL | Gradle compileDebugJavaWithJavac | exit=%s; see %s\n' "$gradle_rc" "$RUN_DIR/gradle-compile.log"
    exit 1
fi
printf 'PASS | Gradle compileDebugJavaWithJavac | offline, locked, exit=0\n'

SHARED_CLASSES="$REPO/termux-shared/build/intermediates/javac/debug/compileDebugJavaWithJavac/classes"
R_JAR="$REPO/termux-shared/build/intermediates/compile_r_class_jar/debug/generateDebugRFile/R.jar"
[[ -d "$SHARED_CLASSES" ]] || fail "compiled termux-shared classes missing: $SHARED_CLASSES"
[[ -f "$R_JAR" ]] || fail "generated termux-shared R.jar missing: $R_JAR"

"$JAR" cf "$RUN_DIR/in/termux-shared.jar" -C "$SHARED_CLASSES" .
"$PREFIX_DIR/bin/unzip" -p "$TERMUX_AM_AAR" classes.jar > "$RUN_DIR/in/termux-am.jar"
"$PREFIX_DIR/bin/unzip" -p "$HIDDEN_API_AAR" classes.jar > "$RUN_DIR/in/hiddenapibypass.jar"
cp "$GUAVA_JAR" "$RUN_DIR/in/guava.jar"
[[ -s "$RUN_DIR/in/termux-am.jar" && -s "$RUN_DIR/in/hiddenapibypass.jar" && -s "$RUN_DIR/in/guava.jar" ]] || fail "could not stage cached runtime dependency jars"

mapfile -t JAVA_SOURCES < <(find "$HERE/src" -type f -name '*.java' -print | sort)
((${#JAVA_SOURCES[@]} == 2)) || fail "expected exactly two owned Java sources; found ${#JAVA_SOURCES[@]}"
set +e
"$JAVAC" -source 8 -target 8 -Xlint:-options \
    -cp "$SHARED_CLASSES:$R_JAR:$RUN_DIR/in/termux-am.jar:$RUN_DIR/in/guava.jar:$ANDROID_JAR" \
    -d "$RUN_DIR/classes" "${JAVA_SOURCES[@]}" > "$RUN_DIR/javac.log" 2>&1
javac_rc=$?
set -e
if (( javac_rc != 0 )); then
    printf 'FAIL | javac probe sources | exit=%s\n' "$javac_rc"
    while IFS= read -r line || [[ -n "$line" ]]; do printf '%s\n' "$line"; done < "$RUN_DIR/javac.log"
    exit 1
fi
"$JAR" cf "$RUN_DIR/in/probe.jar" -C "$RUN_DIR/classes" .

D8_SELECTED=""
d8_index=0
for candidate in "${D8_CANDIDATES[@]}"; do
    d8_index=$((d8_index + 1))
    [[ -x "$candidate" ]] || { printf 'D8 candidate not executable: %s\n' "$candidate"; continue; }
    rm -rf "$RUN_DIR/dexout"
    mkdir -p "$RUN_DIR/dexout"
    d8_log="$RUN_DIR/d8-$d8_index.log"
    set +e
    "$candidate" --lib "$ANDROID_JAR" --min-api 26 --output "$RUN_DIR/dexout" \
        "$RUN_DIR/in/termux-shared.jar" "$R_JAR" "$RUN_DIR/in/termux-am.jar" \
        "$RUN_DIR/in/hiddenapibypass.jar" "$RUN_DIR/in/guava.jar" "$RUN_DIR/in/probe.jar" > "$d8_log" 2>&1
    d8_rc=$?
    set -e
    if (( d8_rc == 0 )) && [[ -s "$RUN_DIR/dexout/classes.dex" ]]; then
        D8_SELECTED="$candidate"
        break
    fi
    printf 'D8 produced no usable classes.dex: candidate=%s exit=%s log=%s\n' "$candidate" "$d8_rc" "$d8_log"
done
[[ -n "$D8_SELECTED" ]] || fail "all newest-first d8 candidates failed to emit a nonempty classes.dex"
printf 'PASS | D8 output verified | tool=%s dex_bytes=%s\n' "$D8_SELECTED" "$(stat -c %s "$RUN_DIR/dexout/classes.dex")"

cp "$RUN_DIR/dexout/classes.dex" "$RUN_DIR/classes.dex"
"$JAR" cf "$RUN_DIR/classes.jar" -C "$RUN_DIR" classes.dex
cp "$NATIVE_LIBRARY" "$RUN_DIR/native/liblocal-socket.so"
set +e
"$CC" --target=aarch64-unknown-linux-android36 -std=c11 -O2 -fPIC -shared \
    -I"$JNI_INCLUDE" "$HERE/src/native/abstract_socket_client.c" \
    -o "$RUN_DIR/native/libam-socket-client.so" > "$RUN_DIR/native-client-build.log" 2>&1
native_client_rc=$?
set -e
if (( native_client_rc != 0 )); then
    printf 'FAIL | abstract socket client connector build | exit=%s\n' "$native_client_rc"
    while IFS= read -r line || [[ -n "$line" ]]; do printf '%s\n' "$line"; done < "$RUN_DIR/native-client-build.log"
    exit 1
fi
chmod 0444 "$RUN_DIR/classes.dex" "$RUN_DIR/classes.jar" \
    "$RUN_DIR/native/liblocal-socket.so" "$RUN_DIR/native/libam-socket-client.so"
for readonly_file in "$RUN_DIR/classes.dex" "$RUN_DIR/classes.jar" \
    "$RUN_DIR/native/liblocal-socket.so" "$RUN_DIR/native/libam-socket-client.so"; do
    mode="$(stat -c %a "$readonly_file")"
    [[ "$mode" == 444 ]] || fail "ART input is not read-only: $readonly_file mode=$mode"
done
printf 'ART_INPUTS_READ_ONLY=true dex=%s local_socket_native=%s abstract_client_native=%s\n' \
    "$(stat -c %s "$RUN_DIR/classes.dex")" \
    "$(stat -c %s "$RUN_DIR/native/liblocal-socket.so")" \
    "$(stat -c %s "$RUN_DIR/native/libam-socket-client.so")"
printf 'native_source=%s\n' "$NATIVE_LIBRARY"
printf 'native_sha256=%s\n' "$(sha256sum "$RUN_DIR/native/liblocal-socket.so" | cut -d ' ' -f 1)"
printf 'client_native_sha256=%s\n' "$(sha256sum "$RUN_DIR/native/libam-socket-client.so" | cut -d ' ' -f 1)"
printf 'dex_sha256=%s\n' "$(sha256sum "$RUN_DIR/classes.dex" | cut -d ' ' -f 1)"

export HOME="$RUN_DIR/home"
set +e
ANDROID_DATA="$RUN_DIR/android-data" ANDROID_ROOT=/system \
    ANDROID_RUNTIME_ROOT=/apex/com.android.runtime \
    TMPDIR="$RUN_DIR/tmp" HOME="$RUN_DIR/home" \
    CLASSPATH="$RUN_DIR/classes.jar" \
    LD_LIBRARY_PATH="$RUN_DIR/native:$PREFIX_DIR/lib" \
    timeout 45s "$APP_PROCESS" /system/bin com.termux.probe.AmSocketArtProbe \
    "$RUN_DIR/native/liblocal-socket.so" "$RUN_DIR/native/libam-socket-client.so" \
    > "$RUN_DIR/app-process.log" 2>&1
app_process_rc=$?
set -e
while IFS= read -r line || [[ -n "$line" ]]; do printf '%s\n' "$line"; done < "$RUN_DIR/app-process.log"
if (( app_process_rc != 0 )); then
    printf 'FAIL | app_process64 | exit=%s; complete output=%s\n' "$app_process_rc" "$RUN_DIR/app-process.log"
    exit 1
fi
if ! grep -qF 'AM_SOCKET_ART_BEHAVIOR_PASS' "$RUN_DIR/app-process.log"; then
    fail "app_process64 exited 0 without the complete probe pass marker"
fi
for proof in \
    'PASS | complete am response |' \
    'PASS | early-close write failure |' \
    'PASS | next client after early close |' \
    'PASS | socket descriptors return to baseline |'; do
    grep -qF "$proof" "$RUN_DIR/app-process.log" || fail "missing required witness: $proof"
done
cp "$RUN_DIR/app-process.log" "$RUN_DIR/proof-summary.txt"
printf 'AM_SOCKET_ART_RUN_PASS\n'
exit 0
