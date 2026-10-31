package com.termux.view;

/**
 * Probe-side handle for the production package-private
 * {@link TerminalRenderSessionGate}.  The gate class itself is compiled from
 * the unmodified production source; this wrapper only exposes it to the driver
 * package so the probe does not have to copy or reimplement its logic.
 */
public final class RaceGate {
    private final TerminalRenderSessionGate mGate = new TerminalRenderSessionGate();

    public long advance() {
        return mGate.advance();
    }

    public boolean isCurrent(long generation) {
        return mGate.isCurrent(generation);
    }
}
