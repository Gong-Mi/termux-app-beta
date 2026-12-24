package com.termux.view;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.ApplicationInfo;
import android.content.res.Resources;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.text.InputType;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;

import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Real ART AOT(everything)+JIT probe for TerminalView InputConnection (IME)
 * and GestureAndScaleRecognizer touch/scroll/cancel behavior.
 */
public final class InputArtBehaviorProbe {
    private InputArtBehaviorProbe() { }

    public static void main(String[] args) {
        HarnessReceipt.start("input-art-behavior");
        int failures = 0;
        try {
            if (args.length != 1) throw new IllegalArgumentException("expected <scratch-cwd>");
            if (Looper.myLooper() == null) Looper.prepareMainLooper();
            File cwd = new File(args[0]);
            if (!cwd.isDirectory()) throw new IllegalArgumentException("cwd missing: " + cwd);

            boolean odexMapped = isOdexMapped("runtime.odex");
            System.out.println("META | uid=" + Process.myUid() + " pid=" + Process.myPid() +
                " aot_odex_mapped=" + odexMapped);
            if (!odexMapped) {
                failures++;
                System.out.println("FAIL | aot_odex_mapped | runtime.odex not mapped r-xp");
            }

            Context ctx = createAppProcessContext();
            SessionClient sessionClient = new SessionClient();
            TerminalSession session = new TerminalSession(
                "/system/bin/sh", cwd.getAbsolutePath(), new String[]{"sh"}, new String[0], 200, sessionClient);
            session.updateSize(80, 24, 10, 20);

            ViewClient viewClient = new ViewClient();
            TerminalView view = new TerminalView(ctx, null);
            view.setTerminalViewClient(viewClient);
            view.setTextSize(14);
            view.attachSession(session);
            view.layout(0, 0, 800, 480);
            view.updateSize();

            final AtomicInteger asyncFailures = new AtomicInteger(failures);
            Thread coordinator = new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        if (!testImeInputTypes(view, viewClient)) asyncFailures.incrementAndGet();
                        if (!testImeComposingAndCommit(view, session)) asyncFailures.incrementAndGet();
                        if (!testImeDeleteSurrounding(view, session)) asyncFailures.incrementAndGet();
                        if (!testGestureRecognizer(ctx)) asyncFailures.incrementAndGet();
                    } catch (Throwable t) {
                        asyncFailures.incrementAndGet();
                        System.out.println("FAIL | coordinator | " + t.getClass().getName() + ": " + t.getMessage());
                        t.printStackTrace(System.out);
                    } finally {
                        if (session.isRunning()) {
                            session.finishIfRunning();
                            waitUntil(() -> sessionClient.finished.get() != null, 5_000L);
                        }
                        int rc = asyncFailures.get() == 0 ? 0 : 1;
                        System.out.println(rc == 0 ? "INPUT_ART_BEHAVIOR_PASS" : "INPUT_ART_BEHAVIOR_FAIL | failures=" + asyncFailures.get());
                        System.out.flush();
                        System.exit(rc);
                    }
                }
            }, "input-probe-coordinator");
            coordinator.start();
            Looper.loop();
        } catch (Throwable t) {
            System.out.println("FAIL | startup | " + t.getClass().getName() + ": " + t.getMessage());
            t.printStackTrace(System.out);
            System.out.flush();
            System.exit(2);
        }
    }

    private static boolean testImeInputTypes(TerminalView view, ViewClient client) {
        client.enforceCharBased = false;
        EditorInfo infoDefault = new EditorInfo();
        InputConnection ic1 = view.onCreateInputConnection(infoDefault);

        client.enforceCharBased = true;
        EditorInfo infoEnforced = new EditorInfo();
        InputConnection ic2 = view.onCreateInputConnection(infoEnforced);

        boolean ok = ic1 != null && ic2 != null
            && infoDefault.inputType == InputType.TYPE_NULL
            && (infoEnforced.inputType & InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD) != 0;
        System.out.println((ok ? "PASS" : "FAIL") + " | ime_input_types | default=" + infoDefault.inputType +
            " enforced=" + infoEnforced.inputType);
        return ok;
    }

    private static boolean testImeComposingAndCommit(TerminalView view, TerminalSession session) throws Exception {
        // Start cat in PTY so committed text is echoed back to screen verbatim
        byte[] startCat = "cat\n".getBytes("UTF-8");
        session.write(startCat, 0, startCat.length);
        Thread.sleep(100);

        EditorInfo info = new EditorInfo();
        InputConnection ic = view.onCreateInputConnection(info);
        ic.setComposingText("ni", 1);
        ic.setComposingText("你好", 1);
        ic.finishComposingText();
        ic.commitText("世界\n", 1);

        boolean seen = waitUntil(() -> {
            String t = session.getTranscriptText(true, false);
            return t != null && t.contains("你好世界");
        }, 4_000L);

        // Send Ctrl-D (EOT) to exit cat
        session.write(new byte[]{4}, 0, 1);
        System.out.println((seen ? "PASS" : "FAIL") + " | ime_composing_commit | seen_utf8=" + seen);
        return seen;
    }

    private static boolean testImeDeleteSurrounding(TerminalView view, TerminalSession session) {
        EditorInfo info = new EditorInfo();
        InputConnection ic = view.onCreateInputConnection(info);
        boolean res = ic.deleteSurroundingText(2, 0);
        boolean keyOk = view.onKeyDown(KeyEvent.KEYCODE_ENTER, new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER));
        boolean ok = res && keyOk && session.isRunning();
        System.out.println((ok ? "PASS" : "FAIL") + " | ime_delete_surrounding | res=" + res + " keyOk=" + keyOk);
        return ok;
    }

    private static boolean testGestureRecognizer(Context ctx) throws InterruptedException {
        final AtomicInteger downCount = new AtomicInteger(0);
        final AtomicInteger tapCount = new AtomicInteger(0);
        final AtomicInteger scrollCount = new AtomicInteger(0);
        final AtomicBoolean sawNonZeroScroll = new AtomicBoolean(false);
        final AtomicBoolean inProgressAfterCancel = new AtomicBoolean(true);
        final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);

        final android.os.Handler mainHandler = new android.os.Handler(Looper.getMainLooper());
        mainHandler.post(() -> {
            GestureAndScaleRecognizer rec = new GestureAndScaleRecognizer(ctx, new GestureAndScaleRecognizer.Listener() {
                @Override public boolean onSingleTapUp(MotionEvent e) { tapCount.incrementAndGet(); return true; }
                @Override public boolean onDoubleTap(MotionEvent e) { return true; }
                @Override public boolean onScroll(MotionEvent e2, float dx, float dy) {
                    scrollCount.incrementAndGet();
                    if (Math.abs(dx) > 0.1f || Math.abs(dy) > 0.1f) sawNonZeroScroll.set(true);
                    return true;
                }
                @Override public boolean onFling(MotionEvent e, float vx, float vy) { return true; }
                @Override public boolean onScale(float focusX, float focusY, float scale) { return true; }
                @Override public boolean onDown(float x, float y) { downCount.incrementAndGet(); return true; }
                @Override public boolean onUp(MotionEvent e) { return true; }
                @Override public void onLongPress(MotionEvent e) { }
            });

            long t0 = SystemClock.uptimeMillis();
            rec.onTouchEvent(MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, 100f, 100f, 0));
            rec.onTouchEvent(MotionEvent.obtain(t0, t0 + 20, MotionEvent.ACTION_UP, 100f, 100f, 0));

            // Wait past DOUBLE_TAP_TIMEOUT (~300ms) so onSingleTapConfirmed fires and scroll is not treated as double-tap
            mainHandler.postDelayed(() -> {
                long t1 = SystemClock.uptimeMillis();
                rec.onTouchEvent(MotionEvent.obtain(t1, t1, MotionEvent.ACTION_DOWN, 200f, 200f, 0));
                for (int i = 1; i <= 6; i++) {
                    rec.onTouchEvent(MotionEvent.obtain(t1, t1 + i * 16, MotionEvent.ACTION_MOVE, 200f, 200f + i * 30f, 0));
                }
                rec.onTouchEvent(MotionEvent.obtain(t1, t1 + 112, MotionEvent.ACTION_CANCEL, 200f, 380f, 0));
                inProgressAfterCancel.set(rec.isInProgress());
                done.countDown();
            }, 400);
        });

        boolean ran = done.await(3, java.util.concurrent.TimeUnit.SECONDS);
        boolean ok = ran && downCount.get() == 2 && tapCount.get() == 1
            && scrollCount.get() > 0 && sawNonZeroScroll.get() && !inProgressAfterCancel.get();
        System.out.println((ok ? "PASS" : "FAIL") + " | gesture_recognizer | down=" + downCount.get() +
            " tap=" + tapCount.get() + " scroll=" + scrollCount.get() +
            " nonZero=" + sawNonZeroScroll.get() + " inProgressAfterCancel=" + inProgressAfterCancel.get());
        return ok;
    }

    private interface Condition { boolean test(); }

    private static boolean waitUntil(Condition cond, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (cond.test()) return true;
            try { Thread.sleep(10); } catch (InterruptedException e) { return false; }
        }
        return cond.test();
    }

    private static boolean isOdexMapped(String name) {
        try (BufferedReader br = new BufferedReader(new FileReader("/proc/self/maps"))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.contains(name) && line.contains("r-xp")) return true;
            }
        } catch (IOException ignored) { }
        return false;
    }

    @SuppressWarnings("deprecation")
    private static Context createAppProcessContext() throws Exception {
        Class<?> atClass = Class.forName("android.app.ActivityThread");
        Object at = atClass.getMethod("systemMain").invoke(null);
        Context sysCtx = (Context) atClass.getMethod("getSystemContext").invoke(at);
        java.lang.reflect.Method loadFonts = android.graphics.Typeface.class.getDeclaredMethod("loadPreinstalledSystemFontMap");
        loadFonts.setAccessible(true);
        loadFonts.invoke(null);
        final Resources sysRes = sysCtx.getResources();
        final Resources wrappedRes = new Resources(sysRes.getAssets(), sysRes.getDisplayMetrics(), sysRes.getConfiguration()) {
            @Override public android.graphics.drawable.Drawable getDrawable(int id, Theme theme) throws NotFoundException {
                if (id == 0) return new android.graphics.drawable.ColorDrawable(0);
                return super.getDrawable(id, theme);
            }
            @Override public android.graphics.drawable.Drawable getDrawable(int id) throws NotFoundException {
                if (id == 0) return new android.graphics.drawable.ColorDrawable(0);
                return super.getDrawable(id);
            }
        };
        return new ContextWrapper(sysCtx) {
            @Override public String getPackageName() { return "com.termux"; }
            @Override public Resources getResources() { return wrappedRes; }
        };
    }

    private static final class ViewClient implements TerminalViewClient {
        volatile boolean enforceCharBased = false;
        @Override public float onScale(float scale) { return scale; }
        @Override public void onSingleTapUp(MotionEvent e) { }
        @Override public boolean shouldBackButtonBeMappedToEscape() { return false; }
        @Override public boolean shouldEnforceCharBasedInput() { return enforceCharBased; }
        @Override public boolean shouldUseCtrlSpaceWorkaround() { return false; }
        @Override public boolean isTerminalViewSelected() { return true; }
        @Override public void copyModeChanged(boolean copyMode) { }
        @Override public void onTerminalRenderingStateChanged(boolean hardware, int layerType) { }
        @Override public boolean onKeyDown(int keyCode, KeyEvent e, TerminalSession session) { return false; }
        @Override public boolean onKeyUp(int keyCode, KeyEvent e) { return false; }
        @Override public boolean onLongPress(MotionEvent event) { return false; }
        @Override public boolean readControlKey() { return false; }
        @Override public boolean readAltKey() { return false; }
        @Override public boolean readShiftKey() { return false; }
        @Override public boolean readFnKey() { return false; }
        @Override public boolean onCodePoint(int codePoint, boolean ctrlDown, TerminalSession session) { return false; }
        @Override public void onEmulatorSet() { }
        @Override public void logError(String tag, String message) { }
        @Override public void logWarn(String tag, String message) { }
        @Override public void logInfo(String tag, String message) { }
        @Override public void logDebug(String tag, String message) { }
        @Override public void logVerbose(String tag, String message) { }
        @Override public void logStackTraceWithMessage(String tag, String message, Exception e) { }
        @Override public void logStackTrace(String tag, Exception e) { }
    }

    private static final class SessionClient implements TerminalSessionClient {
        final AtomicReference<TerminalSession> finished = new AtomicReference<>();
        @Override public void onTextChanged(TerminalSession changedSession) { }
        @Override public void onTitleChanged(TerminalSession changedSession) { }
        @Override public void onSessionFinished(TerminalSession finishedSession) { finished.set(finishedSession); }
        @Override public void onCopyTextToClipboard(TerminalSession session, String text) { }
        @Override public void onPasteTextFromClipboard(TerminalSession session) { }
        @Override public void onBell(TerminalSession session) { }
        @Override public void onColorsChanged(TerminalSession session) { }
        @Override public void onTerminalCursorStateChange(boolean state) { }
        @Override public void setTerminalShellPid(TerminalSession session, int pid) { }
        @Override public Integer getTerminalCursorStyle() { return 0; }
        @Override public void logError(String tag, String message) { }
        @Override public void logWarn(String tag, String message) { }
        @Override public void logInfo(String tag, String message) { }
        @Override public void logDebug(String tag, String message) { }
        @Override public void logVerbose(String tag, String message) { }
        @Override public void logStackTraceWithMessage(String tag, String message, Exception e) { }
        @Override public void logStackTrace(String tag, Exception e) { }
    }
}
