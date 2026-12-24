package com.termux.app;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.ProviderInfo;
import android.content.res.Resources;
import android.database.Cursor;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.system.Os;

import com.termux.filepicker.TermuxDocumentsProvider;
import com.termux.shared.errors.Error;
import com.termux.shared.file.FileUtils;
import com.termux.view.HarnessReceipt;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Real ART AOT(everything)+JIT probe for app module:
 * TermuxDocumentsProvider CRUD/missing-file paths, TermuxInstaller bootstrap JNI,
 * and FileUtils POSIX permissions.
 */
public final class AppArtBehaviorProbe {
    private AppArtBehaviorProbe() { }

    public static void main(String[] args) {
        HarnessReceipt.start("app-art-behavior");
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

            if (!testDocumentsProviderCrud(cwd)) failures++;
            if (!testBootstrapJniLoad()) failures++;
            if (!testFileUtilsPosixPermissions(cwd)) failures++;

            System.out.println(failures == 0 ? "APP_ART_BEHAVIOR_PASS" : "APP_ART_BEHAVIOR_FAIL | failures=" + failures);
            System.out.flush();
            System.exit(failures == 0 ? 0 : 1);
        } catch (Throwable t) {
            System.out.println("FAIL | uncaught | " + t.getClass().getName() + ": " + t.getMessage());
            t.printStackTrace(System.out);
            System.out.flush();
            System.exit(2);
        }
    }

    @SuppressWarnings("deprecation")
    private static boolean testDocumentsProviderCrud(File cwd) throws Exception {
        Class<?> atClass = Class.forName("android.app.ActivityThread");
        Object at = atClass.getMethod("systemMain").invoke(null);
        Context sysCtx = (Context) atClass.getMethod("getSystemContext").invoke(at);
        Resources sysRes = sysCtx.getResources();
        Resources wrappedRes = new Resources(sysRes.getAssets(), sysRes.getDisplayMetrics(), sysRes.getConfiguration()) {
            @Override public String getString(int id) { return "res-" + id; }
        };
        Context ctx = new ContextWrapper(sysCtx) {
            @Override public String getPackageName() { return "com.termux"; }
            @Override public Resources getResources() { return wrappedRes; }
        };

        TermuxDocumentsProvider provider = new TermuxDocumentsProvider();
        ProviderInfo info = new ProviderInfo();
        info.authority = "com.termux.documents";
        info.exported = true;
        info.grantUriPermissions = true;
        info.readPermission = android.Manifest.permission.MANAGE_DOCUMENTS;
        info.writePermission = android.Manifest.permission.MANAGE_DOCUMENTS;
        provider.attachInfo(ctx, info);

        String parentId = cwd.getAbsolutePath();
        String docId = provider.createDocument(parentId, "text/plain", "art_probe_doc.txt");
        try (ParcelFileDescriptor pfd = provider.openDocument(docId, "wt", null);
             FileOutputStream fos = new FileOutputStream(pfd.getFileDescriptor())) {
            fos.write("hello_documents_provider".getBytes(StandardCharsets.UTF_8));
        }

        String readBack;
        try (ParcelFileDescriptor pfd = provider.openDocument(docId, "r", null);
             FileInputStream fis = new FileInputStream(pfd.getFileDescriptor())) {
            byte[] buf = new byte[64];
            int n = fis.read(buf);
            readBack = new String(buf, 0, Math.max(0, n), StandardCharsets.UTF_8);
        }

        String mime = provider.getDocumentType(docId);
        boolean childOk = provider.isChildDocument(parentId, docId);
        int childCount = 0;
        try (Cursor c = provider.queryChildDocuments(parentId, null, (String) null)) {
            if (c != null) childCount = c.getCount();
        }

        provider.deleteDocument(docId);
        boolean missingThrew = false;
        try {
            provider.queryDocument(docId, null);
        } catch (FileNotFoundException expected) {
            missingThrew = true;
        }

        boolean ok = "hello_documents_provider".equals(readBack)
            && "text/plain".equals(mime) && childOk && childCount == 1 && missingThrew;
        System.out.println((ok ? "PASS" : "FAIL") + " | documents_provider_crud | readBack=" + readBack +
            " mime=" + mime + " childOk=" + childOk + " childCount=" + childCount + " missingThrew=" + missingThrew);
        return ok;
    }

    private static boolean testBootstrapJniLoad() {
        byte[] zip = TermuxInstaller.loadZipBytes();
        boolean ok = zip != null;
        System.out.println((ok ? "PASS" : "FAIL") + " | bootstrap_jni_load | nonNull=" + ok +
            " bytes=" + (zip == null ? -1 : zip.length));
        return ok;
    }

    private static boolean testFileUtilsPosixPermissions(File cwd) throws Exception {
        File f = new File(cwd, "perm_test.txt");
        Error writeErr = FileUtils.writeTextToFile("perm-test", f.getAbsolutePath(), StandardCharsets.UTF_8, "perm_payload", false);
        FileUtils.setFilePermissions("perm-test", f.getAbsolutePath(), "rw-------");
        int mode = Os.stat(f.getAbsolutePath()).st_mode & 0777;
        StringBuilder out = new StringBuilder();
        Error readErr = FileUtils.readTextFromFile("perm-test", f.getAbsolutePath(), StandardCharsets.UTF_8, out, false);
        boolean ok = writeErr == null && readErr == null && mode == 0600 && "perm_payload".equals(out.toString());
        System.out.println((ok ? "PASS" : "FAIL") + " | file_utils_posix_perms | mode=" + Integer.toOctalString(mode) +
            " payload=" + out.toString());
        return ok;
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
