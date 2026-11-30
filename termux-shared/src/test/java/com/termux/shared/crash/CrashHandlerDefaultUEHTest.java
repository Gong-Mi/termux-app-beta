package com.termux.shared.crash;

import static org.junit.Assert.assertTrue;

import android.content.Context;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

import java.io.File;
import java.lang.reflect.Constructor;
import java.util.concurrent.atomic.AtomicBoolean;

/** Regression coverage for CrashHandler's own failure path (audit L4-10). */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class CrashHandlerDefaultUEHTest {

    @Test
    public void preLogCallbackFailureStillDelegatesToDefaultHandler() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        AtomicBoolean defaultHandlerCalled = new AtomicBoolean();
        Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.UncaughtExceptionHandler delegate = (thread, throwable) -> defaultHandlerCalled.set(true);
        Thread.setDefaultUncaughtExceptionHandler(delegate);

        try {
            CrashHandler handler = newCrashHandler(context, throwingClient(), true);
            try {
                handler.uncaughtException(new Thread("crashing-thread"), new RuntimeException("original crash"));
            } catch (RuntimeException escaped) {
                throw new AssertionError("uncaughtException leaked the crash-logging failure", escaped);
            }

            assertTrue("default UEH must receive the original crash", defaultHandlerCalled.get());
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous);
        }
    }

    @Test
    public void logCrashCompletesNormalCallbackAndFileLoggingPath() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        File crashLog = new File(context.getCacheDir(), "crash-handler-" + System.nanoTime() + ".md");
        AtomicBoolean preCallbackCalled = new AtomicBoolean();
        AtomicBoolean appInfoCallbackCalled = new AtomicBoolean();
        AtomicBoolean logPathCallbackCalled = new AtomicBoolean();
        AtomicBoolean postCallbackCalled = new AtomicBoolean();
        CrashHandler.CrashHandlerClient client = new CrashHandler.CrashHandlerClient() {
            @Override
            public boolean onPreLogCrash(Context ignored, Thread thread, Throwable throwable) {
                preCallbackCalled.set(true);
                return false;
            }

            @Override
            public void onPostLogCrash(Context ignored, Thread thread, Throwable throwable) {
                postCallbackCalled.set(true);
            }

            @Override
            public String getCrashLogFilePath(Context ignored) {
                logPathCallbackCalled.set(true);
                return crashLog.getAbsolutePath();
            }

            @Override
            public String getAppInfoMarkdownString(Context ignored) {
                appInfoCallbackCalled.set(true);
                return "unit test app info";
            }
        };

        CrashHandler.getCrashHandler(context, client).logCrash(
            new Thread("normal-crash-thread"), new RuntimeException("normal crash report"));

        assertTrue("normal path must enter the pre-log callback", preCallbackCalled.get());
        assertTrue("logCrashToFile must read the app-info callback", appInfoCallbackCalled.get());
        assertTrue("logCrashToFile must request the crash-log destination", logPathCallbackCalled.get());
        assertTrue("normal crash path must invoke the post-log callback", postCallbackCalled.get());
    }

    private static CrashHandler newCrashHandler(Context context,
                                                CrashHandler.CrashHandlerClient client,
                                                boolean isDefaultHandler) throws Exception {
        Constructor<CrashHandler> constructor = CrashHandler.class.getDeclaredConstructor(
            Context.class, CrashHandler.CrashHandlerClient.class, boolean.class);
        constructor.setAccessible(true);
        return constructor.newInstance(context, client, isDefaultHandler);
    }

    private static CrashHandler.CrashHandlerClient throwingClient() {
        return new CrashHandler.CrashHandlerClient() {
            @Override
            public boolean onPreLogCrash(Context context, Thread thread, Throwable throwable) {
                throw new RuntimeException("crash callback failed");
            }

            @Override
            public void onPostLogCrash(Context context, Thread thread, Throwable throwable) { }

            @Override
            public String getCrashLogFilePath(Context context) {
                return "unused";
            }

            @Override
            public String getAppInfoMarkdownString(Context context) {
                return null;
            }
        };
    }
}
