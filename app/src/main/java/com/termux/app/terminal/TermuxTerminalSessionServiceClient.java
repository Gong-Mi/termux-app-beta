package com.termux.app.terminal;

import android.app.Service;

import androidx.annotation.NonNull;

import com.termux.app.TermuxService;
import com.termux.shared.termux.shell.command.runner.terminal.TermuxSession;
import com.termux.shared.termux.terminal.TermuxTerminalSessionClientBase;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;

/** The {@link TerminalSessionClient} implementation that may require a {@link Service} for its interface methods. */
public class TermuxTerminalSessionServiceClient extends TermuxTerminalSessionClientBase {

    private static final String LOG_TAG = "TermuxTerminalSessionServiceClient";

    private final TermuxService mService;

    public TermuxTerminalSessionServiceClient(TermuxService service) {
        this.mService = service;
    }

    @Override
    public void setTerminalShellPid(@NonNull TerminalSession terminalSession, int pid) {
        TermuxSession termuxSession = mService.getTermuxSessionForTerminalSession(terminalSession);
        if (termuxSession != null)
            termuxSession.getExecutionCommand().mPid = pid;
    }

    /**
     * The activity is gone, so no activity client will force-finish a plugin session whose result
     * is still pending. Without this, the session lingers and the caller's PendingIntent is never
     * answered. This callback arrives on the main thread via TerminalSessionClientMainThreadWrapper.
     */
    @Override
    public void onSessionFinished(@NonNull TerminalSession finishedSession) {
        TermuxSession termuxSession = mService.getTermuxSessionForTerminalSession(finishedSession);
        if (termuxSession == null) return;
        if (termuxSession.getExecutionCommand() != null &&
            termuxSession.getExecutionCommand().isPluginExecutionCommandWithPendingResult()) {
            mService.removeTermuxSession(finishedSession);
        }
    }

}
