#!/data/data/com.termux/files/usr/bin/bash
# Red/green local-socket behavior proofs. All generated files stay in TERMUX_TEST_WORK_ROOT.
set -euo pipefail
umask 077

HARNESS_NAME=local-socket-behavior
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$SCRIPT_DIR/../.." && pwd)"
source "$REPO/terminal-emulator/session-art-behavior/host-test-common.sh"
th_harness_init "$HARNESS_NAME"
CANARY_CLASS=com.termux.probe.HarnessCanary
MAIN_CLASS=com.termux.probe.LocalSocketShutdownProbe
TARGET="aarch64-unknown-linux-android$COMPILE_SDK_VERSION"
if [[ $# -gt 1 || ( $# -eq 1 && "$1" != --preflight ) ]]; then
    printf 'usage: %s [--preflight]\n' "$0" >&2
    exit 64
fi
if [[ "${1:-}" == --preflight ]]; then
    th_pf_begin
    th_pf_need_ndk
    th_pf_need_clang
    th_pf_need_clangxx
    th_pf_need_asan
    th_pf_path 'readNative fixture' "$HERE/src/read_native_fixture.cpp" file
    th_pf_path 'abstract socket C probe' "$HERE/src/accept/probe_close_wake.c" file
    th_pf_path 'Java ART probe' "$HERE/src/java/com/termux/probe/LocalSocketShutdownProbe.java" file
    th_pf_path 'ART receipt helper' "$HERE/src/java/com/termux/probe/HarnessReceipt.java" file
    th_pf_path 'ART canary source' "$HERE/src/java/com/termux/probe/HarnessCanary.java" file
    th_pf_path 'Android log compile stub' "$HERE/src/stubinc/android/log.h" file
    th_pf_path 'accept shutdown C probe' "$HERE/src/accept/probe_shutdown_wake.c" file
    th_pf_path 'boundary Java probe' "$HERE/src/boundary/BoundaryDiff.java" file
    th_pf_path 'native boundary C probe' "$HERE/src/boundary/native_bound.c" file
    local_ref_status=OK
    for ref in 'dd9773fc^' dd9773fc '250c844e^' 250c844e '8ae6cd7c^' 8ae6cd7c; do
        if ! GIT_OPTIONAL_LOCKS=0 GIT_NO_LAZY_FETCH=1 git -C "$REPO" rev-parse --verify "$ref^{commit}" >/dev/null 2>&1; then
            local_ref_status=MISSING
        fi
    done
    printf 'PREFLIGHT | required local Git revisions | dd9773fc,250c844e,8ae6cd7c parents and commits | %s\n' "$local_ref_status"
    [[ "$local_ref_status" == OK ]] || PREFLIGHT_FAILED=1
    th_pf_finish
    exit $?
fi

mkdir -p "$WORK_ROOT"
RUN_DIR="$(mktemp -d "$WORK_ROOT/local-socket-behavior.XXXXXXXX")"
WORK="$RUN_DIR"
mkdir -p "$WORK/tmp" "$WORK/home" "$WORK/cache" "$WORK/source" "$WORK/bin" "$WORK/art/native"
export TMPDIR="$WORK/tmp" XDG_CACHE_HOME="$WORK/cache" HOME="$WORK/home"
LOG="$WORK/run.log"
PROOF_SUMMARY="$WORK/proof-summary.txt"
: > "$PROOF_SUMMARY"
exec 3>&1 4>&2
exec > "$LOG" 2>&1
finish() {
    local rc=$?
    trap - EXIT
    printf 'RECEIPT_DIR=%s\n' "$RUN_DIR" >&3
    while IFS= read -r line || [[ -n "$line" ]]; do printf '%s\n' "$line" >&3; done < "$LOG"
    printf 'RUN_EXIT_CODE=%s\n' "$rc" >&3
    exit "$rc"
}
trap finish EXIT

export GIT_OPTIONAL_LOCKS=0
printf 'LOCAL_SOCKET_BEHAVIOR_START\n'
printf 'repo=%s\n' "$REPO"
printf 'tmpdir=%s\nreceipt=%s\nwork_root=%s\nrun_uid=%s\n' "$TMPDIR" "$RUN_DIR" "$WORK_ROOT" "$HOST_UID"
printf 'Android=%s sdk=%s target=%s SDK_ROOT=%s NDK_ROOT=%s JNI_INCLUDE=%s\n' \
       "$ANDROID_RELEASE" "$ANDROID_API" "$TARGET" "$SDK_ROOT" "$NDK_ROOT" "$JNI_INCLUDE"
printf 'toolchain: CC=%s CXX=%s JAVAC=%s JAVA=%s ANDROID_JAR=%s APP_PROCESS=%s\n' \
       "$CC" "$CXX" "$JAVAC" "$JAVA" "$ANDROID_JAR" "$APP_PROCESS"
printf 'toolchain: ASAN_RUNTIME=%s D8_CANDIDATES=%s\n' "$ASAN_RUNTIME" "${D8_CANDIDATES[*]}"

repo_root="$(GIT_OPTIONAL_LOCKS=0 git -C "$REPO" rev-parse --show-toplevel 2>&1)"
[[ "$repo_root" == "$REPO" ]] || { printf 'FAIL | preflight | git root mismatch: %s\n' "$repo_root"; exit 2; }

th_build_canary "$WORK/art" "$HERE/src/java/com/termux/probe/HarnessCanary.java" 26
th_run_canary "$WORK/art" "$HARNESS_NAME" "$CANARY_CLASS" "$WORK/art/native"
cat "$WORK/art/canary.receipt"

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
        "$TIMEOUT" 15s "$read_red_bin") > "$read_red_log" 2>&1
    read_red_rc=$?
    (ulimit -c 0; ASAN_OPTIONS='abort_on_error=1:detect_leaks=0' \
        LD_LIBRARY_PATH="$ASAN_DIR:$PREFIX_DIR/lib${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}" \
        "$TIMEOUT" 15s "$read_green_bin") > "$read_green_log" 2>&1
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
    "$TIMEOUT" 8s "$accept_red_bin" > "$accept_red_log" 2>&1
    accept_red_rc=$?
    "$TIMEOUT" 8s "$accept_green_bin" > "$accept_green_log" 2>&1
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
    mkdir -p "$WORK/art/classes" "$WORK/art/dex"
    mapfile -t JAVA_SOURCES < <(find "$HERE/src/java" -type f -name '*.java' -print | sort)
    if ! "$JAVAC" -source 8 -target 8 -J-Duser.home="$WORK/home" \
            -cp "$ANDROID_JAR" -d "$WORK/art/classes" "${JAVA_SOURCES[@]}" > "$WORK/art/javac.log" 2>&1; then
        art_build_ok=0
        cat "$WORK/art/javac.log"
    fi
    if (( art_build_ok )); then
        mapfile -t CLASS_FILES < <(find "$WORK/art/classes" -type f -name '*.class' -print | sort)
        if ! th_d8_classes "$WORK/art/dex" 26 "${CLASS_FILES[@]}"; then
            art_build_ok=0
            printf 'ART D8 candidates emitted no valid DEX\n'
        else
            cp "$DEX_RESULT" "$WORK/art/classes.dex"
            if ! th_package_dex "$WORK/art/classes.dex" "$WORK/art/probe.jar"; then art_build_ok=0; fi
        fi
    fi
fi
if (( art_build_ok )); then
    if ! chmod 0444 "$WORK/art/red/liblocal-socket.so" "$WORK/art/green/liblocal-socket.so"; then
        art_build_ok=0
        printf 'could not make ART native libraries read-only\n'
    fi
fi
if (( art_build_ok )); then
    art_red_log="$WORK/art-red.log"
    art_green_log="$WORK/art-green.log"
    set +e
    th_run_app_process "$WORK/art" "$WORK/art/probe.jar" "$WORK/art/red" \
        "$WORK/art/red.receipt" "$art_red_log" 12 "$MAIN_CLASS" \
        "$WORK/art/red/liblocal-socket.so" red
    art_red_rc=$?
    th_run_app_process "$WORK/art" "$WORK/art/probe.jar" "$WORK/art/green" \
        "$WORK/art/green.receipt" "$art_green_log" 12 "$MAIN_CLASS" \
        "$WORK/art/green/liblocal-socket.so" green
    art_green_rc=$?
    set -e
    if [[ -s "$WORK/art/red.receipt" ]]; then cat "$WORK/art/red.receipt"; fi
    if [[ -s "$WORK/art/green.receipt" ]]; then cat "$WORK/art/green.receipt"; fi
    art_red_witness="$(grep -E 'ART_RED_WITNESS|ART_RED_MISMATCH|PROBE_FAIL|PROBE_ERROR' "$WORK/art/red.receipt" | tail -n 1 || true)"
    art_green_witness="$(grep -E 'ART_GREEN_WITNESS|ART_GREEN_FAIL|PROBE_FAIL|PROBE_ERROR' "$WORK/art/green.receipt" | tail -n 1 || true)"
    if [[ "$art_red_rc" == 0 && -s "$WORK/art/red.receipt" ]] && \
       grep -qF 'ART_RED_WITNESS: accept STILL BLOCKED after close-only' "$WORK/art/red.receipt" && \
       [[ "$art_green_rc" == 0 && -s "$WORK/art/green.receipt" ]] && \
       grep -qF 'ART_GREEN_WITNESS: shutdown woke accept with EINVAL; repeated accept also exits' "$WORK/art/green.receipt" && \
       grep -qF 'blocked accept returned: retval=-1 errno=22' "$WORK/art/green.receipt" && \
       grep -qF 'repeat accept: retval=-1 errno=22' "$WORK/art/green.receipt"; then
        mark PASS 'bare ART real liblocal-socket.so RED/GREEN' "RED exit=$art_red_rc $art_red_witness; GREEN exit=$art_green_rc $art_green_witness"
    else
        mark FAIL 'bare ART real liblocal-socket.so RED/GREEN' "RED exit=$art_red_rc [$art_red_witness]; GREEN exit=$art_green_rc [$art_green_witness]"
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
printf 'LOCAL_SOCKET_BEHAVIOR_PASS\n' | tee -a "$PROOF_SUMMARY"
grep -qF 'LOCAL_SOCKET_BEHAVIOR_PASS' "$PROOF_SUMMARY" || exit 1
exit 0
