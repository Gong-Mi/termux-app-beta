package com.termux.app;

import static org.junit.Assert.assertTrue;

import android.os.Handler;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

import java.lang.reflect.Field;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 回归测试：TermuxService.onDestroy() 不得丢弃销毁前已排进 mHandler 的回调。
 *
 * 背景：c225e098 在 onDestroy() 末尾加了 mHandler.removeCallbacksAndMessages(null)。
 * 而 onAppShellExited() 的插件结果投递（processPluginExecutionCommandResult）永远走
 * mHandler.post；销毁时排队中的结果会被这一行静默清掉，插件侧只能等到超时。
 *
 * 判定：销毁前排队的回调在销毁后仍必须执行。把 removeCallbacksAndMessages(null)
 * 加回去即失败。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class TermuxServiceDestroyDispatchTest {

    @Test
    public void queuedCallbackSurvivesOnDestroy() throws Exception {
        TermuxService service = Robolectric.buildService(TermuxService.class).create().get();

        Field handlerField = TermuxService.class.getDeclaredField("mHandler");
        handlerField.setAccessible(true);
        Handler handler = (Handler) handlerField.get(service);

        AtomicBoolean delivered = new AtomicBoolean(false);
        handler.post(() -> delivered.set(true));

        service.onDestroy();
        ShadowLooper.runUiThreadTasksIncludingDelayedTasks();

        assertTrue("onDestroy() 丢弃了已排队的回调（插件结果走同一条 post 通道）", delivered.get());
    }
}