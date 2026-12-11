package com.termux.app;

import androidx.fragment.app.FragmentActivity;
import androidx.fragment.app.FragmentController;
import androidx.fragment.app.FragmentHostCallback;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;

/** Test-only plumbing for driving TermuxActivity lifecycle callbacks without running onCreate(). */
public final class TermuxActivityFixtures {

    private TermuxActivityFixtures() {
    }

    public static void setField(Object target, String name, Object value) throws Exception {
        Field field = findField(target.getClass(), name);
        field.setAccessible(true);
        field.set(target, value);
    }

    static Object getField(Object target, String name) throws Exception {
        Field field = findField(target.getClass(), name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static Field findField(Class<?> type, String name) throws NoSuchFieldException {
        while (type != null) {
            try {
                return type.getDeclaredField(name);
            } catch (NoSuchFieldException next) {
                type = type.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }

    /**
     * support_ui compiles against termux-shared only (compileOnly), so the session-client types
     * that reach into it are created and attached reflectively, like production code would.
     */
    static Object newActivitySessionClient(TermuxActivity activity) throws Exception {
        return Class.forName("com.termux.app.terminal.TermuxTerminalSessionActivityClient")
            .getConstructor(TermuxActivity.class).newInstance(activity);
    }

    /**
     * TermuxService.onCreate() installs the shell manager that owns the session list. Tests that
     * use a bare service and still attach a session client install a private one.
     */
    static void installShellManager(TermuxService service, android.content.Context context) throws Exception {
        Object shellManager = Class.forName("com.termux.shared.termux.shell.TermuxShellManager")
            .getConstructor(android.content.Context.class).newInstance(context);
        setField(service, "mShellManager", shellManager);
    }

    static void attachSessionClient(TermuxService service, Object client) throws Exception {
        Class<?> clientType = Class.forName("com.termux.app.TermuxSessionActivityClient");
        TermuxService.class.getMethod("setTermuxTerminalSessionClient", clientType).invoke(service, client);
    }

    /**
     * AppCompatActivity lifecycle callbacks dereference the fragment controller that
     * FragmentActivity.onCreate() installs. Tests that drive onStart() or onDestroy() on an
     * uncreated activity install the same controller, so the production callback under test
     * runs without the rest of onCreate().
     */
    public static void installFragmentController(FragmentActivity activity) throws Exception {
        Class<?> hostClass = Class.forName("androidx.fragment.app.FragmentActivity$HostCallbacks");
        Constructor<?> constructor = hostClass.getDeclaredConstructor(FragmentActivity.class);
        constructor.setAccessible(true);
        FragmentController controller = FragmentController.createController(
            (FragmentHostCallback<?>) constructor.newInstance(activity));
        controller.attachHost(null);
        setField(activity, "mFragments", controller);
    }
}
