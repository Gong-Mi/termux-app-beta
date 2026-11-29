package com.termux.app;

import static org.junit.Assert.assertTrue;

import android.content.Intent;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;

/**
 * 回归测试：RunCommandService 在拒绝一个非法 intent 之后必须真正停掉自己。
 *
 * 背景：c225e098 之前 stopService() 只做 runStopForeground() 并返回 START_NOT_STICKY，
 * 没有 stopSelf()，服务会留在 started 状态。c225e098 补了 stopSelf()。
 *
 * 判定：非法 action 走 stopService() 分支后，ShadowService.isStoppedBySelf() 必须为 true；
 * 去掉 stopSelf() 即失败。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class RunCommandServiceStopSelfTest {

    @Test
    public void invalidActionStopsServiceItself() {
        RunCommandService service = Robolectric.buildService(RunCommandService.class).create().get();

        Intent intent = new Intent("com.termux.intent.action.NOT_A_VALID_ACTION");
        service.onStartCommand(intent, 0, 1);

        assertTrue("非法 action 之后必须 stopSelf()，否则服务留在 started 状态",
            Shadows.shadowOf(service).isStoppedBySelf());
    }
}