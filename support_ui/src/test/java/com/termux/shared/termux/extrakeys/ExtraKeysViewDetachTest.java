package com.termux.shared.termux.extrakeys;

import static org.junit.Assert.assertNull;

import android.content.Context;
import android.widget.PopupWindow;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

/**
 * 回归测试：视图从窗口移除时调用的 onDetachedFromWindow() 不得因弹窗从未打开而崩溃。
 *
 * 环境约束：
 *  - @ConscryptMode(OFF)：conscrypt-openjdk-uber 只带 linux-x86_64 的 JNI，aarch64 宿主上会
 *    UnsatisfiedLinkError；
 *  - includeAndroidResources=false（legacy 资源模式）：本模块是 dynamic feature，
 *    其 local-test APK 是 split，Robolectric 只接受 base APK，二进制模式下必然解析失败。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class ExtraKeysViewDetachTest {

    private ExtraKeysView newView() {
        Context context = RuntimeEnvironment.getApplication();
        return new ExtraKeysView(context, null);
    }

    /** 默认状态：从未打开过弹窗就拆卸——必须不抛异常。 */
    @Test
    public void detachWithoutPopupShownDoesNotThrow() {
        ExtraKeysView view = newView();
        view.onDetachedFromWindow();
    }

    /** 弹窗开了又关（字段已被置 null）后再拆卸——同样必须不抛异常。 */
    @Test
    public void detachAfterPopupDismissedDoesNotThrow() {
        ExtraKeysView view = newView();
        view.dismissPopup();
        view.onDetachedFromWindow();
    }

    /** 弹窗正开着时拆卸：必须关闭并清空字段。 */
    @Test
    public void detachWithOpenPopupClosesAndClearsIt() {
        ExtraKeysView view = newView();
        view.mPopupWindow = new PopupWindow(view);
        view.onDetachedFromWindow();
        assertNull(view.mPopupWindow);
    }
}