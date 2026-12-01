package com.termux.view;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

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
 * 回归测试：会话晚于视图挂载到达时，挂起的光标闪烁必须在 attachSession() 恢复。
 *
 * 背景：detach 停闪烁置 mCursorBlinkerSuspendedByDetach；attach 时会话未就绪则保留挂起。
 * 之后 session 通过 attachSession() 绑定时，此前没有任何代码重启闪烁——光标永久停闪
 * （实际使用中被 onWindowFocusChanged 的客户端兜底掩盖）。本用例锁住 attachSession()
 * 里的恢复：清标志、重建 blinker runnable。
 *
 * 判定：视图先 attach（无会话）→ 挂起保留；随后 attachSession(真会话) → 标志清零、
 * runnable 重建为非 null。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class TerminalViewCursorBlinkerLateSessionTest {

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

    /**
     * 与 terminal-emulator 既有测试一致的无 PTY 真会话，并注入真 emulator：
     * setTerminalCursorBlinkerState(true, true) 会查 isCursorEnabled()，
     * 无 emulator 时恒 false、重启被跳过。
     */
    private static Object newSession() throws Exception {
        Object client = Proxy.newProxyInstance(
            Class.forName("com.termux.terminal.TerminalSessionClient").getClassLoader(),
            new Class<?>[] { Class.forName("com.termux.terminal.TerminalSessionClient") },
            (proxy, method, args) -> null);
        Class<?> sessionClass = Class.forName("com.termux.terminal.TerminalSession");
        Constructor<?> ctor = sessionClass.getConstructor(String.class, String.class,
            String[].class, String[].class, Integer.class, Class.forName("com.termux.terminal.TerminalSessionClient"));
        Object session = ctor.newInstance("/unused", "/unused", new String[0], new String[0], null, client);
        Class<?> emulatorClass = Class.forName("com.termux.terminal.TerminalEmulator");
        Constructor<?> ector = emulatorClass.getConstructor(
            Class.forName("com.termux.terminal.TerminalOutput"), int.class, int.class, int.class, int.class,
            Integer.class, Class.forName("com.termux.terminal.TerminalSessionClient"));
        Object emulator = ector.newInstance(session, 40, 4, 8, 16, null, client);
        Field emu = sessionClass.getDeclaredField("mEmulator");
        emu.setAccessible(true);
        emu.set(session, emulator);
        return session;
    }

    @Test
    public void lateSessionRestartsSuspendedBlinker() throws Exception {
        TerminalView view = new TerminalView(RuntimeEnvironment.getApplication(), null);

        set(view, "mTerminalCursorBlinkerHandler", new android.os.Handler(android.os.Looper.getMainLooper()));
        set(view, "mTerminalCursorBlinkerRunnable", newBlinker(view));
        set(view, "mTerminalCursorBlinkerRate", 500);
        set(view, "mTermSession", newSession());

        detach(view);
        ShadowLooper.runUiThreadTasksIncludingDelayedTasks();
        assertFalse("前置：detach 后挂起标志应置位",
            !(Boolean) get(view, "mCursorBlinkerSuspendedByDetach"));

        // 旧会话先解绑（直接置字段，绕开 attachSession(null) 的 NPE 路径）
        set(view, "mTermSession", null);
        // 真实窗口挂载：addView 会回调 onAttachedToWindow() 并让 getWindowToken() 非空。
        // size=0 避开 layout/updateSize 对 mRenderer 的依赖（本用例不测渲染）。
        android.view.WindowManager wm = (android.view.WindowManager)
            RuntimeEnvironment.getApplication().getSystemService(android.content.Context.WINDOW_SERVICE);
        android.view.WindowManager.LayoutParams lp = new android.view.WindowManager.LayoutParams(
            0, 0, android.view.WindowManager.LayoutParams.TYPE_APPLICATION, 0, android.graphics.PixelFormat.RGBA_8888);
        wm.addView(view, lp);
        // 先冲刷 looper：把 addView 排队的 dispatchAttachedToWindow 在 attachSession 之前跑完，
        // 否则它会推迟到 attachSession 之后执行，实际测到的是 onAttachedToWindow 的恢复分支
        ShadowLooper.runUiThreadTasksIncludingDelayedTasks();
        // attach 时（经真实回调，已执行）不带会话 → 挂起保留

        Object staleRunnable = get(view, "mTerminalCursorBlinkerRunnable");
        set(view, "mTerminalCursorBlinkerRunnable", null);   // 模拟 stop 后无活跃 runnable

        Object lateSession = newSession();
        boolean changed = view.attachSession((com.termux.terminal.TerminalSession) lateSession);
        ShadowLooper.runUiThreadTasksIncludingDelayedTasks();

        assertFalse("前置：attachSession 应接受新会话", !changed);
        assertNull("会话就绪后挂起标志必须清零",
            (Boolean) get(view, "mCursorBlinkerSuspendedByDetach") ? "still-suspended" : null);
        Object restarted = get(view, "mTerminalCursorBlinkerRunnable");
        assertNotNull("attachSession 后必须重建 blinker runnable", restarted);
        assertFalse("重启必须是新实例，不能复用 detach 前的旧 runnable",
            restarted == staleRunnable);
    }
}