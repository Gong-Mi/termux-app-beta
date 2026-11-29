package com.termux.app;

import static org.junit.Assert.assertNull;

import android.content.Context;
import android.os.PowerManager;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.lang.reflect.Field;

/**
 * 回归测试：释放未持有的 WakeLock 不得抛异常。
 *
 * 背景：c225e098 给 actionReleaseWakeLock() 的释放加了 isHeld() 保护。此前直接
 * release()，在锁未被持有（例如刚被系统回收或重复释放）时会抛 RuntimeException，
 * 而 onDestroy() 会走到这里，异常会打断后续清理。
 *
 * 判定：存在未持有的 WakeLock 时，onDestroy() 必须正常完成并把字段置空。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class TermuxServiceWakeLockReleaseTest {

    @Test
    public void releasingUnheldWakeLockDoesNotThrow() throws Exception {
        TermuxService service = Robolectric.buildService(TermuxService.class).create().get();

        PowerManager pm = (PowerManager) RuntimeEnvironment.getApplication()
            .getSystemService(Context.POWER_SERVICE);
        PowerManager.WakeLock lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "termux:test");
        // 故意不 acquire()：模拟"未持有却要释放"的状态

        Field f = TermuxService.class.getDeclaredField("mWakeLock");
        f.setAccessible(true);
        f.set(service, lock);

        service.onDestroy();

        assertNull("释放后字段必须置空", f.get(service));
    }
}