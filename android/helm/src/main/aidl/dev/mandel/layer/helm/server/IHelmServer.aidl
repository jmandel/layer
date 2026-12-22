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

    /** Starts an activity on a screen, by am start's arguments. [pkg]: whose it is, if known. */
    String open(int screen, in String[] intent, @nullable String pkg);
    /** What popped up on a screen and went again since last asked, a line each. */
    String messages(int screen);
    /** Brings back an app left behind earlier, as it was. False if it's gone or the owner is using it. */
    boolean takeBack(int screen, String pkg);
    /** The screen as text: one numbered line per control. */
    String see(int screen);
    /** Whether an app is showing something here that it doesn't put in words. */
    boolean unsaid(int screen);
    /** Lines of text seen in a picture of the screen, with left, top, right, bottom for each. Used in readings until something is done to the screen. */
    void seen(int screen, in String[] lines, in int[] boxes);
    /** Every element on the screen as the app describes it, as JSON. Each keeps its ref for act. */
    ParcelFileDescriptor nodes(int screen);
    /** see, without waiting for it to load. */
    String reread(int screen);
    /** The owner's own screen, for "do something with this". Never includes Helm. */
    String seeOwner();
    Bitmap picture(int screen, int maxSide);

    /** The control with a number in the last reading, as nodes gives it. */
    String item(int screen, int item);
    /** An element from nodes as it is now. */
    String again(int screen, int ref);
    /** By position, in the screen's own pixels: for what a picture shows and see() doesn't list. */
    String tapAt(int screen, float x, float y, boolean longPress);
    /** Types into the field with the cursor. */
    String type(int screen, String text, boolean enter);
    String scroll(int screen, int item, String direction);
    String key(int screen, int code);
    /** Does something with an element from nodes: tap, hold, type, enter, show, down, up, left, right, or any action it lists itself. "end": no further to scroll. */
    String act(int screen, int ref, String action, String arg);

    /** The owner driving a screen by hand. */
    oneway void touch(int screen, in MotionEvent event);
    /** What's in the text field with the cursor, or null without one. A screen of ours never gets the keyboard, so Helm offers its own box. */
    @nullable String field(int screen);

    String shell(String run, String command, int timeoutMs);
    /** The same, with all of the output, for scripts to read. */
    ParcelFileDescriptor shellStream(String run, String command, int timeoutMs);
    String writeFile(String path, in ParcelFileDescriptor data);
    /** Kills every process a run started. */
    void stopRun(String run);
    oneway void quit();
}
