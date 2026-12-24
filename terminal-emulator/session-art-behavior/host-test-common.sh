#!/data/data/com.termux/files/usr/bin/bash
# Shared host discovery, preflight, D8, ART-launch, and receipt helpers.

th_resolve_exec_value() {
    local value="$1" fallback="${2:-}"
    if [[ -z "$value" ]]; then value="$fallback"; fi
    [[ -n "$value" ]] || return 0
    if [[ "$value" == */* ]]; then
        printf '%s\n' "$value"
    else
        command -v "$value" 2>/dev/null || printf '%s\n' "$value"
    fi
}

th_resolve_tool() {
    local var_name="$1" fallback="$2" value
    value="${!var_name:-}"
    if [[ -z "$value" && -n "${PREFIX_DIR:-}" && -x "$PREFIX_DIR/bin/$fallback" ]]; then
        value="$PREFIX_DIR/bin/$fallback"
    fi
    th_resolve_exec_value "$value" "$fallback"
}

th_harness_init() {
    HARNESS_NAME="$1"
    HERE="$(cd "$(dirname "${BASH_SOURCE[1]}")" && pwd)"
    REPO="$(cd "$HERE/../.." && pwd)"
    if [[ -n "${PREFIX:-}" ]]; then
        PREFIX_DIR="$PREFIX"
    else
        local termux_tool
        termux_tool="$(command -v javac || command -v clang || command -v bash || true)"
        if [[ -n "$termux_tool" ]]; then
            PREFIX_DIR="$(cd "$(dirname "$termux_tool")/.." && pwd)"
        else
            PREFIX_DIR=""
        fi
    fi
    LOCAL_PROPERTIES="$REPO/local.properties"
    LOCAL_SDK_DIR=""
    if [[ -f "$LOCAL_PROPERTIES" ]]; then
        LOCAL_SDK_DIR="$(sed -n 's/^sdk\.dir=//p' "$LOCAL_PROPERTIES" | sed -n '1p')"
    fi
    if [[ -n "${ANDROID_SDK_ROOT:-}" ]]; then
        SDK_ROOT="$ANDROID_SDK_ROOT"
    elif [[ -n "${ANDROID_HOME:-}" ]]; then
        SDK_ROOT="$ANDROID_HOME"
    else
        SDK_ROOT="$LOCAL_SDK_DIR"
    fi
    PROJECT_NDK_VERSION="$(sed -n 's/^ndkVersion=//p' "$REPO/gradle.properties" 2>/dev/null | sed -n '1p')"
    COMPILE_SDK_VERSION="$(sed -n 's/^compileSdkVersion=//p' "$REPO/gradle.properties" 2>/dev/null | sed -n '1p')"
    [[ -n "$PROJECT_NDK_VERSION" ]] || PROJECT_NDK_VERSION="30.0.15729638"
    [[ -n "$COMPILE_SDK_VERSION" ]] || COMPILE_SDK_VERSION="36"

    if [[ -n "${ANDROID_NDK_HOME:-}" ]]; then
        NDK_ROOT="$ANDROID_NDK_HOME"
    elif [[ -n "${ANDROID_NDK_ROOT:-}" ]]; then
        NDK_ROOT="$ANDROID_NDK_ROOT"
    elif [[ -n "$SDK_ROOT" && -d "$SDK_ROOT/ndk/$PROJECT_NDK_VERSION" ]]; then
        NDK_ROOT="$SDK_ROOT/ndk/$PROJECT_NDK_VERSION"
    elif [[ -n "$SDK_ROOT" && -d "$SDK_ROOT/ndk" ]]; then
        NDK_ROOT="$(find "$SDK_ROOT/ndk" -mindepth 1 -maxdepth 1 -type d -name '[0-9]*' -print 2>/dev/null | sort -V | tail -n 1)"
    else
        NDK_ROOT=""
    fi
    JNI_INCLUDE=""
    if [[ -n "$NDK_ROOT" && -d "$NDK_ROOT" ]]; then
        local jni_header
        jni_header="$(find "$NDK_ROOT" -type f -path '*/sysroot/usr/include/jni.h' -print -quit 2>/dev/null)"
        [[ -n "$jni_header" ]] && JNI_INCLUDE="$(dirname "$jni_header")"
    fi

    ANDROID_JAR="${ANDROID_JAR:-}"
    if [[ -z "$ANDROID_JAR" && -n "$SDK_ROOT" ]]; then
        ANDROID_JAR="$SDK_ROOT/platforms/android-$COMPILE_SDK_VERSION/android.jar"
    fi
    JAVAC="$(th_resolve_tool JAVAC javac)"
    JAVA="$(th_resolve_tool JAVA java)"
    JAR="$(th_resolve_tool JAR jar)"
    CC="$(th_resolve_tool CC clang)"
    CXX="$(th_resolve_tool CXX clang++)"
    APP_PROCESS="$(th_resolve_exec_value "${APP_PROCESS:-}" /system/bin/app_process64)"
    PYTHON="$(th_resolve_tool PYTHON python3)"
    TIMEOUT="$(th_resolve_tool TIMEOUT timeout)"
    FLOCK="$(th_resolve_tool FLOCK flock)"
    GETPROP="$(th_resolve_tool GETPROP getprop)"
    GRADLE_USER_HOME="${GRADLE_USER_HOME:-$HOME/.gradle}"
    WORK_ROOT="${TERMUX_TEST_WORK_ROOT:-${TMPDIR:-$HOME/.cache}/termux-harness/$HARNESS_NAME}"
    GRADLE_LOCK="$WORK_ROOT/gradle.lock"
    D8_OVERRIDE="${D8:-}"
    D8_CANDIDATES=()
    local candidate
    if [[ -n "$D8_OVERRIDE" ]]; then
        D8_OVERRIDE="$(th_resolve_exec_value "$D8_OVERRIDE")"
        D8_CANDIDATES+=("$D8_OVERRIDE")
    fi
    if [[ -n "$SDK_ROOT" && -d "$SDK_ROOT/build-tools" ]]; then
        while IFS= read -r candidate; do
            [[ -n "$candidate" ]] || continue
            local duplicate=0 present
            for present in "${D8_CANDIDATES[@]}"; do
                [[ "$present" == "$candidate" ]] && duplicate=1
            done
            (( duplicate )) || D8_CANDIDATES+=("$candidate")
        done < <(find "$SDK_ROOT/build-tools" -mindepth 2 -maxdepth 2 -type f -name d8 -print 2>/dev/null | sort -V -r)
    fi
    if ((${#D8_CANDIDATES[@]} == 0)); then
        candidate="$(th_resolve_tool D8 d8)"
        [[ -n "$candidate" ]] && D8_CANDIDATES+=("$candidate")
    fi
    ASAN_RESOURCE_DIR=""
    if [[ -n "$CC" && -x "$CC" ]]; then
        ASAN_RESOURCE_DIR="$("$CC" --print-resource-dir 2>/dev/null || true)"
    fi
    ASAN_RUNTIME=""
    if [[ -n "$ASAN_RESOURCE_DIR" && -d "$ASAN_RESOURCE_DIR" ]]; then
        ASAN_RUNTIME="$(find "$ASAN_RESOURCE_DIR" -type f \( -name 'libclang_rt.asan-aarch64-android.so' -o -name 'libclang_rt.asan.so' \) -print -quit 2>/dev/null)"
    fi
    if [[ -z "$ASAN_RUNTIME" && -d "$PREFIX_DIR/lib/clang" ]]; then
        ASAN_RUNTIME="$(find "$PREFIX_DIR/lib/clang" -type f \( -name 'libclang_rt.asan-aarch64-android.so' -o -name 'libclang_rt.asan.so' \) -print -quit 2>/dev/null)"
    fi
    ANDROID_RELEASE=""
    ANDROID_API=""
    if [[ -n "$GETPROP" && -x "$GETPROP" ]]; then
        ANDROID_RELEASE="$("$GETPROP" ro.build.version.release 2>/dev/null || true)"
        ANDROID_API="$("$GETPROP" ro.build.version.sdk 2>/dev/null || true)"
    fi
    HOST_UID="$(id -u 2>/dev/null || printf unknown)"
    export GRADLE_USER_HOME
}

th_pf_begin() {
    PREFLIGHT_FAILED=0
    printf 'PREFLIGHT | harness | %s | %s\n' "$HARNESS_NAME" "$HERE"
    printf 'ENV | Android=%s sdk=%s uid=%s TMPDIR=%s TERMUX_TEST_WORK_ROOT=%s\n' \
        "${ANDROID_RELEASE:-unknown}" "${ANDROID_API:-unknown}" "$HOST_UID" "${TMPDIR:-<unset>}" "$WORK_ROOT"
    if [[ -n "$ANDROID_RELEASE" && -n "$ANDROID_API" ]]; then
        printf 'PREFLIGHT | Android runtime version | Android %s (SDK %s) | OK\n' "$ANDROID_RELEASE" "$ANDROID_API"
    else
        printf 'PREFLIGHT | Android runtime version | %s | MISSING\n' "${GETPROP:-getprop}"
        PREFLIGHT_FAILED=1
    fi
    mkdir -p "$WORK_ROOT" 2>/dev/null || true
    th_pf_path 'repository root' "$REPO" dir
    if [[ -f "$LOCAL_PROPERTIES" ]]; then
        th_pf_path 'local.properties' "$LOCAL_PROPERTIES" file
    elif [[ -n "${ANDROID_SDK_ROOT:-}${ANDROID_HOME:-}" ]]; then
        printf 'PREFLIGHT | local.properties SDK discovery | env override selected | OK\n'
    else
        th_pf_path 'local.properties' "$LOCAL_PROPERTIES" file
    fi
    th_pf_path 'Android SDK root' "$SDK_ROOT" dir
    th_pf_path 'Android platform android.jar' "$ANDROID_JAR" file
    th_pf_path 'javac' "$JAVAC" exec
    th_pf_path 'java' "$JAVA" exec
    th_pf_path 'jar' "$JAR" exec
    th_pf_path 'app_process' "$APP_PROCESS" exec
    th_pf_path 'python3' "$PYTHON" exec
    th_pf_path 'timeout' "$TIMEOUT" exec
    if ((${#D8_CANDIDATES[@]} == 0)); then
        th_pf_path 'D8 candidates' "$SDK_ROOT/build-tools/*/d8" missing
    else
        local candidate
        for candidate in "${D8_CANDIDATES[@]}"; do th_pf_path 'D8 candidate' "$candidate" exec; done
    fi
    if [[ -n "$D8_OVERRIDE" ]]; then
        th_pf_path 'D8 override' "$D8_OVERRIDE" exec
    fi
    if [[ -d "$WORK_ROOT" && -w "$WORK_ROOT" ]]; then
        th_pf_path 'work root' "$WORK_ROOT" dir
    else
        th_pf_path 'work root writable' "$WORK_ROOT" missing
    fi
}

th_pf_path() {
    local name="$1" path="$2" kind="$3" state=OK
    case "$kind" in
        dir) [[ -n "$path" && -d "$path" ]] || state=MISSING ;;
        file) [[ -n "$path" && -f "$path" ]] || state=MISSING ;;
        exec) [[ -n "$path" && -x "$path" ]] || state=MISSING ;;
        missing) state=MISSING ;;
        *) state=MISSING ;;
    esac
    printf 'PREFLIGHT | %s | %s | %s\n' "$name" "${path:-<unresolved>}" "$state"
    [[ "$state" == OK ]] || PREFLIGHT_FAILED=1
}

th_pf_need_ndk() {
    th_pf_path 'Android NDK' "$NDK_ROOT" dir
    th_pf_path 'NDK jni.h' "$JNI_INCLUDE/jni.h" file
}

th_pf_need_clang() {
    th_pf_path 'clang C compiler' "$CC" exec
}

th_pf_need_clangxx() {
    th_pf_path 'clang++ C++ compiler' "$CXX" exec
}

th_pf_need_asan() {
    th_pf_path 'Clang ASan runtime' "$ASAN_RUNTIME" file
}

th_pf_need_gradle() {
    th_pf_path 'Gradle wrapper' "$REPO/gradlew" exec
    th_pf_path 'Gradle lock tool' "$FLOCK" exec
}

th_pf_finish() {
    if (( PREFLIGHT_FAILED )); then
        printf 'PREFLIGHT_RESULT=MISSING\n'
        return 2
    fi
    printf 'PREFLIGHT_RESULT=OK\n'
    return 0
}

th_dex_valid() {
    local path="$1"
    [[ -s "$path" ]] || return 1
    "$PYTHON" - "$path" <<'PY'
import os, struct, sys
p = sys.argv[1]
with open(p, 'rb') as f:
    data = f.read(112)
if len(data) < 112 or data[:4] != b'dex\n' or data[7] != 0:
    raise SystemExit(1)
if struct.unpack_from('<I', data, 32)[0] != os.path.getsize(p):
    raise SystemExit(1)
if struct.unpack_from('<I', data, 36)[0] != 112:
    raise SystemExit(1)
PY
}

th_d8_classes() {
    local out_root="$1" min_api="$2" index=0 candidate archive_name archive attempt rc caller_errexit=0
    [[ "$-" == *e* ]] && caller_errexit=1
    shift 2
    mkdir -p "$out_root"
    DEX_RESULT=""
    D8_SELECTED=""
    for candidate in "${D8_CANDIDATES[@]}"; do
        ((index += 1))
        [[ -x "$candidate" ]] || { printf 'D8_SKIP=%s not-executable\n' "$candidate"; continue; }
        attempt="$out_root/attempt-$index-wrapper"
        mkdir -p "$attempt"
        set +e
        PATH="$(dirname "$JAVA"):$PATH" "$candidate" --lib "$ANDROID_JAR" --min-api "$min_api" --output "$attempt" "$@" >"$attempt/d8.log" 2>&1
        rc=$?
        if (( caller_errexit )); then set -e; else set +e; fi
        if (( rc == 0 )) && th_dex_valid "$attempt/classes.dex"; then
            DEX_RESULT="$attempt/classes.dex"
            D8_SELECTED="$candidate"
            printf 'D8_SELECTED=%s (wrapper, exit=%s)\n' "$candidate" "$rc"
            return 0
        fi
        printf 'D8_NO_OUTPUT=%s (wrapper, exit=%s)\n' "$candidate" "$rc"
        for archive_name in d8.jar r8.jar; do
            archive="$(dirname "$candidate")/lib/$archive_name"
            [[ -s "$archive" && -x "$JAVA" ]] || continue
            ((index += 1))
            attempt="$out_root/attempt-$index-$archive_name"
            mkdir -p "$attempt"
            set +e
            "$JAVA" -cp "$archive" com.android.tools.r8.D8 --lib "$ANDROID_JAR" \
                --min-api "$min_api" --output "$attempt" "$@" >"$attempt/d8.log" 2>&1
            rc=$?
            if (( caller_errexit )); then set -e; else set +e; fi
            if (( rc == 0 )) && th_dex_valid "$attempt/classes.dex"; then
                DEX_RESULT="$attempt/classes.dex"
                D8_SELECTED="$archive"
                printf 'D8_SELECTED=%s (%s, exit=%s)\n' "$candidate" "$archive_name" "$rc"
                return 0
            fi
            printf 'D8_NO_OUTPUT=%s (%s, exit=%s)\n' "$candidate" "$archive_name" "$rc"
        done
    done
    return 1
}

th_package_dex() {
    local dex="$1" target="$2" outdir
    outdir="$(dirname "$dex")"
    mkdir -p "$(dirname "$target")"
    "$JAR" cf "$target" -C "$outdir" "$(basename "$dex")"
    chmod 0444 "$dex" "$target"
    [[ -r "$dex" && ! -w "$dex" && -r "$target" && ! -w "$target" ]]
}

th_build_canary() {
    local run_dir="$1" canary_source="$2" min_api="${3:-26}" package_dir classes_dir input_jar dex_dir
    package_dir="$(dirname "$canary_source")"
    classes_dir="$run_dir/canary-classes"
    input_jar="$run_dir/canary-input.jar"
    dex_dir="$run_dir/canary-dex"
    mkdir -p "$classes_dir" "$dex_dir"
    "$JAVAC" -source 8 -target 8 -encoding UTF-8 -cp "$ANDROID_JAR" -d "$classes_dir" \
        "$package_dir/HarnessReceipt.java" "$canary_source"
    "$JAR" cf "$input_jar" -C "$classes_dir" .
    if ! th_d8_classes "$dex_dir" "$min_api" "$input_jar"; then
        printf 'ART_STARTUP_FAILURE | D8 did not produce a valid canary DEX\n' >&2
        return 1
    fi
    th_package_dex "$DEX_RESULT" "$run_dir/canary-runtime.jar"
}

th_run_app_process() {
    local run_dir="$1" classpath="$2" library_path="$3" receipt="$4" log="$5" seconds="$6"
    shift 6
    mkdir -p "$run_dir/android-data/dalvik-cache/arm64" "$run_dir/tmp" "$run_dir/home"
    # Allowlist, not denylist: the ART child must not depend on the caller's
    # shell (e.g. a global LD_LIBRARY_PATH=$PREFIX/lib from ~/.bashrc, preload
    # hooks, or exported secrets). Only the init-provided runtime classpaths
    # are passed through; everything else is set explicitly below.
    local -a passthrough=()
    local name
    for name in BOOTCLASSPATH DEX2OATBOOTCLASSPATH SYSTEMSERVERCLASSPATH \
            STANDALONE_SYSTEMSERVER_JARS EXTERNAL_STORAGE ANDROID_STORAGE ANDROID_ASSETS; do
        [[ -n "${!name:-}" ]] && passthrough+=("$name=${!name}")
    done
    "$TIMEOUT" -k 5s "${seconds}s" env -i \
        "${passthrough[@]}" \
        ANDROID_ROOT=/system \
        ANDROID_DATA="$run_dir/android-data" \
        ANDROID_RUNTIME_ROOT=/apex/com.android.runtime \
        ANDROID_ART_ROOT=/apex/com.android.art \
        ANDROID_I18N_ROOT=/apex/com.android.i18n \
        ANDROID_TZDATA_ROOT=/apex/com.android.tzdata \
        HOME="$run_dir/home" TMPDIR="$run_dir/tmp" PATH=/system/bin \
        CLASSPATH="$classpath" LD_LIBRARY_PATH="$library_path" \
        "$APP_PROCESS" "-Djava.io.tmpdir=$run_dir/tmp" "-Djava.library.path=$library_path" \
        "-Dtermux.harness.receipt=$receipt" /system/bin "$@" >"$log" 2>&1
}

th_run_canary() {
    local run_dir="$1" harness="$2" canary_class="$3" library_path="$4" receipt log rc caller_errexit=0
    [[ "$-" == *e* ]] && caller_errexit=1
    receipt="$run_dir/canary.receipt"
    log="$run_dir/canary.stdout.log"
    rc=0
    set +e
    th_run_app_process "$run_dir" "$run_dir/canary-runtime.jar" "$library_path" "$receipt" "$log" 20 \
        "$canary_class" "$harness"
    rc=$?
    if (( caller_errexit )); then set -e; else set +e; fi
    if [[ ! -s "$receipt" ]] || ! grep -Fq "HARNESS_CANARY_MAIN_REACHED | harness=$harness" "$receipt"; then
        printf 'ART_STARTUP_FAILURE | app_process did not enter canary main; rc=%s receipt=%s log=%s\n' \
            "$rc" "$receipt" "$log" >&2
        return 70
    fi
    if (( rc != 0 )); then
        printf 'ART_STARTUP_FAILURE | canary main marker was written but app_process returned %s\n' "$rc" >&2
        return 71
    fi
    if ! grep -Fq 'LD_PRELOAD=<unset>' "$receipt"; then
        printf 'ART_ENVIRONMENT_FAILURE | child inherited LD_PRELOAD; see %s\n' "$receipt" >&2
        return 72
    fi
    if ! grep -Fq "ANDROID_DATA=$run_dir/android-data" "$receipt" || \
       ! grep -Fq "TMPDIR=$run_dir/tmp" "$receipt" || \
       ! grep -Fq "java.io.tmpdir=$run_dir/tmp" "$receipt"; then
        printf 'ART_ENVIRONMENT_FAILURE | private runtime paths were not visible in ART; see %s\n' "$receipt" >&2
        return 73
    fi
    printf 'CANARY_PASS | receipt=%s\n' "$receipt"
    return 0
}

th_gradle() {
    mkdir -p "$WORK_ROOT"
    (
        cd "$REPO"
        "$FLOCK" "$GRADLE_LOCK" bash ./gradlew --offline --console=plain \
            -PndkVersion="$PROJECT_NDK_VERSION" "$@"
    )
}
