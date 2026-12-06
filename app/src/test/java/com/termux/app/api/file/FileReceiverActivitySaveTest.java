package com.termux.app.api.file;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.AlertDialog;
import android.content.Intent;
import android.os.Looper;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.shadows.ShadowAlertDialog;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Behavior regression test for the async file save path: the name dialog dismisses itself right
 * after the positive/neutral callback returns, so onDismiss must not close the InputStream while
 * the save thread is still reading it.
 */
@RunWith(RobolectricTestRunner.class)
public class FileReceiverActivitySaveTest {

    @Test
    public void dialogDismissDoesNotCloseStreamWhileSaveThreadIsReading() throws Exception {
        File receiveDir = Files.createTempDirectory("file-receiver-save").toFile();

        Intent intent = new Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, "seed");
        TestFileReceiverActivity activity =
            Robolectric.buildActivity(TestFileReceiverActivity.class, intent).create().start().get();
        activity.mReceiveDir = receiveDir;

        BlockingInputStream stream = new BlockingInputStream("payload".getBytes(StandardCharsets.UTF_8));
        activity.promptNameAndSave(stream, "payload.bin");

        AlertDialog dialog = ShadowAlertDialog.getLatestAlertDialog();
        assertNotNull("name dialog was not shown", dialog);
        android.widget.Button positive = dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE);
        assertNotNull("positive button missing", positive);
        android.view.View.OnClickListener positiveListener = shadowOf(positive).getOnClickListener();
        assertNotNull("positive button has no listener", positiveListener);

        // Click through the real AlertDialog button listener: the positive callback starts the
        // save, then the dialog dismisses itself and invokes onDismiss.
        positiveListener.onClick(positive);
        // AlertController delivers the button click via a Handler message.
        shadowOf(Looper.getMainLooper()).idle();

        assertTrue("save thread never entered InputStream.read", stream.readStarted.await(5, TimeUnit.SECONDS));
        assertFalse("onDismiss closed the stream while the save thread was reading", stream.closed);

        stream.releaseRead.countDown();

        File saved = new File(receiveDir, "payload.bin");
        long deadline = System.currentTimeMillis() + 5000;
        while ((!saved.isFile() || saved.length() < 7) && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle();
            Thread.sleep(10);
        }
        assertTrue("saved file missing", saved.isFile());
        assertEquals("payload", new String(Files.readAllBytes(saved.toPath()), StandardCharsets.UTF_8));
    }

    public static class TestFileReceiverActivity extends FileReceiverActivity {
        File mReceiveDir;

        @Override
        public File saveStreamWithName(InputStream in, String attachmentFileName) {
            File out = new File(mReceiveDir, attachmentFileName);
            try (java.io.FileOutputStream stream = new java.io.FileOutputStream(out)) {
                byte[] buffer = new byte[4096];
                int count;
                while ((count = in.read(buffer)) > 0) {
                    stream.write(buffer, 0, count);
                }
                return out;
            } catch (IOException e) {
                return null;
            }
        }
    }

    /** Blocks the first read so the test can observe whether the dialog dismiss closed the stream. */
    private static final class BlockingInputStream extends InputStream {
        final CountDownLatch readStarted = new CountDownLatch(1);
        final CountDownLatch releaseRead = new CountDownLatch(1);
        private final byte[] data;
        private int position;
        volatile boolean closed;

        BlockingInputStream(byte[] data) {
            this.data = data;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int count = read(one, 0, 1);
            return count < 0 ? -1 : (one[0] & 0xff);
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (closed) throw new IOException("stream closed");
            readStarted.countDown();
            try {
                if (!releaseRead.await(5, TimeUnit.SECONDS)) throw new IOException("read not released");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted", e);
            }
            if (closed) throw new IOException("stream closed");
            if (position >= data.length) return -1;
            int count = Math.min(length, data.length - position);
            System.arraycopy(data, position, buffer, offset, count);
            position += count;
            return count;
        }

        @Override
        public void close() {
            closed = true;
        }
    }
}