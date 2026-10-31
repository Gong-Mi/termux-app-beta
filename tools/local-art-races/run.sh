#!/bin/sh
# Manual single-case ART entry. Full machine-checked acceptance uses run.py instead.
# usage: sh run.sh BUILD_OUTPUT_ROOT [CASE|all]
set -eu
BUILD=${1:?usage: run.sh BUILD_OUTPUT_ROOT [CASE|all]}
BUILD=$(CDPATH= cd -- "$BUILD" && pwd)
CASE=${2:-all}
case "$CASE" in
    all|append-coalesce-last-bytes|finish-backpressured-final-frame|stop-duplicate-join|viewport-merge-resize-clamp|sink-swap-generation-handoff|paste-backpressure-head-of-line|paste-writer-exit-without-close|queue-close-single-notify-two-producers|reader-worker-writer-three-way-wedge|stop-before-finish-drops-finish|finish-then-stop-clean-exit|client-handoff-post-handoff-delivery|republish-carries-dirty-after-consume) ;;
    *) printf '%s\n' "unknown case: $CASE" >&2; exit 2 ;;
esac
DEX=$BUILD/build/base/dex/classes.dex
[ -f "$DEX" ] || { printf '%s\n' "missing $DEX; run build.sh first" >&2; exit 2; }
DALVIKM=${DALVIKM:-/apex/com.android.art/bin/dalvikvm64}
[ -x "$DALVIKM" ] || { printf '%s\n' "missing $DALVIKM" >&2; exit 2; }
BOOT=${BOOT_JARS:-/apex/com.android.art/javalib/core-oj.jar:/apex/com.android.art/javalib/core-libart.jar:/apex/com.android.art/javalib/okhttp.jar:/apex/com.android.art/javalib/bouncycastle.jar:/apex/com.android.art/javalib/apache-xml.jar:/apex/com.android.i18n/javalib/core-icu4j.jar:/system/framework/framework.jar:/system/framework/framework-graphics.jar:/system/framework/ext.jar}
RUN=$(mktemp -d "$BUILD/standalone-run.XXXXXXXX")
mkdir -p "$RUN/android-data/dalvik-cache" "$RUN/tmp"
exec env -u LD_PRELOAD -u LD_LIBRARY_PATH -u CLASSPATH -u BOOTCLASSPATH -u DEX2OATBOOTCLASSPATH \
    ANDROID_DATA="$RUN/android-data" TMPDIR="$RUN/tmp" \
    "$DALVIKM" -Xallowinmemorycompilation -Xbootclasspath:"$BOOT" \
    -Xusejit:false -Xnoimage-dex2oat -Djava.io.tmpdir="$RUN/tmp" \
    -cp "$DEX" com.termux.terminal.ArtRaceProbe "$CASE"
