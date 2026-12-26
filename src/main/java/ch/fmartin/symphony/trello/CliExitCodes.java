package ch.fmartin.symphony.trello;

/// Process exit codes used by Symphony command-line entry points.
public final class CliExitCodes {
    /// Expected setup or CLI failure, such as invalid arguments, rejected configuration, or a failed
    /// local preflight check.
    public static final int SETUP_FAILURE = 2;

    /// `start` brought up every selected worker, but not the card helper. Scripts and the installed
    /// systemd user unit (`SuccessExitStatus` in `install.sh`) rely on this value to leave the
    /// workers running.
    public static final int CARD_HELPER_NOT_STARTED = 3;

    private CliExitCodes() {}
}
