package dev.mandel.layer.helm.server;

import android.graphics.Bitmap;
import android.os.ParcelFileDescriptor;
import android.view.MotionEvent;
import android.view.Surface;
import dev.mandel.layer.helm.server.IHelmListener;

/**
 * What HelmServer (shell user) does for the app. Results are plain text for the model; "error: ..." on failure.
 *
 * APPEND-ONLY: Always add new methods at the very end of this interface!
 * Inserting or reordering methods shifts Binder transaction codes and breaks Phone.attach()'s
 * version()/quit() eviction of an older already-running HelmServer across upgrades.
 */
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
    /** Whether nothing in the last reading was in words. */
    boolean wordless(int screen);
    /** Every element on the screen as the app describes it, as JSON. Each keeps its ref for act. */
    ParcelFileDescriptor nodes(int screen);
    /** The owner's own screen, for "do something with this". Never includes Helm. */
    String seeOwner();
    Bitmap picture(int screen, int maxSide);

    /** The control with a number in the last reading, as nodes gives it. */
    String item(int screen, int item);
    /** An element from nodes as it is now. */
    String again(int screen, int ref);
    /** By position, in the screen's own pixels: for what a picture shows and see() doesn't list. */
    String tapAt(int screen, float x, float y, boolean longPress);
    /** Drags from one place to another, stopping before letting go. */
    String drag(int screen, float x1, float y1, float x2, float y2, int ms);
    /** Puts text in the field with the cursor, in place of what's there. */
    String type(int screen, String text, boolean enter);
    /** Types with keys into whatever has the cursor, listed or not. */
    String keys(int screen, String text);
    /** One key by name, or with others held: "ctrl+a". */
    String key(int screen, String name);
    /** Drags the middle of the screen. "end": nothing moved. */
    String scroll(int screen, String way);
    /** Does something with an element from nodes: tap, hold, type, enter, show, down, up, left, right, or any action it lists itself. When scrolling, arg is how many pixels, or empty for a page, and "end" means nothing moved. */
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
    /** Whether a run started this process, however far back. */
    boolean fromRun(int pid);
    oneway void quit();

    String publishFile(String path, in ParcelFileDescriptor data, long bytes, boolean overwrite);
    String setText(int screen, int ref, String text, String mode);
    String paste(int screen, String text, @nullable String html);

    /** Unknown until drawn, then Visible or Unavailable. */
    String previewAvailability(int screen);
    @nullable String topApp(int screen);
    /** Receipts contain status, taskId, pkg and visible. */
    String handoffToOwner(int screen);
    String reclaimFromOwner(int screen, int expectedTaskId);
    String reopen(int screen, int closedTaskId);
    void startScreenWatch(int screen, String token);
    void stopScreenWatch(int screen, String token);
    String snapshotScreenText(int screen);
    void resetScreenReading(int screen);
    @nullable ParcelFileDescriptor[] callOpen(String callId, String number);
    String callSetControl(String callId, boolean agentOutput, boolean agentListen, boolean localMic);
    String callHangup(String callId);
    String callState(String callId);
    String callFlush(String callId, long epoch);

    void parkScreen(int id, long ttlMs);
    boolean unparkScreen(int id);
    /** Structured ContentProvider query/insert/update/delete under shell identity. */
    ParcelFileDescriptor contentOp(String op, String requestJson);
    /** Attach to an already-active or dialing/ringing cellular call without placing one. */
    @nullable ParcelFileDescriptor[] callAttach(String callId, boolean agentOutput);
    /** Release Helm's audio bridge without ending the underlying cellular call. */
    String callDetach(String callId);
}
