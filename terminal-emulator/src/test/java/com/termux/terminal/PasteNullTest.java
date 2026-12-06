package com.termux.terminal;

/** Regression: TerminalParserWorker#requestPaste accepts null (explicit null tolerance), so the
 *  emulator must ignore it instead of throwing NPE on the worker thread, which would mark the
 *  session failed and SIGKILL the shell. */
public class PasteNullTest extends TerminalTestCase {

    public void testPasteNullIsIgnored() {
        withTerminalSized(10, 2);
        mTerminal.paste(null);
    }
}