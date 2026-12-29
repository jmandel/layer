package dev.mandel.layer.client.linux;

import android.os.ParcelFileDescriptor;

/**
 * The phone's one Linux machine, kept by Layer and shared by the apps the owner
 * allowed. What one installs, all have. It starts when needed and stops when it
 * has been idle for a while.
 */
interface ILayerLinux {
    const int READY = 0;
    /** The owner hasn't allowed this app. */
    const int NOT_ALLOWED = 1;
    /** Layer's helper isn't running. */
    const int HELPER_STOPPED = 2;
    /** This phone has no Linux image. */
    const int NOT_INSTALLED = 3;
    /** Its first start, which takes some minutes. status() says how far along it is. */
    const int SETTING_UP = 4;

    int state();
    /** JSON: {installed, running, commands, jobs, used, size}. Doesn't start anything. */
    String status();

    /**
     * Runs a bash script as root in /work/<folder>, which is made if need be. Reads as the output while it comes,
     * then \u001e and the exit code, or "late" if it ran out of time. stop(run) ends it early.
     */
    ParcelFileDescriptor run(String folder, String run, String script, int seconds);
    oneway void stop(String run);

    /** Copies a file in. Returns "" or what went wrong. */
    String put(String path, in ParcelFileDescriptor data, long size);
    /** Reads a file. Null if it isn't there. */
    ParcelFileDescriptor get(String path);

    /** Back to plain Debian. Files in /work stay; whatever was installed is gone. Returns "" or what went wrong. */
    String reset();
    /** Opens a bidirectional TCP stream to 127.0.0.1:<port> inside Linux. Null if unavailable or refused. */
    ParcelFileDescriptor connect(int port);

    String startTask(String folder, String taskId, String script, int seconds);
    /** JSON keyed by task ID. Does not boot the VM. */
    String listTasks();
    void stopTask(String taskId);
    void ackTask(String taskId);
}
