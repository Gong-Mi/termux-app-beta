package com.termux.view;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.os.Handler;
import android.os.Looper;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * 回归测试：视图拆卸会停掉光标闪烁，重新挂上窗口后必须恢复。
 *
 * 背景：8310d864 在 onDetachedFromWindow() 里加了 stopTerminalCursorBlinker()，但
 * onAttachedToWindow() 没有对应的重启，导致"detach → attach"这条路径上光标永久停闪
 * （实际使用中被客户端 onWindowFocusChanged 的 setTerminalCursorBlinkerState(true) 掩盖）。
 *
 * 判定：
 *   - 拆卸前有闪烁时，拆卸必须把恢复挂起；
 *   - 重新挂上时若会话未就绪（这里为 null），挂起状态不能被丢弃，要等会话就绪后再恢复；
 *   - 拆卸前没有闪烁时，不得凭空标记"需要恢复"。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class TerminalViewCursorBlinkerReattachTest {

    private static void set(Object target, String name, Object value) throws Exception {
        Field f = TerminalView.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static Object get(Object target, String name) throws Exception {
        Field f = TerminalView.class.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    private static void detach(TerminalView view) throws Exception {
        Method m = TerminalView.class.getDeclaredMethod("onDetachedFromWindow");
        m.setAccessible(true);
        m.invoke(view);
    }

    private static void attach(TerminalView view) throws Exception {
        Method m = TerminalView.class.getDeclaredMethod("onAttachedToWindow");
        m.setAccessible(true);
        m.invoke(view);
    }

    private static Runnable newBlinker(TerminalView view) throws Exception {
        Class<?> cls = Class.forName("com.termux.view.TerminalView$TerminalCursorBlinkerRunnable");
        Constructor<?> ctor = cls.getDeclaredConstructor(
            TerminalView.class, Class.forName("com.termux.terminal.TerminalSession"), int.class);
        ctor.setAccessible(true);
        return (Runnable) ctor.newInstance(view, null, 100);
    }

    @Test
    public void detachSuspendsAndAttachKeepsSuspensionUntilSessionReady() throws Exception {
        TerminalView view = new TerminalView(RuntimeEnvironment.getApplication(), null);

        set(view, "mTerminalCursorBlinkerHandler", new Handler(Looper.getMainLooper()));
        set(view, "mTerminalCursorBlinkerRunnable", newBlinker(view));

        detach(view);
        assertTrue("拆卸时正在闪烁，必须记下需要在重新挂载后恢复",
            (Boolean) get(view, "mCursorBlinkerSuspendedByDetach"));

        attach(view);
        assertTrue("会话未就绪时，挂起状态不能被丢弃",
            (Boolean) get(view, "mCursorBlinkerSuspendedByDetach"));
    }

    @Test
    public void detachWithoutBlinkerDoesNotMarkSuspension() throws Exception {
        TerminalView view = new TerminalView(RuntimeEnvironment.getApplication(), null);

        detach(view);
        assertFalse("从未启动过闪烁，拆卸不得标记需要恢复",
            (Boolean) get(view, "mCursorBlinkerSuspendedByDetach"));
    }

    @Test
    public void detachAfterExplicitStopDoesNotMarkSuspension() throws Exception {
        TerminalView view = new TerminalView(RuntimeEnvironment.getApplication(), null);

        set(view, "mTerminalCursorBlinkerHandler", new Handler(Looper.getMainLooper()));
        set(view, "mTerminalCursorBlinkerRunnable", newBlinker(view));

        view.setTerminalCursorBlinkerState(false, false);
        detach(view);
        assertFalse("外部已显式停掉闪烁后，拆卸不得标记需要恢复",
            (Boolean) get(view, "mCursorBlinkerSuspendedByDetach"));
    }

    @Test
    public void explicitStopWhileDetachedClearsSuspension() throws Exception {
        TerminalView view = new TerminalView(RuntimeEnvironment.getApplication(), null);

        set(view, "mTerminalCursorBlinkerHandler", new Handler(Looper.getMainLooper()));
        set(view, "mTerminalCursorBlinkerRunnable", newBlinker(view));

        detach(view);
        assertTrue("前置：拆卸时正在闪烁，应置挂起标志",
            (Boolean) get(view, "mCursorBlinkerSuspendedByDetach"));

        view.setTerminalCursorBlinkerState(false, false);
        assertFalse("拆卸期间外部显式关闭闪烁，必须清除挂起标志",
            (Boolean) get(view, "mCursorBlinkerSuspendedByDetach"));
    }
}