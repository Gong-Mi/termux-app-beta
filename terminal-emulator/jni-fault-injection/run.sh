#!/data/data/com.termux/files/usr/bin/bash
# Host-side RED/GREEN PTY cleanup proof; all outputs stay in scratch.
set -uo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../.." && pwd)"
ORIGINAL_HOME="${HOME:?HOME must be set}"
PREFIX_DIR="${PREFIX:-/data/data/com.termux/files/usr}"
SCRATCH_ROOT="$ORIGINAL_HOME/.hermes/cache/scratch/sa-c"
SOURCE_PATH="terminal-emulator/src/main/jni/termux.c"
RED_REF="${RED_REF:-2cabd33f}"
GREEN_REF="${GREEN_REF:-4df66f70}"
TARGET="aarch64-unknown-linux-android36"
CC="${CC:-$PREFIX_DIR/bin/clang}"
NDK_ROOT="${ANDROID_NDK_ROOT:-${ANDROID_NDK_HOME:-$ORIGINAL_HOME/android-sdk/ndk/30.0.15729638}}"

mkdir -p "$SCRATCH_ROOT" || exit 2
RUN_DIR="$(mktemp -d "$SCRATCH_ROOT/jni-fault-run-XXXXXXXX")" || exit 2
mkdir -p "$RUN_DIR/tmp" "$RUN_DIR/source" "$RUN_DIR/bin" "$RUN_DIR/logs" || exit 2
export TMPDIR="$RUN_DIR/tmp"
LOG="$RUN_DIR/run.log"
SUMMARY="$RUN_DIR/proof-summary.txt"
: > "$SUMMARY"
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

failure=0
mark() {
    local verdict="$1" proof="$2" witness="$3"
    printf '%s | %s | %s\n' "$verdict" "$proof" "$witness" | tee -a "$SUMMARY"
    [[ "$verdict" == PASS ]] || failure=1
}

printf 'JNI_FAULT_INJECTION_START\n'
printf 'repo=%s\n' "$REPO"
printf 'tmpdir=%s\n' "$TMPDIR"
printf 'red_ref=%s green_ref=%s target=%s\n' "$RED_REF" "$GREEN_REF" "$TARGET"

repo_root="$(GIT_OPTIONAL_LOCKS=0 git -C "$REPO" rev-parse --show-toplevel 2>&1)"
if [[ "$repo_root" != "$REPO" ]]; then
    for site in grantpt unlockpt ptsname_r fork; do
        mark FAIL "$site failure" "repository root mismatch: $repo_root"
    done
    exit 2
fi

JNI_HEADER=""
if [[ -d "$NDK_ROOT" ]]; then
    JNI_HEADER="$(find "$NDK_ROOT" -type f -name jni.h -print -quit 2>/dev/null)"
fi
JNI_INCLUDE=""
[[ -n "$JNI_HEADER" ]] && JNI_INCLUDE="$(dirname "$JNI_HEADER")"
ASAN_RUNTIME="$(find "$PREFIX_DIR/lib/clang" -type f -name 'libclang_rt.asan-aarch64-android.so' -print -quit 2>/dev/null)"
ASAN_DIR=""
[[ -n "$ASAN_RUNTIME" ]] && ASAN_DIR="$(dirname "$ASAN_RUNTIME")"
TIMEOUT="$(command -v timeout 2>/dev/null || true)"

preflight_error=0
for path in "$CC" "$JNI_INCLUDE/jni.h" "$ASAN_RUNTIME" "$HERE/src/fault_injection_fixture.c" "$HERE/src/extract_subprocess.py"; do
    if [[ -z "$path" || ! -e "$path" ]]; then
        printf 'missing required input: %s\n' "$path"
        preflight_error=1
    fi
done
if ! command -v python3 >/dev/null 2>&1; then
    printf 'missing required command: python3\n'
    preflight_error=1
fi
if [[ -z "$TIMEOUT" ]]; then
    printf 'missing required command: timeout\n'
    preflight_error=1
fi
if (( preflight_error )); then
    for site in grantpt unlockpt ptsname_r fork; do
        mark FAIL "$site failure" "toolchain preflight failed"
    done
    exit 2
fi

red_commit="$(GIT_OPTIONAL_LOCKS=0 GIT_NO_LAZY_FETCH=1 git -C "$REPO" rev-parse --verify "$RED_REF^{commit}" 2>/dev/null || true)"
green_commit="$(GIT_OPTIONAL_LOCKS=0 GIT_NO_LAZY_FETCH=1 git -C "$REPO" rev-parse --verify "$GREEN_REF^{commit}" 2>/dev/null || true)"
if [[ -z "$red_commit" || -z "$green_commit" ]]; then
    printf 'could not resolve RED_REF or GREEN_REF without fetching\n'
    for site in grantpt unlockpt ptsname_r fork; do
        mark FAIL "$site failure" "revision resolution failed; no source fetched"
    done
    exit 2
fi
{
    printf 'repo_head=%s\n' "$(GIT_OPTIONAL_LOCKS=0 git -C "$REPO" rev-parse HEAD)"
    printf 'branch=%s\n' "$(GIT_OPTIONAL_LOCKS=0 git -C "$REPO" branch --show-current)"
    printf 'red_ref=%s\nred_commit=%s\n' "$RED_REF" "$red_commit"
    printf 'green_ref=%s\ngreen_commit=%s\n' "$GREEN_REF" "$green_commit"
    printf 'source_path=%s\n' "$SOURCE_PATH"
    printf 'clang=%s\njni_include=%s\nasan_runtime=%s\n' "$CC" "$JNI_INCLUDE" "$ASAN_RUNTIME"
} > "$RUN_DIR/revision-manifest.txt"

source_error=0
for arm_ref in "red $RED_REF" "green $GREEN_REF"; do
    read -r arm ref <<< "$arm_ref"
    arm_dir="$RUN_DIR/source/$arm"
    mkdir -p "$arm_dir"
    raw_source="$arm_dir/termux.c"
    extracted="$arm_dir/subprocess.inc"
    if ! GIT_OPTIONAL_LOCKS=0 GIT_NO_LAZY_FETCH=1 git -C "$REPO" show "$ref:$SOURCE_PATH" \
            > "$raw_source" 2> "$arm_dir/git-show.log"; then
        printf 'source extraction failed for %s ref=%s\n' "$arm" "$ref"
        source_error=1
        continue
    fi
    if ! python3 "$HERE/src/extract_subprocess.py" "$raw_source" "$extracted" \
            > "$arm_dir/extract.log" 2>&1; then
        printf 'function extraction failed for %s ref=%s\n' "$arm" "$ref"
        cat "$arm_dir/extract.log"
        source_error=1
    fi
done
if (( source_error )); then
    for site in grantpt unlockpt ptsname_r fork; do
        mark FAIL "$site failure" "production-source extraction failed; see $RUN_DIR/source/"
    done
    exit 2
fi

build_error=0
for arm in red green; do
    arm_dir="$RUN_DIR/source/$arm"
    binary="$RUN_DIR/bin/pty-fault-$arm"
    build_log="$RUN_DIR/logs/build-$arm.log"
    if ! "$CC" --target="$TARGET" -std=c11 -O1 -g -Wall -Wextra -Werror -fsanitize=address -fno-omit-frame-pointer -idirafter "$JNI_INCLUDE" -I"$arm_dir" \
            "$HERE/src/fault_injection_fixture.c" -o "$binary" > "$build_log" 2>&1; then
        printf 'compile failed for %s; see %s\n' "$arm" "$build_log"
        cat "$build_log"
        build_error=1
    fi
done
if (( build_error )); then
    for site in grantpt unlockpt ptsname_r fork; do
        mark FAIL "$site failure" "native fixture build failed; see $RUN_DIR/logs/"
    done
    exit 1
fi

run_arm() {
    local arm="$1" site="$2"
    local log="$RUN_DIR/logs/$arm-$site.log"
    local binary="$RUN_DIR/bin/pty-fault-$arm"
    set +e
    (ulimit -c 0; ASAN_OPTIONS='abort_on_error=1:detect_leaks=0' \
        LD_LIBRARY_PATH="$ASAN_DIR:$PREFIX_DIR/lib${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}" \
        "$TIMEOUT" 10s "$binary" "$site") > "$log" 2>&1
    local rc=$?
    set -e
    printf '%s\n' "$rc"
}

for site in grantpt unlockpt ptsname_r fork; do
    red_rc="$(run_arm red "$site")"
    green_rc="$(run_arm green "$site")"
    red_log="$RUN_DIR/logs/red-$site.log"
    green_log="$RUN_DIR/logs/green-$site.log"
    red_witness="$(grep '^WITNESS ' "$red_log" | tail -n 1 || true)"
    green_witness="$(grep '^WITNESS ' "$green_log" | tail -n 1 || true)"

    red_ok=0
    if [[ "$red_rc" == 0 && "$red_witness" == *"site=$site "* && \
          "$red_witness" == *"injection_fired=1 "* && \
          "$red_witness" == *"ptm_open=1 "* && \
          "$red_witness" == *"close_calls=0 "* && \
          "$red_witness" == *"dispatch_ok=1"* ]]; then
        red_ok=1
    fi
    green_ok=0
    if [[ "$green_rc" == 0 && "$green_witness" == *"site=$site "* && \
          "$green_witness" == *"injection_fired=1 "* && \
          "$green_witness" == *"ptm_open=0 "* && \
          "$green_witness" == *"close_calls=1 "* && \
          "$green_witness" == *"close_result=0 "* && \
          "$green_witness" == *"fd_errno=9 "* && \
          "$green_witness" == *"dispatch_ok=1"* ]]; then
        green_ok=1
    fi

    if (( red_ok && green_ok )); then
        mark PASS "$site failure" \
            "RED: injected $site failure leaves ptm open (leak), $red_witness; GREEN: production close(ptm) ran and fd is closed, $green_witness"
    else
        mark FAIL "$site failure" \
            "expected RED leak and GREEN close; RED rc=$red_rc [$red_witness]; GREEN rc=$green_rc [$green_witness]"
    fi
done

if (( failure )); then
    printf 'JNI_FAULT_INJECTION_FAIL\n'
    exit 1
fi
printf 'JNI_FAULT_INJECTION_PASS\n'
exit 0
