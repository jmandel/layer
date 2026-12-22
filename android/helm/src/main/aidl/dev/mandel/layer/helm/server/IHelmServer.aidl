package dev.mandel.layer.helm.server;

import android.graphics.Bitmap;
import android.os.ParcelFileDescriptor;
import android.view.MotionEvent;
import android.view.Surface;
import dev.mandel.layer.helm.server.IHelmListener;

/** What HelmServer (shell user) does for the app. Results are plain text for the model; "error: ..." on failure. */
interface IHelmServer {
    int version();
    void setListener(IHelmListener listener);

    int createScreen(int width, int height, int dpi);
    /** Closes a hidden screen. Its apps go to the back of the owner's recents, still running. */
    void releaseScreen(int screen);

    /** Draws a screen live onto a surface, at any size. Returns a token for unmirror. */
    int mirror(int screen, in Surface surface, int width, int height);
    void unmirror(int token);

    String open(int screen, String component, String uri);
    /** The screen as text: one numbered line per control. */
    String see(int screen);
    /** The owner's own screen, for "do something with this". Never includes Helm. */
    String seeOwner();
    Bitmap picture(int screen, int maxSide);

    String tap(int screen, int item, boolean longPress);
    String type(int screen, int item, String text, boolean enter);
    String scroll(int screen, int item, String direction);
    String key(int screen, int code);

    /** The owner driving a screen by hand. */
    oneway void touch(int screen, in MotionEvent event);
    void setDriving(int screen, boolean driving);

    String shell(String run, String command, int timeoutMs);
    /** The same, with all of the output, for scripts to read. */
    ParcelFileDescriptor shellStream(String run, String command, int timeoutMs);
    String writeFile(String path, in ParcelFileDescriptor data);
    /** Kills every process a run started. */
    void stopRun(String run);
    oneway void quit();
}
