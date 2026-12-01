package com.termux.probe;
import android.content.Context;
import android.util.AttributeSet;
import android.view.View;
import android.widget.PopupWindow;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/** Fixed-arm probe: same call chain as the 11-29 NPE proof (system context, reflect onDetachedFromWindow),
 *  but against the worktree bytes WITH the null guard. Expect VERDICT=CLEAN on both N1 and N3. */
public final class Probe {
    static final String CLS = "com.termux.shared.termux.extrakeys.ExtraKeysView";
    public static void main(String[] args) throws Exception {
        java.io.PrintStream out = System.out;
        try {
            android.os.Looper.prepareMainLooper();
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object thread = null; String used = null;
            try { thread = at.getMethod("currentActivityThread").invoke(null); used = "currentActivityThread"; } catch (Throwable ignored) { }
            if (thread == null) { thread = at.getMethod("systemMain").invoke(null); used = "systemMain"; }
            Context ctx = (Context) at.getMethod("getSystemContext").invoke(thread);
            out.println("dependency_check=ActivityThread/" + used + " context=" + ctx.getPackageName());
            Class<?> ekv = Class.forName(CLS);
            Constructor<?> ctor = ekv.getConstructor(Context.class, AttributeSet.class);
            Object view = ctor.newInstance(ctx, null);
            out.println("constructed=" + view.getClass().getName());
            Field f = ekv.getDeclaredField("mPopupWindow"); f.setAccessible(true);
            Method detach = ekv.getDeclaredMethod("onDetachedFromWindow"); detach.setAccessible(true);

            String v1 = arm(detach, view);
            out.println("--- N1 null field ---");
            out.println("  VERDICT=" + v1);

            f.set(view, new PopupWindow((View) view));
            String v2 = arm(detach, view);
            Object after = f.get(view);
            out.println("--- N2 non-null field ---");
            out.println("  VERDICT=" + v2 + " field_after=" + after);

            String v3 = arm(detach, view);
            out.println("--- N3 null again ---");
            out.println("  VERDICT=" + v3);

            boolean pass = "CLEAN".equals(v1) && "CLEAN".equals(v2) && after == null && "CLEAN".equals(v3);
            out.println(pass ? "RESULT=PASS" : "RESULT=FAIL");
            out.flush();
            if (!pass) System.exit(1);
        } catch (Throwable t) {
            out.println("PROBE_ERROR=" + t);
            t.printStackTrace(out);
            out.println("RESULT=FAIL");
            out.flush();
            System.exit(1);
        }
    }
    static String arm(Method detach, Object view) {
        try { detach.invoke(view); return "CLEAN"; }
        catch (java.lang.reflect.InvocationTargetException e) {
            Throwable c = e.getCause();
            return "THROWN:" + c.getClass().getName() + " at " + (c.getStackTrace().length>0 ? c.getStackTrace()[0] : "?");
        } catch (Throwable t) { return "OTHER:" + t; }
    }
}
