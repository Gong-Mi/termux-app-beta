package com.termux.app.activities;

import static org.junit.Assert.assertNull;

import android.webkit.WebView;

import com.termux.app.TermuxActivityFixtures;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

/**
 * The help browser owns a WebView; onDestroy() must stop and release it instead of leaking it.
 *
 * onCreate() is not run (it needs the app's resources and a theme); the WebView is a real one
 * installed by the test, and the production onDestroy() is what releases it.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class HelpActivityWebViewReleaseTest {

    @Test
    public void onDestroyReleasesTheWebView() throws Exception {
        HelpActivity activity = Robolectric.buildActivity(HelpActivity.class).get();
        TermuxActivityFixtures.installFragmentController(activity);
        activity.mWebView = new WebView(activity);

        invokeOnDestroy(activity);

        assertNull("onDestroy must stop and release the WebView instead of leaking it", activity.mWebView);
    }

    /**
     * onDestroy() is protected and, on a tree without the fix, declared only in a framework
     * super class from another package. Invoke the most-derived declaration either way.
     */
    private static void invokeOnDestroy(HelpActivity activity) throws Exception {
        for (Class<?> type = HelpActivity.class; type != null; type = type.getSuperclass()) {
            try {
                java.lang.reflect.Method onDestroy = type.getDeclaredMethod("onDestroy");
                onDestroy.setAccessible(true);
                onDestroy.invoke(activity);
                return;
            } catch (NoSuchMethodException next) {
                // Keep walking up the hierarchy.
            }
        }
        throw new NoSuchMethodException("onDestroy");
    }
}
