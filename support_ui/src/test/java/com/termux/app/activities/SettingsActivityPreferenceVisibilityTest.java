package com.termux.app.activities;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.os.Bundle;

import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentActivity;
import androidx.preference.Preference;
import androidx.preference.PreferenceScreen;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.ConscryptMode;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Regression tests for asynchronous Settings preference visibility updates. */
@RunWith(RobolectricTestRunner.class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = 28, manifest = Config.NONE)
public class SettingsActivityPreferenceVisibilityTest {

    private static final String ROOT_FRAGMENT_CLASS =
        "com.termux.app.activities.SettingsActivity$RootPreferencesFragment";

    private static ResourceFreeRootPreferencesFragment newFragment() throws Exception {
        Constructor<ResourceFreeRootPreferencesFragment> constructor =
            ResourceFreeRootPreferencesFragment.class.getDeclaredConstructor();
        constructor.setAccessible(true);
        return constructor.newInstance();
    }

    /**
     * Exercise the new helper directly when present. On the pre-fix tree it did not exist, so
     * drive the existing API-preference caller, whose old implementation called setVisible()
     * directly. This keeps the same observable assertions meaningful on both revisions.
     */
    private static void updateApiPreference(Fragment fragment, Preference preference,
                                             Context context) throws Exception {
        Class<?> rootFragment = Class.forName(ROOT_FRAGMENT_CLASS);
        try {
            Method setter = rootFragment.getDeclaredMethod(
                "setPreferenceVisible", Preference.class, boolean.class);
            setter.setAccessible(true);
            setter.invoke(fragment, preference, false);
        } catch (NoSuchMethodException preFixImplementation) {
            Method legacyCaller = rootFragment.getDeclaredMethod(
                "configureTermuxAPIPreference", Context.class);
            legacyCaller.setAccessible(true);
            legacyCaller.invoke(fragment, context);
        }
    }

    private static void attach(FragmentActivity activity, Fragment fragment) {
        activity.getSupportFragmentManager().beginTransaction()
            .add(fragment, "settings-preference-visibility")
            .commitNow();
    }

    private static Thread invokeFromWorker(Fragment fragment, Preference preference,
                                           Context context, AtomicReference<Throwable> failure) {
        Thread worker = new Thread(() -> {
            try {
                updateApiPreference(fragment, preference, context);
            } catch (Throwable error) {
                failure.set(error);
            }
        }, "preference-visibility-test-worker");
        worker.start();
        return worker;
    }

    @Test
    public void unattachedFragmentDoesNotChangePreferenceVisibility() throws Exception {
        ActivityController<FragmentActivity> controller =
            Robolectric.buildActivity(FragmentActivity.class).create();
        FragmentActivity activity = controller.get();
        ResourceFreeRootPreferencesFragment fragment = newFragment();
        attach(activity, fragment);
        Preference preference = fragment.apiPreference;
        assertTrue("fixture starts visible", preference.isVisible());

        activity.getSupportFragmentManager().beginTransaction().remove(fragment).commitNow();
        assertFalse("fixture fragment must be detached", fragment.isAdded());
        assertNull("a detached fragment has no activity", fragment.getActivity());

        AtomicReference<Throwable> workerFailure = new AtomicReference<>();
        Thread worker = invokeFromWorker(fragment, preference, activity, workerFailure);
        worker.join(TimeUnit.SECONDS.toMillis(5));

        assertFalse("the caller must complete", worker.isAlive());
        assertNull("the detached update must not throw", workerFailure.get());
        assertTrue("without an activity the method must leave visibility unchanged",
            preference.isVisible());
        controller.destroy();
    }

    // Preference.setVisible() is final in androidx.preference 1.1.1, so observe that the
    // background update remains queued until the main looper is drained.
    @Test
    public void attachedFragmentAppliesVisibilityOnMainLooperAfterQueueIsDrained() throws Exception {
        ActivityController<FragmentActivity> controller =
            Robolectric.buildActivity(FragmentActivity.class).create();
        FragmentActivity activity = controller.get();
        ResourceFreeRootPreferencesFragment fragment = newFragment();
        attach(activity, fragment);
        assertTrue("the fragment must be attached to the real host activity", fragment.isAdded());
        Preference preference = fragment.apiPreference;
        assertTrue("fixture starts visible", preference.isVisible());

        AtomicReference<Throwable> workerFailure = new AtomicReference<>();
        Thread worker = invokeFromWorker(fragment, preference, activity, workerFailure);
        worker.join(TimeUnit.SECONDS.toMillis(5));

        assertFalse("the caller must complete", worker.isAlive());
        assertNull("the background call must not throw", workerFailure.get());
        assertTrue("visibility must not change before the main looper runs", preference.isVisible());

        ShadowLooper.idleMainLooper();

        assertFalse("the queued update must finally apply", preference.isVisible());
        controller.destroy();
    }

    /** Avoid loading root_preferences.xml, absent from this module's Robolectric test APK. */
    public static final class ResourceFreeRootPreferencesFragment
        extends SettingsActivity.RootPreferencesFragment {
        Preference apiPreference;

        @Override
        public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
            PreferenceScreen screen = getPreferenceManager().createPreferenceScreen(requireContext());
            apiPreference = new Preference(requireContext());
            apiPreference.setKey("termux_api");
            screen.addPreference(apiPreference);
            setPreferenceScreen(screen);
        }
    }
}
