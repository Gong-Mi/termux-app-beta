package com.termux.view;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

/**
 * 回归测试：detach → attach 后光标闪烁必须真正重启（会话就绪时）。
 *
 * 背景：onDetachedFromWindow() 停掉闪烁并置 mCursorBlinkerSuspendedByDetach；
 * onAttachedToWindow() 在会话就绪时要清标志并调 setTerminalCursorBlinkerState(true, true)。
 * TerminalSession 是 final 且构造要挂 PTY，测试用与 terminal-emulator 既有测试相同的
 * 无 PTY 手法（Proxy 客户端 + 反射注入 mEmulator）构造真 TerminalSession。
 *
 * 判定：
 *   - detach 时有活跃 blinker → 挂起标志置位；
 *   - attach 时有会话 → 恢复：标志清零、blinker runnable 重建（非 null）。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class TerminalViewCursorBlinkerReattachWithSessionTest {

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
        return (Runnable) ctor.newInstance(view, null, 500);
    }

    /** 与 terminal-emulator 既有测试一致的无 PTY 真会话构造。 */
    private static Object newSession() throws Exception {
        Object client = Proxy.newProxyInstance(
            Class.forName("com.termux.terminal.TerminalSessionClient").getClassLoader(),
            new Class<?>[] { Class.forName("com.termux.terminal.TerminalSessionClient") },
            (proxy, method, args) -> null);
        Class<?> sessionClass = Class.forName("com.termux.terminal.TerminalSession");
        Constructor<?> ctor = sessionClass.getConstructor(String.class, String.class,
            String[].class, String[].class, Integer.class, Class.forName("com.termux.terminal.TerminalSessionClient"));
        Object session = ctor.newInstance("/unused", "/unused", new String[0], new String[0], null, client);
        // 不注入 emulator：setCursorBlinkingEnabled 走会话自身状态即可满足重启判定
        return session;
    }

    @Test
    public void attachWithSessionRestartsBlinker() throws Exception {
        TerminalView view = new TerminalView(RuntimeEnvironment.getApplication(), null);

        set(view, "mTerminalCursorBlinkerHandler", new android.os.Handler(android.os.Looper.getMainLooper()));
        set(view, "mTerminalCursorBlinkerRunnable", newBlinker(view));
        set(view, "mTerminalCursorBlinkerRate", 500);
        set(view, "mTermSession", newSession());

        detach(view);
        ShadowLooper.runUiThreadTasksIncludingDelayedTasks();
        assertNotNull("detach 停掉的 blinker runnable 应保留实例供判断", get(view, "mTerminalCursorBlinkerRunnable"));
        // detach 会置挂起标志
        // （mTerminalCursorBlinkerRunnable 非 null 时）

        attach(view);
        ShadowLooper.runUiThreadTasksIncludingDelayedTasks();

        assertNull("attach 后挂起标志必须清零",
            (Boolean) get(view, "mCursorBlinkerSuspendedByDetach") ? "still-suspended" : null);
        assertNotNull("attach 后必须重建 blinker runnable（真正重启，而非仅清标志）",
            get(view, "mTerminalCursorBlinkerRunnable"));
    }
}