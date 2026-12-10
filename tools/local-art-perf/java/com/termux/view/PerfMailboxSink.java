package com.termux.view;

import com.termux.terminal.TerminalFrameSink;
import com.termux.terminal.TerminalModelFrame;

/**
 * Sink double that mirrors TerminalView's production sink wiring for the local
 * ART harness: publish into the real latest-only mailbox and skip snapshot
 * capture while the consumer still owns the previous frame.
 *
 * <p>Lives in com.termux.view only because TerminalRenderMailbox#peek() is
 * package-private; the mailbox and metrics are the real production classes.</p>
 */
public final class PerfMailboxSink implements TerminalFrameSink {

    private final TerminalRenderMailbox<TerminalModelFrame> mMailbox;

    public PerfMailboxSink(TerminalRenderMailbox<TerminalModelFrame> mailbox) {
        mMailbox = mailbox;
    }

    @Override public void publishFrame(TerminalModelFrame frame) {
        mMailbox.publish(frame);
    }

    @Override public boolean shouldCaptureSnapshot() {
        return mMailbox.peek() == null;
    }
}
