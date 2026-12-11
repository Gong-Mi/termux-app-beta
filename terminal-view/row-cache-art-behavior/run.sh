#!/data/data/com.termux/files/usr/bin/bash
# Build and run the row-cache contract under this device's Android ART.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../.." && pwd)"
HOME_DIR="${HOME:?HOME is required}"
SCRATCH_BASE="$HOME_DIR/.hermes/cache/scratch"
OUT_ROOT="$SCRATCH_BASE/sa-h"
GRADLE_LOCK="$SCRATCH_BASE/gradle-b4.lock"
MODE="${1:-all}"
MAIN_CLASS="com.termux.view.TerminalRowNodeCacheArtBehavior"
SOURCE="$HERE/src/com/termux/view/TerminalRowNodeCacheArtBehavior.java"
APP_PROCESS="/system/bin/app_process64"

case "$MODE" in
    all|--negative-control) ;;
    *) echo "usage: $0 [--negative-control]" >&2; exit 2 ;;
esac

# Bind all temporary output to the task-authorized scratch tree, not the inherited Termux TMPDIR.
export TMPDIR="$SCRATCH_BASE"
mkdir -p "$OUT_ROOT" "$SCRATCH_BASE"
OUT="$(mktemp -d "$OUT_ROOT/row-cache-art.XXXXXXXX")"
WORK="$OUT/build"
mkdir -p "$WORK" "$WORK/probe-classes" "$WORK/runtime" "$WORK/home" "$WORK/tmp" \
    "$WORK/android-data/dalvik-cache/arm64"
printf 'RECEIPT_DIR=%s\n' "$OUT"

SDK="$(sed -n 's/^sdk.dir=//p' "$REPO/local.properties" | head -n 1)"
[ -n "$SDK" ] || { echo "sdk.dir missing in $REPO/local.properties" >&2; exit 2; }
ANDROID_JAR=""
while IFS= read -r candidate; do
    if [ -f "$candidate" ]; then ANDROID_JAR="$candidate"; break; fi
done < <(printf '%s\n' "$SDK"/platforms/android-*/android.jar | sort -V -r)
[ -n "$ANDROID_JAR" ] || { echo "no Android platform android.jar under $SDK/platforms" >&2; exit 2; }

if [ ! -x "$APP_PROCESS" ]; then
    echo "missing executable: $APP_PROCESS" >&2
    exit 2
fi
command -v flock >/dev/null 2>&1 || { echo "flock is required for the Gradle lock" >&2; exit 2; }
command -v d8 >/dev/null 2>&1 || true

# Only the two explicitly authorized Java compile tasks; no test/assemble task is run.
if (cd "$REPO" && flock "$GRADLE_LOCK" bash ./gradlew --offline --console=plain \
        -PndkVersion=30.0.15729638 \
        :terminal-view:compileDebugJavaWithJavac \
        :terminal-emulator:compileDebugJavaWithJavac) >"$OUT/gradle.log" 2>&1; then
    cat "$OUT/gradle.log"
else
    rc=$?
    cat "$OUT/gradle.log"
    echo "Gradle class compilation failed: exit=$rc" >&2
    exit "$rc"
fi

VIEW_CLASSES="$REPO/terminal-view/build/intermediates/javac/debug/compileDebugJavaWithJavac/classes"
EMULATOR_CLASSES="$REPO/terminal-emulator/build/intermediates/javac/debug/compileDebugJavaWithJavac/classes"
[ -f "$VIEW_CLASSES/com/termux/view/TerminalRenderer.class" ] || { echo "TerminalRenderer.class missing: $VIEW_CLASSES" >&2; exit 2; }
[ -f "$VIEW_CLASSES/com/termux/view/TerminalRowNodeCache.class" ] || { echo "TerminalRowNodeCache.class missing: $VIEW_CLASSES" >&2; exit 2; }
[ -f "$EMULATOR_CLASSES/com/termux/terminal/TerminalEmulator.class" ] || { echo "TerminalEmulator.class missing: $EMULATOR_CLASSES" >&2; exit 2; }

javac -source 8 -target 8 -cp "$VIEW_CLASSES:$EMULATOR_CLASSES:$ANDROID_JAR" \
    -d "$WORK/probe-classes" "$SOURCE" >"$OUT/javac.log" 2>&1 || {
        rc=$?
        cat "$OUT/javac.log"
        echo "Probe javac failed: exit=$rc" >&2
        exit "$rc"
    }
cat "$OUT/javac.log"

jar cf "$WORK/terminal-view-classes.jar" -C "$VIEW_CLASSES" .
jar cf "$WORK/terminal-emulator-classes.jar" -C "$EMULATOR_CLASSES" .
jar cf "$WORK/row-cache-probe-classes.jar" -C "$WORK/probe-classes" .

D8_CANDIDATES=()
while IFS= read -r candidate; do
    [ -x "$candidate" ] && D8_CANDIDATES+=("$candidate")
done < <(printf '%s\n' "$SDK"/build-tools/*/d8 | sort -V -r)
[ "${#D8_CANDIDATES[@]}" -gt 0 ] || { echo "no executable d8 found under $SDK/build-tools" >&2; exit 2; }

DEX_OUT=""
D8_TRY=0
for candidate in "${D8_CANDIDATES[@]}"; do
    D8_TRY=$((D8_TRY + 1))
    attempt="$WORK/d8-attempt-$D8_TRY"
    mkdir -p "$attempt"
    echo "[d8] trying $candidate"
    set +e
    "$candidate" --lib "$ANDROID_JAR" --min-api 29 --output "$attempt" \
        "$WORK/terminal-emulator-classes.jar" \
        "$WORK/terminal-view-classes.jar" \
        "$WORK/row-cache-probe-classes.jar" >"$OUT/d8-$D8_TRY.log" 2>&1
    d8_rc=$?
    set -e
    cat "$OUT/d8-$D8_TRY.log"
    if [ "$d8_rc" -eq 0 ] && [ -s "$attempt/classes.dex" ] && \
       python3 - "$attempt/classes.dex" <<'PY'
import os, struct, sys
p = sys.argv[1]
with open(p, 'rb') as f:
    header = f.read(36)
if len(header) < 36 or header[:4] != b'dex\n':
    raise SystemExit(1)
if struct.unpack_from('<I', header, 32)[0] != os.path.getsize(p):
    raise SystemExit(1)
PY
    then
        DEX_OUT="$attempt"
        break
    fi
    echo "[d8] rejected $candidate (exit=$d8_rc, absent/invalid classes.dex)"
done
[ -n "$DEX_OUT" ] || { echo "all d8 candidates failed to produce a valid classes.dex" >&2; exit 2; }

cp "$DEX_OUT/classes.dex" "$WORK/runtime/classes.dex"
(cd "$WORK/runtime" && jar cf "$WORK/row-cache-art-runtime.jar" classes.dex)
chmod 0444 "$WORK/runtime/classes.dex" "$WORK/row-cache-art-runtime.jar"

run_app_process() {
    local log="$1"
    shift
    set +e
    env -u LD_PRELOAD -u LD_LIBRARY_PATH \
        ANDROID_ROOT=/system \
        ANDROID_DATA="$WORK/android-data" \
        HOME="$WORK/home" \
        TMPDIR="$WORK/tmp" \
        PATH=/system/bin \
        CLASSPATH="$WORK/row-cache-art-runtime.jar" \
        "$APP_PROCESS" /system/bin "$MAIN_CLASS" "$@" >"$log" 2>&1
    APP_RC=$?
    set -e
    cat "$log"
}

if [ "$MODE" = "--negative-control" ]; then
    run_app_process "$OUT/negative-control.log" --negative-control
    if [ "$APP_RC" -eq 0 ] || ! grep -Fq 'NEGATIVE_CONTROL_ASSERTION_CAUGHT | paletteEqual=true' "$OUT/negative-control.log"; then
        echo "negative control did not fail through the intended unchanged-palette assertion (exit=$APP_RC)" >&2
        exit 1
    fi
    echo "NEGATIVE_CONTROL_INTENTIONAL_NONZERO_EXIT=$APP_RC"
    sha256sum "$SOURCE" "$WORK/runtime/classes.dex" "$WORK/row-cache-art-runtime.jar" \
        "$OUT/negative-control.log" >"$OUT/SHA256SUMS"
    exit "$APP_RC"
fi

run_app_process "$OUT/positive.log"
if [ "$APP_RC" -ne 0 ] || ! grep -Fq 'TERMINAL_ROW_NODE_CACHE_ART_PASS' "$OUT/positive.log"; then
    echo "positive ART behavior probe failed or omitted its completion marker (exit=$APP_RC)" >&2
    exit 1
fi

run_app_process "$OUT/negative-control.log" --negative-control
if [ "$APP_RC" -eq 0 ] || ! grep -Fq 'NEGATIVE_CONTROL_ASSERTION_CAUGHT | paletteEqual=true' "$OUT/negative-control.log"; then
    echo "negative control did not fail through the intended unchanged-palette assertion (exit=$APP_RC)" >&2
    exit 1
fi
echo "PASS | negative control | unchanged palette triggered the intentionally false full-redraw assertion; child exit=$APP_RC"
echo "TERMINAL_ROW_NODE_CACHE_ART_PASS"

{
    printf 'repo=%s\n' "$REPO"
    printf 'branch=%s\n' "$(git -C "$REPO" branch --show-current)"
    printf 'head=%s\n' "$(git -C "$REPO" rev-parse HEAD)"
    printf 'android_jar=%s\n' "$ANDROID_JAR"
    printf 'd8=%s\n' "$candidate"
    printf 'app_process=%s\n' "$APP_PROCESS"
    printf 'negative_control_exit=%s\n' "$APP_RC"
} >"$OUT/receipt.txt"
sha256sum "$SOURCE" "$WORK/runtime/classes.dex" "$WORK/row-cache-art-runtime.jar" \
    "$OUT/positive.log" "$OUT/negative-control.log" "$OUT/gradle.log" \
    >"$OUT/SHA256SUMS"
printf 'ART_RECEIPT=%s\n' "$OUT/receipt.txt"
printf 'ART_SHA256SUMS=%s\n' "$OUT/SHA256SUMS"
