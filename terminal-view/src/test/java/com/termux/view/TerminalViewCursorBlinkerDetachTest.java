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
 * 回归测试：光标闪烁 runnable 在 stop 之后不得再把自己挂回消息队列。
 *
 * 背景：8310d864 给 TerminalView 补了 detach 时 stopTerminalCursorBlinker()，并给
 * TerminalCursorBlinkerRunnable 加了 volatile mStopped；runnable 的 finally 块只在
 * !mStopped 时才 postDelayed(this)。没有这个标志时，若 run() 已经进入 finally，
 * removeCallbacks() 挡不住它重新挂回，光标会继续在已拆卸的视图上闪烁。
 *
 * 判定：stop 之后再次执行该 runnable，主线程队列里不得出现新的回调。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class TerminalViewCursorBlinkerDetachTest {

    private static Object newView() {
        return new TerminalView(RuntimeEnvironment.getApplication(), null);
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field f = TerminalView.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static Object stop(Object view) throws Exception {
        Method m = TerminalView.class.getDeclaredMethod("stopTerminalCursorBlinker");
        m.setAccessible(true);
        return m.invoke(view);
    }

    @Test
    public void stoppedBlinkerDoesNotRequeueItself() throws Exception {
        TerminalView view = (TerminalView) newView();

        Handler handler = new Handler(Looper.getMainLooper());
        set(view, "mTerminalCursorBlinkerHandler", handler);

        // 会话为 null 时 run() 只走 finally 分支，正好只测"是否重新挂回"
        Class<?> runnableClass = Class.forName("com.termux.view.TerminalView$TerminalCursorBlinkerRunnable");
        // 非静态内部类的构造器在字节码里第一个参数是外部类实例
        Constructor<?> ctor = runnableClass.getDeclaredConstructor(
            TerminalView.class, Class.forName("com.termux.terminal.TerminalSession"), int.class);
        ctor.setAccessible(true);
        Runnable blinker = (Runnable) ctor.newInstance(view, null, 100);
        set(view, "mTerminalCursorBlinkerRunnable", blinker);

        blinker.run();
        assertTrue("前置条件：运行中的 blinker 应当把自己挂回队列", handler.hasMessages(0));

        stop(view);
        assertFalse("stop 之后队列里不应还留着回调", handler.hasMessages(0));

        blinker.run();
        assertFalse("stop 之后再次执行 run() 不得重新挂回（否则光标会在已拆卸的视图上继续闪）",
            handler.hasMessages(0));
    }
}