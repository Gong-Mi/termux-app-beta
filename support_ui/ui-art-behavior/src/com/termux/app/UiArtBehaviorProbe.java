package com.termux.app;

import android.content.Context;
import android.content.ContextWrapper;
import android.os.Build;
import android.os.Looper;
import android.os.Process;

import com.termux.app.terminal.RootViewBottomMarginPolicy;
import com.termux.app.terminal.SoftKeyboardTogglePolicy;
import com.termux.shared.android.StoragePermissionCapabilities;
import com.termux.shared.termux.TermuxDataPathUtils;
import com.termux.shared.termux.extrakeys.ExtraKeyButton;
import com.termux.shared.termux.extrakeys.ExtraKeysConstants;
import com.termux.shared.termux.extrakeys.ExtraKeysInfo;
import com.termux.view.HarnessReceipt;

import java.io.BufferedReader;
import java.io.FileReader;
import java.io.IOException;

/**
 * Real ART AOT(everything)+JIT probe for support_ui policies, ExtraKeysInfo,
 * StoragePermissionCapabilities on Android 17, and TermuxDataPathUtils.
 */
public final class UiArtBehaviorProbe {
    private UiArtBehaviorProbe() { }

    public static void main(String[] args) {
        HarnessReceipt.start("ui-art-behavior");
        int failures = 0;
        try {
            if (Looper.myLooper() == null) Looper.prepareMainLooper();
            boolean odexMapped = isOdexMapped("runtime.odex");
            System.out.println("META | uid=" + Process.myUid() + " pid=" + Process.myPid() +
                " sdk=" + Build.VERSION.SDK_INT + " aot_odex_mapped=" + odexMapped);
            if (!odexMapped) {
                failures++;
                System.out.println("FAIL | aot_odex_mapped | runtime.odex not mapped r-xp");
            }

            if (!testExtraKeysInfo()) failures++;
            if (!testMarginFixedPoint()) failures++;
            if (!testSoftKeyboardTogglePolicy()) failures++;
            if (!testClipboardSessionResolver()) failures++;
            if (!testStoragePermissionAndroid17()) failures++;
            if (!testDataPathUtils()) failures++;

            System.out.println(failures == 0 ? "UI_ART_BEHAVIOR_PASS" : "UI_ART_BEHAVIOR_FAIL | failures=" + failures);
            System.out.flush();
            System.exit(failures == 0 ? 0 : 1);
        } catch (Throwable t) {
            System.out.println("FAIL | uncaught | " + t.getClass().getName() + ": " + t.getMessage());
            t.printStackTrace(System.out);
            System.out.flush();
            System.exit(2);
        }
    }

    private static boolean testExtraKeysInfo() throws Exception {
        String json = "[['ESC','CTRL','ALT','TAB','LEFT','RIGHT']]";
        ExtraKeysInfo info = new ExtraKeysInfo(json, "default", ExtraKeysConstants.CONTROL_CHARS_ALIASES);
        ExtraKeyButton[][] matrix = info.getMatrix();
        boolean ok = matrix != null && matrix.length == 1 && matrix[0].length == 6
            && "ESC".equals(matrix[0][0].getKey())
            && "CTRL".equals(matrix[0][1].getKey())
            && "RIGHT".equals(matrix[0][5].getKey());
        System.out.println((ok ? "PASS" : "FAIL") + " | extrakeys_info_parse | rows=" +
            (matrix == null ? -1 : matrix.length) + " cols=" + (matrix != null && matrix.length > 0 ? matrix[0].length : -1));
        return ok;
    }

    private static boolean testMarginFixedPoint() {
        // Initial: viewBottom=2400, visibleWindowBottom=1500, currentMargin=0 -> target=900
        int m1 = RootViewBottomMarginPolicy.targetMarginBottom(2400, 1500, 0);
        // After layout with margin=900: viewBottom=1500, currentMargin=900 -> target=900 (idempotent)
        int m2 = RootViewBottomMarginPolicy.targetMarginBottom(1500, 1500, m1);
        // Keyboard closes: visibleWindowBottom=2400, viewBottom=1500, currentMargin=900 -> target=0
        int m3 = RootViewBottomMarginPolicy.targetMarginBottom(1500, 2400, m2);
        boolean ok = m1 == 900 && m2 == 900 && m3 == 0;
        System.out.println((ok ? "PASS" : "FAIL") + " | root_view_margin_fixedpoint | m1=" + m1 + " m2=" + m2 + " m3=" + m3);
        return ok;
    }

    private static boolean testSoftKeyboardTogglePolicy() {
        boolean ok = SoftKeyboardTogglePolicy.onToggleEnableDisableMode(true) == SoftKeyboardTogglePolicy.Action.DISABLE_AND_PERSIST
            && SoftKeyboardTogglePolicy.onToggleEnableDisableMode(false) == SoftKeyboardTogglePolicy.Action.ENABLE_AND_SHOW
            && SoftKeyboardTogglePolicy.onToggleShowHideMode(true) == SoftKeyboardTogglePolicy.Action.HIDE
            && SoftKeyboardTogglePolicy.onToggleShowHideMode(false) == SoftKeyboardTogglePolicy.Action.SHOW;
        System.out.println((ok ? "PASS" : "FAIL") + " | soft_keyboard_toggle_policy | ok=" + ok);
        return ok;
    }

    private static boolean testClipboardSessionResolver() throws Exception {
        Class<?> cls = Class.forName("com.termux.app.terminal.ClipboardSessionResolver");
        java.lang.reflect.Method m = cls.getDeclaredMethod("resolve", Object.class, Object.class);
        m.setAccessible(true);
        Object r1 = m.invoke(null, "requested", "current");
        Object r2 = m.invoke(null, null, "current");
        boolean ok = "requested".equals(r1) && "current".equals(r2);
        System.out.println((ok ? "PASS" : "FAIL") + " | clipboard_session_resolver | r1=" + r1 + " r2=" + r2);
        return ok;
    }

    private static boolean testStoragePermissionAndroid17() throws Exception {
        Class<?> atClass = Class.forName("android.app.ActivityThread");
        Object at = atClass.getMethod("systemMain").invoke(null);
        Context sysCtx = (Context) atClass.getMethod("getSystemContext").invoke(at);
        StoragePermissionCapabilities.StoragePermissionCapability cap37 =
            StoragePermissionCapabilities.resolve(Build.VERSION.SDK_INT, true);
        StoragePermissionCapabilities.StoragePermissionCapability capLegacy =
            StoragePermissionCapabilities.resolve(29, false);
        StoragePermissionCapabilities.StoragePermissionCapability capPreM =
            StoragePermissionCapabilities.resolve(22, false);
        boolean noneDenied = !StoragePermissionCapabilities.isGranted(
            sysCtx, StoragePermissionCapabilities.StoragePermissionCapability.NONE);
        boolean preMGranted = StoragePermissionCapabilities.isGranted(
            sysCtx, StoragePermissionCapabilities.StoragePermissionCapability.PLATFORM_GRANTED);
        boolean ok = cap37 == StoragePermissionCapabilities.StoragePermissionCapability.MANAGE_EXTERNAL_STORAGE
            && capLegacy == StoragePermissionCapabilities.StoragePermissionCapability.LEGACY
            && capPreM == StoragePermissionCapabilities.StoragePermissionCapability.PLATFORM_GRANTED
            && noneDenied && preMGranted;
        System.out.println((ok ? "PASS" : "FAIL") + " | storage_permission_android17 | sdk=" + Build.VERSION.SDK_INT +
            " cap37=" + cap37 + " noneDenied=" + noneDenied + " preMGranted=" + preMGranted);
        return ok;
    }

    private static boolean testDataPathUtils() {
        String p0 = TermuxDataPathUtils.getInternalPrivateAppDataDirPath("com.termux", Process.myUid());
        String p10 = TermuxDataPathUtils.getInternalPrivateAppDataDirPath("com.termux", 10 * 100000 + Process.myUid());
        boolean ok = "/data/data/com.termux".equals(p0) && "/data/user/10/com.termux".equals(p10);
        System.out.println((ok ? "PASS" : "FAIL") + " | termux_data_path_utils | p0=" + p0 + " p10=" + p10);
        return ok;
    }

    private static boolean isOdexMapped(String name) {
        try (BufferedReader br = new BufferedReader(new FileReader("/proc/self/maps"))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.contains(name) && line.contains("r-xp")) return true;
            }
        } catch (IOException ignored) { }
        return false;
    }
}
