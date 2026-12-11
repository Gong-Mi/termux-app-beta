package com.termux.view;

import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.ConscryptMode;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;

/** A new text size changes the font metrics of every cell, so all previously rendered pixels are stale. */
@RunWith(RobolectricTestRunner.class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = 28)
public class TerminalViewTextSizeInvalidationTest {

    @Test
    public void changingTheTextSizeInvalidatesTheView() {
        TerminalView view = new TerminalView(RuntimeEnvironment.getApplication(), null);
        Shadows.shadowOf(view).clearWasInvalidated();

        view.setTextSize(20);

        assertTrue("new font metrics must invalidate the previous rendering",
            Shadows.shadowOf(view).wasInvalidated());
    }
}
