#!/data/data/com.termux/files/usr/bin/bash
# Red/green local-socket behavior proofs. All generated files stay under a
# new receipt directory in ~/.hermes/cache/scratch/local-socket-port/.
set -uo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../.." && pwd)"
ORIGINAL_HOME="${HOME:?HOME must be set}"
PREFIX_DIR="${PREFIX:-/data/data/com.termux/files/usr}"
RECEIPT_ROOT="$ORIGINAL_HOME/.hermes/cache/scratch/local-socket-port"
mkdir -p "$RECEIPT_ROOT" || exit 2
RUN_DIR="$(mktemp -d "$RECEIPT_ROOT/run-XXXXXXXX")" || exit 2
WORK="$RUN_DIR"
mkdir -p "$WORK/tmp" "$WORK/home" "$WORK/cache" "$WORK/source" "$WORK/bin"
export TMPDIR="$WORK/tmp"
export XDG_CACHE_HOME="$WORK/cache"
export HOME="$WORK/home"
LOG="$WORK/run.log"
PROOF_SUMMARY="$WORK/proof-summary.txt"
: > "$PROOF_SUMMARY"
exec 3>&1
exec > "$LOG" 2>&1

finish() {
    local rc=$?
    trap - EXIT
    printf 'RECEIPT_DIR=%s\n' "$RUN_DIR" >&3
    cat "$LOG" >&3
    printf 'RUN_EXIT_CODE=%s\n' "$rc" >&3
    exit "$rc"
}
trap finish EXIT

export GIT_OPTIONAL_LOCKS=0
printf 'LOCAL_SOCKET_BEHAVIOR_START\n'
printf 'repo=%s\n' "$REPO"
printf 'tmpdir=%s\n' "$TMPDIR"
printf 'receipt=%s\n' "$RUN_DIR"

repo_root="$(git -C "$REPO" rev-parse --show-toplevel 2>&1)"
if [[ "$repo_root" != "$REPO" ]]; then
    printf 'FAIL | preflight | git root mismatch: %s\n' "$repo_root"
    exit 2
fi

SDK_ROOT="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$ORIGINAL_HOME/android-sdk}}"
NDK_ROOT="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-$SDK_ROOT/ndk/30.0.15729638}}"
CXX="${CXX:-$PREFIX_DIR/bin/clang++}"
CC="${CC:-$PREFIX_DIR/bin/clang}"
JAVAC="${JAVAC:-$PREFIX_DIR/bin/javac}"
JAVA="${JAVA:-$PREFIX_DIR/bin/java}"
D8="${D8:-$PREFIX_DIR/bin/d8}"
APP_PROCESS="${APP_PROCESS:-/system/bin/app_process64}"
TARGET="aarch64-unknown-linux-android36"
JNI_INCLUDE=""
ANDROID_JAR=""

if [[ -d "$NDK_ROOT" ]]; then
    jni_header="$(find "$NDK_ROOT" -type f -path '*/sysroot/usr/include/jni.h' -print -quit 2>/dev/null)"
    [[ -n "$jni_header" ]] && JNI_INCLUDE="$(dirname "$jni_header")"
fi
if [[ ! -x "$D8" ]]; then
    D8=""
    if [[ -d "$SDK_ROOT/build-tools" ]]; then
        while IFS= read -r candidate; do D8="$candidate"; done < <(
            find "$SDK_ROOT/build-tools" -maxdepth 2 -type f -name d8 -print 2>/dev/null | sort -V
        )
    fi
fi
for candidate in \
    "$SDK_ROOT/platforms/android-36/android.jar" \
    "$SDK_ROOT/platforms/android-36.1/android.jar" \
    "$SDK_ROOT/platforms/android-35/android.jar"; do
    if [[ -f "$candidate" ]]; then ANDROID_JAR="$candidate"; break; fi
done
ASAN_RUNTIME="$(find "$PREFIX_DIR/lib/clang" -type f -name 'libclang_rt.asan.so' -print -quit 2>/dev/null)"

printf 'toolchain: CC=%s CXX=%s JAVAC=%s JAVA=%s D8=%s\n' "$CC" "$CXX" "$JAVAC" "$JAVA" "$D8"
printf 'toolchain: NDK=%s JNI_INCLUDE=%s ANDROID_JAR=%s ASAN_RUNTIME=%s\n' \
       "$NDK_ROOT" "$JNI_INCLUDE" "$ANDROID_JAR" "$ASAN_RUNTIME"
printf 'toolchain: APP_PROCESS=%s\n' "$APP_PROCESS"

preflight_error=0
for path in "$CC" "$CXX" "$JAVAC" "$JAVA" "$D8" "$APP_PROCESS"; do
    if [[ -z "$path" || ! -x "$path" ]]; then
        printf 'missing executable: %s\n' "$path"
        preflight_error=1
    fi
done
for path in "$JNI_INCLUDE/jni.h" "$ANDROID_JAR" "$ASAN_RUNTIME" "$HERE/src/stubinc/android/log.h"; do
    if [[ -z "$path" || ! -f "$path" ]]; then
        printf 'missing required file: %s\n' "$path"
        preflight_error=1
    fi
done
if ! command -v timeout >/dev/null 2>&1; then
    printf 'missing required command: timeout\n'
    preflight_error=1
fi
if (( preflight_error )); then
    printf 'FAIL | readNative ASan | toolchain preflight failed\n' | tee -a "$PROOF_SUMMARY"
    printf 'FAIL | accept close/shutdown C probes | toolchain preflight failed\n' | tee -a "$PROOF_SUMMARY"
    printf 'FAIL | bare ART shutdown probe | toolchain preflight failed\n' | tee -a "$PROOF_SUMMARY"
    printf 'FAIL | Java/native path boundary | toolchain preflight failed\n' | tee -a "$PROOF_SUMMARY"
    exit 1
fi

{
    printf 'repo_head=%s\n' "$(git -C "$REPO" rev-parse HEAD)"
    printf 'branch=%s\n' "$(git -C "$REPO" branch --show-current)"
    for ref in 'dd9773fc^' dd9773fc '250c844e^' 250c844e '8ae6cd7c^' 8ae6cd7c; do
        printf '%s %s\n' "$ref" "$(git -C "$REPO" rev-parse "$ref")"
    done
} > "$WORK/revision-manifest.txt"

CPP_PATH="termux-shared/src/main/cpp/local-socket.cpp"
MANAGER_PATH="termux-shared/src/main/java/com/termux/shared/net/socket/local/LocalSocketManager.java"
SERVER_PATH="termux-shared/src/main/java/com/termux/shared/net/socket/local/LocalServerSocket.java"

extract_source() {
    local ref="$1" path="$2" output="$3"
    mkdir -p "$(dirname "$output")"
    git -C "$REPO" show "$ref:$path" > "$output"
}

source_error=0
extract_source 'dd9773fc^' "$CPP_PATH" "$WORK/source/read/red/local-socket.cpp" || source_error=1
extract_source dd9773fc "$CPP_PATH" "$WORK/source/read/green/local-socket.cpp" || source_error=1
extract_source '250c844e^' "$CPP_PATH" "$WORK/source/accept/red/local-socket.cpp" || source_error=1
extract_source 250c844e "$CPP_PATH" "$WORK/source/accept/green/local-socket.cpp" || source_error=1
for ref_arm in '250c844e^ red' '250c844e green'; do
    read -r ref arm <<< "$ref_arm"
    extract_source "$ref" "$MANAGER_PATH" "$WORK/source/accept/$arm/LocalSocketManager.java" || source_error=1
    extract_source "$ref" "$SERVER_PATH" "$WORK/source/accept/$arm/LocalServerSocket.java" || source_error=1
done
extract_source '8ae6cd7c^' "$CPP_PATH" "$WORK/source/boundary/red/local-socket.cpp" || source_error=1
extract_source 8ae6cd7c "$CPP_PATH" "$WORK/source/boundary/green/local-socket.cpp" || source_error=1
extract_source '8ae6cd7c^' "$SERVER_PATH" "$WORK/source/boundary/red/LocalServerSocket.java" || source_error=1
extract_source 8ae6cd7c "$SERVER_PATH" "$WORK/source/boundary/green/LocalServerSocket.java" || source_error=1

failure=0
mark() {
    local verdict="$1" proof="$2" witness="$3"
    printf '%s | %s | %s\n' "$verdict" "$proof" "$witness" | tee -a "$PROOF_SUMMARY"
    [[ "$verdict" == PASS ]] || failure=1
}

# 1. RED/GREEN: short-read continuation overrun in readNative.
read_red_bin="$WORK/bin/readNative-red"
read_green_bin="$WORK/bin/readNative-green"
read_red_log="$WORK/readNative-red.log"
read_green_log="$WORK/readNative-green.log"
read_build_ok=1
for arm in red green; do
    source_file="$WORK/source/read/$arm/local-socket.cpp"
    output_bin="$WORK/bin/readNative-$arm"
    build_log="$WORK/readNative-$arm-build.log"
    if ! "$CXX" --target="$TARGET" -std=c++17 -O1 -g -fsanitize=address \
            -fno-omit-frame-pointer -idirafter "$JNI_INCLUDE" -I"$HERE/src/stubinc" \
            "$source_file" "$HERE/src/read_native_fixture.cpp" -pthread -o "$output_bin" \
            > "$build_log" 2>&1; then
        printf 'readNative %s build failed; see %s\n' "$arm" "$build_log"
        cat "$build_log"
        read_build_ok=0
    fi
done
if (( read_build_ok )); then
    ASAN_DIR="$(dirname "$ASAN_RUNTIME")"
    set +e
    (ulimit -c 0; ASAN_OPTIONS='abort_on_error=1:detect_leaks=0' \
        LD_LIBRARY_PATH="$ASAN_DIR:$PREFIX_DIR/lib${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}" \
        timeout 15s "$read_red_bin") > "$read_red_log" 2>&1
    read_red_rc=$?
    (ulimit -c 0; ASAN_OPTIONS='abort_on_error=1:detect_leaks=0' \
        LD_LIBRARY_PATH="$ASAN_DIR:$PREFIX_DIR/lib${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}" \
        timeout 15s "$read_green_bin") > "$read_green_log" 2>&1
    read_green_rc=$?
    red_witness="$(grep -E 'ERROR: AddressSanitizer: heap-buffer-overflow|WRITE of size 4|Java_com_termux_shared_net_socket_local_LocalSocketManager_readNative' "$read_red_log" | tr '\n' ';' | sed 's/;$//')"
    green_witness="$(grep -F 'SURVIVED_OK' "$read_green_log" | tail -n 1)"
    if [[ "$read_red_rc" == 134 ]] && grep -qF 'heap-buffer-overflow' "$read_red_log" && \
       grep -qF 'WRITE of size 4' "$read_red_log" && \
       grep -qF 'Java_com_termux_shared_net_socket_local_LocalSocketManager_readNative' "$read_red_log" && \
       [[ "$read_green_rc" == 0 ]] && [[ -n "$green_witness" ]] && \
       ! grep -qF 'ERROR: AddressSanitizer' "$read_green_log"; then
        mark PASS 'readNative ASan RED/GREEN' "RED exit=$read_red_rc $red_witness; GREEN exit=$read_green_rc $green_witness"
    else
        mark FAIL 'readNative ASan RED/GREEN' "RED exit=$read_red_rc $red_witness; GREEN exit=$read_green_rc $green_witness"
    fi
else
    mark FAIL 'readNative ASan RED/GREEN' "compile failed; logs=$WORK/readNative-*-build.log"
fi

# 2. C syscall fact probes: close does not wake, shutdown does.
accept_red_bin="$WORK/bin/probe-close-wake"
accept_green_bin="$WORK/bin/probe-shutdown-wake"
accept_red_log="$WORK/accept-close.log"
accept_green_log="$WORK/accept-shutdown.log"
accept_build_ok=1
if ! "$CC" --target="$TARGET" -D_GNU_SOURCE -std=c11 -O2 -Wall -Wextra -pthread \
        "$HERE/src/accept/probe_close_wake.c" -o "$accept_red_bin" \
        > "$WORK/accept-close-build.log" 2>&1; then
    accept_build_ok=0
    cat "$WORK/accept-close-build.log"
fi
if ! "$CC" --target="$TARGET" -D_GNU_SOURCE -std=c11 -O2 -Wall -Wextra -pthread \
        "$HERE/src/accept/probe_shutdown_wake.c" -o "$accept_green_bin" \
        > "$WORK/accept-shutdown-build.log" 2>&1; then
    accept_build_ok=0
    cat "$WORK/accept-shutdown-build.log"
fi
if (( accept_build_ok )); then
    set +e
    timeout 8s "$accept_red_bin" > "$accept_red_log" 2>&1
    accept_red_rc=$?
    timeout 8s "$accept_green_bin" > "$accept_green_log" 2>&1
    accept_green_rc=$?
    close_witness="$(grep -F 'RESULT:' "$accept_red_log" | tail -n 1)"
    shutdown_witness="$(grep -F 'RESULT:' "$accept_green_log" | tail -n 1)"
    if [[ "$accept_red_rc" == 0 ]] && [[ "$accept_green_rc" == 0 ]] && \
       grep -qF 'RESULT: accept STILL BLOCKED after close()' "$accept_red_log" && \
       grep -qF 'RESULT: accept returned ret=-1 errno=22 after shutdown()' "$accept_green_log"; then
        mark PASS 'accept close/shutdown C probes' "close: $close_witness; shutdown: $shutdown_witness"
    else
        mark FAIL 'accept close/shutdown C probes' "close exit=$accept_red_rc $close_witness; shutdown exit=$accept_green_rc $shutdown_witness"
    fi
else
    mark FAIL 'accept close/shutdown C probes' "compile failed; logs=$WORK/accept-*-build.log"
fi

# 3. Bare ART: real JNI library RED close-only vs GREEN shutdown + accept retry.
art_build_ok=1
for arm in red green; do
    mkdir -p "$WORK/art/$arm"
    if ! "$CXX" --target="$TARGET" -std=c++17 -O2 -fPIC -shared \
            -idirafter "$JNI_INCLUDE" -I"$HERE/src/stubinc" \
            "$WORK/source/accept/$arm/local-socket.cpp" \
            -o "$WORK/art/$arm/liblocal-socket.so" \
            > "$WORK/art/$arm/build.log" 2>&1; then
        art_build_ok=0
        printf 'bare ART %s native build failed\n' "$arm"
        cat "$WORK/art/$arm/build.log"
    fi
done
if (( art_build_ok )); then
    mkdir -p "$WORK/art/classes" "$WORK/art/dex" "$WORK/art/android-data/dalvik-cache"
    mapfile -t JAVA_SOURCES < <(find "$HERE/src/java" -type f -name '*.java' -print | sort)
    if ! "$JAVAC" -source 8 -target 8 -J-Duser.home="$WORK/home" \
            -d "$WORK/art/classes" "${JAVA_SOURCES[@]}" > "$WORK/art/javac.log" 2>&1; then
        art_build_ok=0
        cat "$WORK/art/javac.log"
    fi
    if (( art_build_ok )); then
        mapfile -t CLASS_FILES < <(find "$WORK/art/classes" -type f -name '*.class' -print | sort)
        if ! "$D8" --lib "$ANDROID_JAR" --min-api 26 --output "$WORK/art/dex" \
                "${CLASS_FILES[@]}" > "$WORK/art/d8.log" 2>&1 || \
           [[ ! -f "$WORK/art/dex/classes.dex" ]]; then
            art_build_ok=0
            cat "$WORK/art/d8.log"
        fi
    fi
fi
if (( art_build_ok )); then
    if ! chmod 0444 "$WORK/art/red/liblocal-socket.so" "$WORK/art/green/liblocal-socket.so" "$WORK/art/dex/classes.dex"; then
        art_build_ok=0
        printf 'could not make ART DEX/native libraries read-only\n'
    fi
fi
if (( art_build_ok )); then
    art_red_log="$WORK/art-red.log"
    art_green_log="$WORK/art-green.log"
    set +e
    ANDROID_DATA="$WORK/art/android-data" ANDROID_ROOT=/system \
        ANDROID_RUNTIME_ROOT=/apex/com.android.runtime \
        CLASSPATH="$WORK/art/dex/classes.dex" \
        LD_LIBRARY_PATH="$WORK/art/red:$PREFIX_DIR/lib" \
        timeout 12s "$APP_PROCESS" /system/bin com.termux.probe.LocalSocketShutdownProbe \
        "$WORK/art/red/liblocal-socket.so" red > "$art_red_log" 2>&1
    art_red_rc=$?
    ANDROID_DATA="$WORK/art/android-data" ANDROID_ROOT=/system \
        ANDROID_RUNTIME_ROOT=/apex/com.android.runtime \
        CLASSPATH="$WORK/art/dex/classes.dex" \
        LD_LIBRARY_PATH="$WORK/art/green:$PREFIX_DIR/lib" \
        timeout 12s "$APP_PROCESS" /system/bin com.termux.probe.LocalSocketShutdownProbe \
        "$WORK/art/green/liblocal-socket.so" green > "$art_green_log" 2>&1
    art_green_rc=$?
    art_red_witness="$(grep -E 'ART_RED_WITNESS|ART_RED_MISMATCH|PROBE_FAIL|PROBE_ERROR' "$art_red_log" | tail -n 1)"
    art_green_witness="$(grep -E 'ART_GREEN_WITNESS|ART_GREEN_FAIL|PROBE_FAIL|PROBE_ERROR' "$art_green_log" | tail -n 1)"
    if [[ "$art_red_rc" == 0 ]] && grep -qF 'ART_RED_WITNESS: accept STILL BLOCKED after close-only' "$art_red_log" && \
       [[ "$art_green_rc" == 0 ]] && grep -qF 'ART_GREEN_WITNESS: shutdown woke accept with EINVAL; repeated accept also exits' "$art_green_log" && \
       grep -qF 'blocked accept returned: retval=-1 errno=22' "$art_green_log" && \
       grep -qF 'repeat accept: retval=-1 errno=22' "$art_green_log"; then
        mark PASS 'bare ART real liblocal-socket.so RED/GREEN' "RED exit=$art_red_rc $art_red_witness; GREEN exit=$art_green_rc $art_green_witness"
    else
        mark FAIL 'bare ART real liblocal-socket.so RED/GREEN' "RED exit=$art_red_rc $art_red_witness; GREEN exit=$art_green_rc $art_green_witness"
    fi
else
    mark FAIL 'bare ART real liblocal-socket.so RED/GREEN' "native/JVM/dex build failed; see $WORK/art/"
fi

# 4. Java source gate vs the native sockaddr_un boundary.
boundary_error=0
for arm_ref in 'red 8ae6cd7c^' 'green 8ae6cd7c'; do
    read -r arm ref <<< "$arm_ref"
    java_file="$WORK/source/boundary/$arm/LocalServerSocket.java"
    cpp_file="$WORK/source/boundary/$arm/local-socket.cpp"
    java_expr="$(grep -Eo 'path\.getBytes\(StandardCharsets\.UTF_8\)\.length[[:space:]]*(>=|>)[[:space:]]*[0-9]+' "$java_file" | head -n 1 || true)"
    if [[ -z "$java_expr" ]]; then
        printf 'could not extract Java length gate from %s\n' "$ref" | tee -a "$WORK/boundary-source-extract.log"
        boundary_error=1
        continue
    fi
    java_op="$(printf '%s\n' "$java_expr" | sed -E 's/.*length[[:space:]]*//; s/[[:space:]]*[0-9]+$//')"
    java_value="$(printf '%s\n' "$java_expr" | sed -E 's/.*[><]=?[[:space:]]*//')"
    native_expr="$(grep -Eo 'chars[[:space:]]*>=[[:space:]]*[0-9]+' "$cpp_file" | head -n 1 || true)"
    native_value="$(printf '%s\n' "$native_expr" | sed -E 's/.*>=[[:space:]]*//')"
    if [[ ! "$native_value" =~ ^[0-9]+$ ]] || ! grep -Eq \
        'chars[[:space:]]*>=[[:space:]]*[0-9]+[[:space:]]*\|\|[[:space:]]*chars[[:space:]]*>=[[:space:]]*sizeof\(struct sockaddr_un\)[[:space:]]*-[[:space:]]*sizeof\(sa_family_t\)' \
        "$cpp_file"; then
        printf 'could not validate production native boundary in %s\n' "$ref" | tee -a "$WORK/boundary-source-extract.log"
        boundary_error=1
        continue
    fi
    printf '%s Java gate: %s\n%s native explicit boundary: %s\n' \
        "$arm" "$java_expr" "$arm" "$native_expr" >> "$WORK/boundary-source-extract.log"
done
if (( ! boundary_error )); then
    sed "s/#define EXPLICIT_BOUNDARY 108/#define EXPLICIT_BOUNDARY $native_value/" "$HERE/src/boundary/native_bound.c" \
        > "$WORK/boundary-native-bound.c"
    if "$CC" --target="$TARGET" -std=c11 -O2 "$WORK/boundary-native-bound.c" \
            -o "$WORK/bin/native-boundary" > "$WORK/boundary-native-build.log" 2>&1; then
        set +e
        "$WORK/bin/native-boundary" > "$WORK/native-boundary.log" 2>&1
        native_bound_rc=$?
        else
        native_bound_rc=99
        cat "$WORK/boundary-native-build.log"
    fi
else
    native_bound_rc=99
fi
native_effective=""
if [[ -f "$WORK/native-boundary.log" ]]; then
    native_effective="$(sed -n 's/^NATIVE_BOUNDARY: effective reject at chars>=//p' "$WORK/native-boundary.log" | tail -n 1)"
fi
boundary_build_ok=1
if [[ "$native_bound_rc" != 0 || ! "$native_effective" =~ ^[0-9]+$ ]]; then
    boundary_build_ok=0
fi
for arm in red green; do
    java_file="$WORK/source/boundary/$arm/LocalServerSocket.java"
    java_expr="$(grep -Eo 'path\.getBytes\(StandardCharsets\.UTF_8\)\.length[[:space:]]*(>=|>)[[:space:]]*[0-9]+' "$java_file" | head -n 1 || true)"
    java_op="$(printf '%s\n' "$java_expr" | sed -E 's/.*length[[:space:]]*//; s/[[:space:]]*[0-9]+$//')"
    java_value="$(printf '%s\n' "$java_expr" | sed -E 's/.*[><]=?[[:space:]]*//')"
    if [[ -z "$java_expr" || ! "$native_effective" =~ ^[0-9]+$ || "$native_value" != "$native_effective" ]]; then
        boundary_build_ok=0
        continue
    fi
    mkdir -p "$WORK/boundary/$arm/classes"
    sed -e "s/__JAVA_REJECT_OPERATOR__/$java_op/g" \
        -e "s/__JAVA_REJECT_VALUE__/$java_value/g" \
        -e "s/__NATIVE_BOUNDARY__/$native_effective/g" \
        "$HERE/src/boundary/BoundaryDiff.java" > "$WORK/boundary/$arm/BoundaryDiff.java"
    if ! "$JAVAC" -source 8 -target 8 -J-Duser.home="$WORK/home" \
            -d "$WORK/boundary/$arm/classes" "$WORK/boundary/$arm/BoundaryDiff.java" \
            > "$WORK/boundary/$arm/javac.log" 2>&1; then
        boundary_build_ok=0
        cat "$WORK/boundary/$arm/javac.log"
        continue
    fi
    set +e
    "$JAVA" -Duser.home="$WORK/home" -cp "$WORK/boundary/$arm/classes" BoundaryDiff \
        "$([[ "$arm" == red ]] && printf RED || printf GREEN)" \
        > "$WORK/boundary-$arm.log" 2>&1
    boundary_rc=$?
    if [[ "$boundary_rc" != 0 ]]; then boundary_build_ok=0; fi
done
if (( boundary_build_ok )) && [[ "$native_effective" == 108 ]] && \
   grep -qF 'sizeof(sun_path)=108' "$WORK/native-boundary.log" && \
   [[ "$(sed -n 's/^NATIVE_BOUNDARY: effective reject at chars>=//p' "$WORK/native-boundary.log" | tail -n 1)" == 108 ]] && \
   grep -qF 'BOUNDARY_RED_WITNESS: old Java gate admits len=108; native rejects it' "$WORK/boundary-red.log" && \
   grep -qF 'BOUNDARY_GREEN_WITNESS: Java gate and native boundary agree for 90..120' "$WORK/boundary-green.log"; then
    boundary_red_witness="$(grep -E 'OLD-MISMATCH|BOUNDARY_RED_WITNESS' "$WORK/boundary-red.log" | tr '\n' ';' | sed 's/;$//')"
    boundary_green_witness="$(grep -E 'new mismatches|BOUNDARY_GREEN_WITNESS' "$WORK/boundary-green.log" | tr '\n' ';' | sed 's/;$//')"
    mark PASS 'Java/native path boundary RED/GREEN' "RED $boundary_red_witness; GREEN $boundary_green_witness; native effective boundary=$native_effective"
else
    mark FAIL 'Java/native path boundary RED/GREEN' "native_effective=${native_effective:-unknown}; see $WORK/boundary-source-extract.log and boundary-*.log"
fi

printf '\nProof summary:\n'
cat "$PROOF_SUMMARY"
if (( source_error )); then
    printf 'source extraction had failures; inspect %s/source/\n' "$WORK"
    failure=1
fi
if (( failure )); then
    printf 'LOCAL_SOCKET_BEHAVIOR_FAIL\n'
    exit 1
fi
printf 'LOCAL_SOCKET_BEHAVIOR_PASS\n'
exit 0
