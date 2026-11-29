package com.termux.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.app.NotificationManager;
import android.content.Context;
import android.os.PowerManager;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * 回归测试：销毁之后不得再刷新/复活前台通知。
 *
 * 背景：onAppShellExited() 会把一段收尾逻辑 post 到 mHandler，其中最后一句是
 * updateNotification()。若 AppShell 在 onDestroy() 前后退出（包括被
 * killAllTermuxExecutionCommands() 杀），这段逻辑会在服务销毁后才执行，
 * updateNotification() 里对非空状态走 NotificationManager.notify(...)，
 * 通知就会在已销毁的服务上重新出现。
 *
 * 处置：onDestroy() 置 mIsDestroyed，updateNotification() 在销毁后直接返回。
 * 这样排队回调仍然投递插件结果（见 TermuxServiceDestroyDispatchTest），只是不再碰通知。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class TermuxServiceNotificationAfterDestroyTest {

    private static void set(Object target, String field, Object value) throws Exception {
        Field f = TermuxService.class.getDeclaredField(field);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static void updateNotification(TermuxService service) throws Exception {
        Method m = TermuxService.class.getDeclaredMethod("updateNotification");
        m.setAccessible(true);
        m.invoke(service);
    }

    private static int notifications() {
        NotificationManager nm = (NotificationManager) RuntimeEnvironment.getApplication()
            .getSystemService(Context.NOTIFICATION_SERVICE);
        return Shadows.shadowOf(nm).getAllNotifications().size();
    }

    @Test
    public void destroyedServiceDoesNotRefreshNotification() throws Exception {
        TermuxService service = Robolectric.buildService(TermuxService.class).create().get();

        PowerManager pm = (PowerManager) RuntimeEnvironment.getApplication()
            .getSystemService(Context.POWER_SERVICE);
        PowerManager.WakeLock lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "termux:test");
        // 先真正持有：基线代码释放未持有的锁会抛 "WakeLock under-locked"，会掩盖本用例要看的通知行为
        lock.acquire();

        // 有 wake lock 时 updateNotification() 走 notify 分支
        set(service, "mWakeLock", lock);
        updateNotification(service);
        assertTrue("前置条件：销毁前刷新通知应当真的发出通知", notifications() > 0);

        service.onDestroy();
        assertEquals("onDestroy() 里的 runStopForeground(true) 应当清掉通知", 0, notifications());

        // 模拟销毁之后才执行的排队回调：再给一次 wake lock，迫使它走 notify 分支
        set(service, "mWakeLock", lock);
        updateNotification(service);

        assertEquals("销毁之后 updateNotification() 不得再发通知", 0, notifications());
    }
}