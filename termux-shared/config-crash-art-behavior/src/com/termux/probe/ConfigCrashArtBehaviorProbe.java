package com.termux.probe;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.res.Resources;
import android.os.Looper;
import android.os.Process;

import com.termux.shared.crash.CrashHandler;
import com.termux.shared.errors.Error;
import com.termux.shared.file.FileUtils;
import com.termux.shared.settings.properties.SharedProperties;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.file.TermuxFileUtils;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Real ART AOT(everything)+JIT probe for termux-shared CrashHandler,
 * SharedProperties, and TermuxFileUtils path/permission boundaries.
 */
public final class ConfigCrashArtBehaviorProbe {
    private ConfigCrashArtBehaviorProbe() { }

    public static void main(String[] args) {
        HarnessReceipt.start("config-crash-art-behavior");
        int failures = 0;
        try {
            if (args.length != 1) throw new IllegalArgumentException("expected <scratch-cwd>");
            if (Looper.myLooper() == null) Looper.prepareMainLooper();
            File cwd = new File(args[0]);
            if (!cwd.isDirectory()) throw new IllegalArgumentException("cwd missing: " + cwd);

            boolean odexMapped = isOdexMapped("classes.odex");
            System.out.println("META | uid=" + Process.myUid() + " pid=" + Process.myPid() +
                " aot_odex_mapped=" + odexMapped);
            if (!odexMapped) {
                failures++;
                System.out.println("FAIL | aot_odex_mapped | classes.odex not mapped r-xp");
            }

            Context ctx = createContext();
            if (!testCrashHandlerLog(ctx, cwd)) failures++;
            if (!testSharedPropertiesParse(ctx, cwd)) failures++;
            if (!testTermuxFileUtilsPaths(cwd)) failures++;

            System.out.println(failures == 0 ? "CONFIG_CRASH_ART_BEHAVIOR_PASS" : "CONFIG_CRASH_ART_BEHAVIOR_FAIL | failures=" + failures);
            System.out.flush();
            System.exit(failures == 0 ? 0 : 1);
        } catch (Throwable t) {
            System.out.println("FAIL | uncaught | " + t.getClass().getName() + ": " + t.getMessage());
            t.printStackTrace(System.out);
            System.out.flush();
            System.exit(2);
        }
    }

    private static boolean testCrashHandlerLog(Context ctx, File cwd) {
        File crashFile = new File(cwd, "crash_report.log");
        AtomicBoolean preCalled = new AtomicBoolean(false);
        AtomicBoolean postCalled = new AtomicBoolean(false);

        CrashHandler.CrashHandlerClient client = new CrashHandler.CrashHandlerClient() {
            @Override public boolean onPreLogCrash(Context c, Thread t, Throwable th) {
                preCalled.set(true);
                return false;
            }
            @Override public void onPostLogCrash(Context c, Thread t, Throwable th) {
                postCalled.set(true);
            }
            @Override public String getCrashLogFilePath(Context c) {
                return crashFile.getAbsolutePath();
            }
            @Override public String getAppInfoMarkdownString(Context c) {
                return "## App Info\nprobe=art\n";
            }
        };

        RuntimeException boom = new RuntimeException("art_probe_crash_marker");
        CrashHandler handler = CrashHandler.getCrashHandler(ctx, client);
        handler.logCrash(Thread.currentThread(), boom);

        StringBuilder content = new StringBuilder();
        Error err = FileUtils.readTextFromFile("crash-read", crashFile.getAbsolutePath(), StandardCharsets.UTF_8, content, false);
        String txt = content.toString();
        boolean ok = err == null && preCalled.get() && postCalled.get() && crashFile.isFile()
            && txt.contains("art_probe_crash_marker") && txt.contains("probe=art");
        System.out.println((ok ? "PASS" : "FAIL") + " | crash_handler_log | pre=" + preCalled.get() +
            " post=" + postCalled.get() + " exists=" + crashFile.isFile() + " len=" + txt.length());
        return ok;
    }

    private static boolean testSharedPropertiesParse(Context ctx, File cwd) {
        File propFile = new File(cwd, "termux.properties");
        String body = "# comment line\n"
            + "use-black-ui = true\n"
            + "terminal-margin-adjustment = false\n"
            + "bell-character = beep\n";
        Error wErr = FileUtils.writeTextToFile("prop-write", propFile.getAbsolutePath(), StandardCharsets.UTF_8, body, false);
        Properties props = SharedProperties.getPropertiesFromFile(ctx, propFile, null);
        boolean tVal = SharedProperties.isPropertyValueTrue(ctx, propFile, "use-black-ui", true);
        boolean fVal = SharedProperties.isPropertyValueFalse(ctx, propFile, "terminal-margin-adjustment", true);
        String bell = SharedProperties.getProperty(ctx, propFile, "bell-character", "ignore");

        boolean ok = wErr == null && props != null && tVal && fVal && "beep".equals(bell);
        System.out.println((ok ? "PASS" : "FAIL") + " | shared_properties_parse | tVal=" + tVal +
            " fVal=" + fVal + " bell=" + bell);
        return ok;
    }

    private static boolean testTermuxFileUtilsPaths(File cwd) {
        String expanded = TermuxFileUtils.getExpandedTermuxPath("~/probe_sub");
        String expected = TermuxConstants.TERMUX_HOME_DIR_PATH + "/probe_sub";
        String unexpanded = TermuxFileUtils.getUnExpandedTermuxPath(expected);
        String canonical = TermuxFileUtils.getCanonicalPath("sub/../sub/file.txt", cwd.getAbsolutePath(), false);
        File subDir = new File(cwd, "validated_dir");
        Error dirErr = FileUtils.createDirectoryFile("validated-dir", subDir.getAbsolutePath());
        FileUtils.setFilePermissions("validated-dir", subDir.getAbsolutePath(), "rwx------");
        boolean ok = expected.equals(expanded) && "~/probe_sub".equals(unexpanded)
            && canonical.equals(new File(cwd, "sub/file.txt").getAbsolutePath())
            && dirErr == null && subDir.isDirectory();
        System.out.println((ok ? "PASS" : "FAIL") + " | termux_file_utils_paths | expandedOk=" + expected.equals(expanded) +
            " unexpanded=" + unexpanded + " canonicalOk=" + canonical.endsWith("/sub/file.txt") +
            " dirExists=" + subDir.isDirectory());
        return ok;
    }

    @SuppressWarnings("deprecation")
    private static Context createContext() throws Exception {
        Class<?> atClass = Class.forName("android.app.ActivityThread");
        Object at = atClass.getMethod("systemMain").invoke(null);
        Context sysCtx = (Context) atClass.getMethod("getSystemContext").invoke(at);
        Resources sysRes = sysCtx.getResources();
        Resources wrappedRes = new Resources(sysRes.getAssets(), sysRes.getDisplayMetrics(), sysRes.getConfiguration()) {
            @Override public String getString(int id) { return "res-" + id; }
            @Override public String getString(int id, Object... formatArgs) { return "res-" + id; }
        };
        return new ContextWrapper(sysCtx) {
            @Override public String getPackageName() { return "com.termux"; }
            @Override public Resources getResources() { return wrappedRes; }
        };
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
}
