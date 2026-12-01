#!/data/data/com.termux/files/usr/bin/bash
# ExtraKeysView 拆卸契约回归（裸 ART）。
#
# 为什么不用 Robolectric：本机（aarch64 / Android 17 的 ART JVM）上 Robolectric 4.10
# 在 finallyAfterTest 阶段稳定抛 "ShadowActivityThread.reset: ActivityThread not set"，
# 三个用例无论代码对错都记 FAIL，无法作为判据。裸 ART 用真实框架、真实 dex，能给出区分度。
#
# 用法：scripts/art-regression-extrakeys.sh
# 退出码：0 = 三条臂全部通过；1 = 有臂失败或构建失败。
set -u
R="$(cd "$(dirname "$0")/.." && pwd)"
APP="$R/app/build/outputs/apk/debug/termux-app_apt-android-7-debug_universal.apk"
FEATURE="$R/support_ui/build/outputs/apk/debug/support_ui-debug.apk"
NDK_VERSION="${NDK_VERSION:-30.0.15729638}"

if [ ! -f "$APP" ] || [ ! -f "$FEATURE" ]; then
    echo "[build] APK 缺失，先构建 debug 包"
    ( cd "$R" && ./gradlew :app:assembleDebug :support_ui:assembleDebug --offline \
        -PndkVersion="$NDK_VERSION" --console=plain --no-daemon ) || exit 1
fi

# 探针随 debug 源集编译进 app APK（见 app/src/debug/java/com/termux/probe/Probe.java）
if ! command -v su >/dev/null 2>&1; then
    echo "需要 root（su）启动 app_process64" >&2
    exit 1
fi

out=$(su -c "CLASSPATH='$APP:$FEATURE' /system/bin/app_process64 /data/local/tmp com.termux.probe.Probe" 2>&1)
rc=$?
echo "$out"
# app_process 可能把退出码吞掉，按最终判定行兜底
case "$out" in
    *"RESULT=PASS"*) [ "$rc" -eq 0 ] || rc=0 ;;
    *) rc=1 ;;
esac
echo "[exit] $rc"
exit "$rc"