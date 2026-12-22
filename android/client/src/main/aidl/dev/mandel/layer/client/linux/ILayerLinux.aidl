package dev.mandel.layer.client.linux;

import android.os.ParcelFileDescriptor;

/**
 * The phone's one Linux machine, kept by Layer. Work happens in forks: private
 * copies of the same Debian, made when first named. It starts when needed and
 * stops when it has been idle for a while.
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
    /** JSON: {running, forks, layers, used, size, note}. Doesn't start anything. */
    String status();

    /**
     * Runs a bash script as root in a fork. Reads as the output while it comes,
     * then \u001e and the exit code, or "late" if it ran out of time. stop(run) ends it early.
     */
    ParcelFileDescriptor run(String fork, String run, String script, int seconds);
    oneway void stop(String run);

    /** Copies a file in. Returns "" or what went wrong. */
    String put(String fork, String path, in ParcelFileDescriptor data, long size);
    /** Reads a file. Null if it isn't there. */
    ParcelFileDescriptor get(String fork, String path);

    /** Makes a fork that starts where another is now. */
    void copy(String fork, String to);
    void drop(String fork);
    /** Makes what a fork installed and changed part of what new forks start with. Returns "" or what went wrong. */
    String save(String fork);
}
