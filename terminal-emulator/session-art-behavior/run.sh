#!/data/data/com.termux/files/usr/bin/bash
# Real app_process64 PTY/session behavior probe. All generated files stay in scratch.
set -euo pipefail
umask 077

HERE="$(cd "$(dirname "$0")" && pwd)"
MODULE="$(cd "$HERE/.." && pwd)"
REPO="$(cd "$MODULE/.." && pwd)"
ORIGINAL_HOME="${HOME:?HOME must be set}"
PREFIX_DIR="${PREFIX:-/data/data/com.termux/files/usr}"
SCRATCH_ROOT="$ORIGINAL_HOME/.hermes/cache/scratch"
RECEIPT_ROOT="$SCRATCH_ROOT/sa-f"
LOCK_FILE="$SCRATCH_ROOT/gradle-b4.lock"
NEGATIVE_CONTROL=0

if [[ $# -gt 1 ]]; then
    printf 'usage: %s [--negative-control]\n' "$0" >&2
    exit 64
fi
if [[ $# -eq 1 ]]; then
    [[ "$1" == '--negative-control' ]] || { printf 'unknown argument: %s\n' "$1" >&2; exit 64; }
    NEGATIVE_CONTROL=1
fi

mkdir -p "$RECEIPT_ROOT" || exit 2
RUN_DIR="$(mktemp -d "$RECEIPT_ROOT/session-art-XXXXXXXX")" || exit 2
mkdir -p "$RUN_DIR"/{tmp,home,cache,classes,dex,native,android-data/dalvik-cache/arm64,cwd}
export TMPDIR="$RUN_DIR/tmp"
export XDG_CACHE_HOME="$RUN_DIR/cache"
LOG="$RUN_DIR/run.log"
exec 3>&1 4>&2
exec >"$LOG" 2>&1

finish() {
    local rc=$?
    trap - EXIT
    exec 1>&3 2>&4
    printf 'RECEIPT_DIR=%s\n' "$RUN_DIR"
    cat "$LOG"
    printf 'RUN_EXIT_CODE=%s\n' "$rc"
    exit "$rc"
}
trap finish EXIT

fail() {
    printf 'FAIL | %s\n' "$*"
    exit 1
}

printf 'SESSION_ART_BEHAVIOR_START\n'
printf 'repo=%s\n' "$REPO"
printf 'branch=%s\n' "$(git -C "$REPO" branch --show-current)"
printf 'head=%s\n' "$(git -C "$REPO" rev-parse HEAD)"
printf 'receipt=%s\n' "$RUN_DIR"
printf 'tmpdir=%s\n' "$TMPDIR"
printf 'negative_control=%s\n' "$NEGATIVE_CONTROL"

repo_root="$(GIT_OPTIONAL_LOCKS=0 git -C "$REPO" rev-parse --show-toplevel 2>&1)"
[[ "$repo_root" == "$REPO" ]] || fail "repository root mismatch: $repo_root"
[[ -x "$REPO/gradlew" ]] || fail "gradlew is not executable"
[[ -d "$SCRATCH_ROOT" ]] || fail "scratch root missing: $SCRATCH_ROOT"
[[ -x "$PREFIX_DIR/bin/javac" ]] || fail "javac missing: $PREFIX_DIR/bin/javac"
[[ -x "$PREFIX_DIR/bin/java" ]] || fail "java missing: $PREFIX_DIR/bin/java"
[[ -x "$PREFIX_DIR/bin/jar" ]] || fail "jar missing: $PREFIX_DIR/bin/jar"
[[ -x /system/bin/app_process64 ]] || fail "app_process64 unavailable"
command -v flock >/dev/null 2>&1 || fail "flock unavailable"
command -v timeout >/dev/null 2>&1 || fail "timeout unavailable"

SDK_ROOT="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$ORIGINAL_HOME/android-sdk}}"
ANDROID_JAR="$SDK_ROOT/platforms/android-36/android.jar"
[[ -f "$ANDROID_JAR" ]] || fail "android.jar missing: $ANDROID_JAR"

printf 'GRADLE_LOCK=%s\n' "$LOCK_FILE"
set +e
(
    cd "$REPO"
    flock "$LOCK_FILE" bash ./gradlew --offline --console=plain -PndkVersion=30.0.15729638 \
        :terminal-emulator:externalNativeBuildDebug :terminal-emulator:compileDebugJavaWithJavac
)
GRADLE_RC=$?
set -e
printf 'GRADLE_EXIT_CODE=%s\n' "$GRADLE_RC"
[[ "$GRADLE_RC" -eq 0 ]] || fail "locked offline Gradle compilation failed; see $LOG"

CLASSES_DIR="$MODULE/build/intermediates/javac/debug/compileDebugJavaWithJavac/classes"
[[ -d "$CLASSES_DIR/com/termux/terminal" ]] || fail "production classes missing: $CLASSES_DIR"
mapfile -t PRODUCTION_CLASSES < <(find "$CLASSES_DIR" -type f -name '*.class' -print | sort)
[[ ${#PRODUCTION_CLASSES[@]} -gt 0 ]] || fail 'no compiled terminal-emulator classes found'

LIB_SOURCE=""
while IFS= read -r candidate; do
    LIB_SOURCE="$candidate"
done < <(find "$MODULE/build/intermediates/cxx" -type f -name libtermux.so -path '*/arm64-v8a/*' -print 2>/dev/null | sort)
[[ -n "$LIB_SOURCE" && -f "$LIB_SOURCE" ]] || fail 'arm64-v8a libtermux.so missing after the locked Gradle build'

ANNOTATION_JAR=""
if [[ -d "$ORIGINAL_HOME/.gradle/caches/modules-2/files-2.1/androidx.annotation/annotation" ]]; then
    while IFS= read -r candidate; do
        ANNOTATION_JAR="$candidate"
    done < <(find "$ORIGINAL_HOME/.gradle/caches/modules-2/files-2.1/androidx.annotation/annotation" \
        -type f -name 'annotation-1.3.0.jar' -print | sort)
fi
[[ -n "$ANNOTATION_JAR" && -f "$ANNOTATION_JAR" ]] || fail 'cached androidx.annotation:annotation:1.3.0 jar missing'

JAVAC="$PREFIX_DIR/bin/javac"
JAVA="$PREFIX_DIR/bin/java"
JAR="$PREFIX_DIR/bin/jar"
PROBE_CLASSES="$RUN_DIR/classes"
mapfile -t PROBE_SOURCES < <(find "$HERE/src" -type f -name '*.java' -print | sort)
[[ ${#PROBE_SOURCES[@]} -gt 0 ]] || fail 'probe Java source missing'
"$JAVAC" -source 8 -target 8 -encoding UTF-8 -nowarn \
    -J-Duser.home="$RUN_DIR/home" \
    -cp "$CLASSES_DIR:$ANDROID_JAR:$ANNOTATION_JAR" \
    -d "$PROBE_CLASSES" "${PROBE_SOURCES[@]}"
mapfile -t PROBE_CLASS_FILES < <(find "$PROBE_CLASSES" -type f -name '*.class' -print | sort)
[[ ${#PROBE_CLASS_FILES[@]} -gt 0 ]] || fail 'javac produced no probe class files'

DEX_OUT="$RUN_DIR/dex"
D8_ROOT="$SDK_ROOT/build-tools"
[[ -d "$D8_ROOT" ]] || fail "build-tools directory missing: $D8_ROOT"
mapfile -t D8_CANDIDATES < <(find "$D8_ROOT" -maxdepth 2 -type f -name d8 -print | sort -V -r)
[[ ${#D8_CANDIDATES[@]} -gt 0 ]] || fail 'no build-tools d8 candidates found'

DEX_READY=0
for candidate in "${D8_CANDIDATES[@]}"; do
    version="$(basename "$(dirname "$candidate")")"
    candidate_out="$RUN_DIR/dex/$version"
    mkdir -p "$candidate_out"
    printf 'D8_TRY=%s\n' "$candidate"
    set +e
    "$candidate" --lib "$ANDROID_JAR" --min-api 26 --output "$candidate_out" \
        "${PRODUCTION_CLASSES[@]}" "${PROBE_CLASS_FILES[@]}" \
        >"$RUN_DIR/d8-$version.log" 2>&1
    d8_rc=$?
    set -e
    printf 'D8_WRAPPER_RC[%s]=%s\n' "$version" "$d8_rc"
    if [[ -s "$candidate_out/classes.dex" ]]; then
        DEX_OUT="$candidate_out"
        DEX_READY=1
        printf 'D8_SELECTED=%s (wrapper)\n' "$version"
        break
    fi

    # Some SDK wrapper shebangs do not work on Termux; retry that version's real
    # D8/R8 archive before moving down to the next build-tools release.
    for archive_name in d8.jar r8.jar; do
        archive="$(dirname "$candidate")/lib/$archive_name"
        [[ -s "$archive" ]] || continue
        mkdir -p "$candidate_out/archive"
        printf 'D8_ARCHIVE_TRY=%s\n' "$archive"
        set +e
        "$JAVA" -Duser.home="$RUN_DIR/home" -cp "$archive" com.android.tools.r8.D8 \
            --lib "$ANDROID_JAR" --min-api 26 --output "$candidate_out/archive" \
            "${PRODUCTION_CLASSES[@]}" "${PROBE_CLASS_FILES[@]}" \
            >"$RUN_DIR/d8-$version-archive.log" 2>&1
        archive_rc=$?
        set -e
        printf 'D8_ARCHIVE_RC[%s,%s]=%s\n' "$version" "$archive_name" "$archive_rc"
        if [[ -s "$candidate_out/archive/classes.dex" ]]; then
            DEX_OUT="$candidate_out/archive"
            DEX_READY=1
            printf 'D8_SELECTED=%s (%s archive)\n' "$version" "$archive_name"
            break
        fi
    done
    [[ "$DEX_READY" -eq 0 ]] || break
done
[[ "$DEX_READY" -eq 1 ]] || fail 'no D8 candidate produced classes.dex; see per-version logs'

DEX="$DEX_OUT/classes.dex"
python3 - "$DEX" <<'PY'
import os, struct, sys
path = sys.argv[1]
with open(path, 'rb') as stream:
    data = stream.read()
if len(data) < 112 or data[:4] != b'dex\n' or data[7] != 0:
    raise SystemExit('invalid DEX magic/header: ' + path)
header_size = struct.unpack_from('<I', data, 36)[0]
file_size = struct.unpack_from('<I', data, 32)[0]
if header_size != 112 or file_size != len(data):
    raise SystemExit('invalid DEX size/header: header=%d actual=%d declared=%d' % (header_size, len(data), file_size))
print('DEX_VALID=1 bytes=%d path=%s' % (len(data), path))
PY

cp "$LIB_SOURCE" "$RUN_DIR/native/libtermux.so"
chmod 0444 "$DEX"
"$JAR" --create --file "$RUN_DIR/probe.jar" -C "$DEX_OUT" classes.dex
chmod 0444 "$RUN_DIR/probe.jar"
chmod 0555 "$RUN_DIR/native/libtermux.so"
[[ -r "$RUN_DIR/probe.jar" && ! -w "$RUN_DIR/probe.jar" ]] || fail 'ART probe JAR is not read-only'
[[ -r "$RUN_DIR/native/libtermux.so" && ! -w "$RUN_DIR/native/libtermux.so" ]] || fail 'ART native library is not read-only'

{
    printf 'repo=%s\nbranch=%s\nhead=%s\n' "$REPO" "$(git -C "$REPO" branch --show-current)" "$(git -C "$REPO" rev-parse HEAD)"
    printf 'lib_source=%s\n' "$LIB_SOURCE"
    sha256sum "$DEX" "$RUN_DIR/probe.jar" "$RUN_DIR/native/libtermux.so" "${PROBE_SOURCES[@]}"
} > "$RUN_DIR/manifest.txt"
printf 'MANIFEST=%s\n' "$RUN_DIR/manifest.txt"
printf 'PROBE_JAR=%s (mode=%s)\n' "$RUN_DIR/probe.jar" "$(stat -c '%a' "$RUN_DIR/probe.jar")"
printf 'DEX=%s (mode=%s)\n' "$DEX" "$(stat -c '%a' "$DEX")"
printf 'NATIVE_SO=%s (mode=%s)\n' "$RUN_DIR/native/libtermux.so" "$(stat -c '%a' "$RUN_DIR/native/libtermux.so")"
printf 'ART_CMD=/system/bin/app_process64 /system/bin --nice-name=session-art-probe com.termux.terminal.SessionArtBehaviorProbe <scratch-cwd> %s\n' "$NEGATIVE_CONTROL"

ART_LOG="$RUN_DIR/art-app-process.log"
set +e
timeout -k 5s 90s env \
    -u LD_PRELOAD -u JAVA_TOOL_OPTIONS -u _JAVA_OPTIONS \
    ANDROID_DATA="$RUN_DIR/android-data" \
    ANDROID_ROOT=/system \
    ANDROID_RUNTIME_ROOT=/apex/com.android.runtime \
    ANDROID_ART_ROOT=/apex/com.android.art \
    ANDROID_I18N_ROOT=/apex/com.android.i18n \
    ANDROID_TZDATA_ROOT=/apex/com.android.tzdata \
    TMPDIR="$RUN_DIR/tmp" HOME="$RUN_DIR/home" \
    CLASSPATH="$RUN_DIR/probe.jar" LD_LIBRARY_PATH="$RUN_DIR/native" \
    /system/bin/app_process64 "-Djava.library.path=$RUN_DIR/native" /system/bin --nice-name=session-art-probe \
    com.termux.terminal.SessionArtBehaviorProbe "$RUN_DIR/cwd" "$NEGATIVE_CONTROL" \
    >"$ART_LOG" 2>&1
ART_RC=$?
set -e
[[ -f "$ART_LOG" ]] || fail 'app_process64 output log missing'
cat "$ART_LOG"
printf 'ART_APP_PROCESS_EXIT=%s\n' "$ART_RC"

if [[ "$NEGATIVE_CONTROL" -eq 0 ]]; then
    [[ "$ART_RC" -eq 0 ]] || fail "app_process64 returned $ART_RC; see $ART_LOG"
    grep -qF 'SESSION_ART_BEHAVIOR_PASS' "$ART_LOG" || fail 'ART success marker missing'
    printf 'SESSION_ART_BEHAVIOR_RUN_PASS\n'
    exit 0
fi

if [[ "$ART_RC" -eq 0 ]]; then
    fail 'negative control unexpectedly returned zero'
fi
grep -qF 'FAIL | screen ASCII+CJK cell positions' "$ART_LOG" || fail 'negative control did not trip the expected screen-text assertion'
grep -qF 'SESSION_ART_BEHAVIOR_FAIL' "$ART_LOG" || fail 'negative control failure summary missing'
printf 'NEGATIVE_CONTROL_DETECTED=screen ASCII+CJK assertion rejected missing echo output\n'
# Deliberately preserve the nonzero exit so the negative-control invocation itself fails.
exit 1
