package dev.mandel.layer.client.shell;

/** Layer's shell access, for the one app the owner allowed (Helm). */
interface ILayerShell {
    const int READY = 0;
    const int NOT_ALLOWED = 1;
    const int HELPER_STOPPED = 2;

    int state();
    /** Starts a command as the shell user. False unless state() is READY. The command must detach itself. */
    boolean start(String command);
}
