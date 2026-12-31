package com.jmandel.nightstand;

/**
 * Coarse gestures for a finger that can't see, used on the bare clock and on the Shelf:
 * taps, drags up and down for volume, sideways flicks, and a still hold.
 * Every touch means exactly one of these, decided by its first 40 dp and never revised.
 * Plain Java: the caller feeds it one finger's positions, in pixels and event-time milliseconds.
 */
final class CompassGestures {
    static final long HOLD_MS = 650;
    /** How far a finger may roll or wobble and still be a tap or a hold. */
    static final float STILL_DP = 40;
    static final float FLICK_DP = 64;
    static final float VOLUME_STEP_DP = 24;
    private static final float EDGE_DP = 20, BACK_DP = 56;
    /** One direction has to beat the other by this much, so a diagonal drag does nothing. */
    private static final float CLEARLY = 1.2f;

    interface Actions {
        void taps(int count);
        /** 0 when a volume drag begins, then the steps up (+) or down (-) as they happen. */
        void volume(int steps);
        /** +1 for a flick to the right, -1 for one to the left. */
        void flick(int direction);
        void held();
        /** A swipe inward from either side edge. */
        void back();
    }

    interface Timer {
        void start(Runnable what, long delayMs);
        void stop(Runnable what);
    }

    /** What the touch has turned out to be. IDLE ignores everything until the next finger comes down. */
    private enum Touch { IDLE, STILL, MOVING, SIDEWAYS, VOLUME }

    private final float density;
    private final Timer timer;
    private final Actions actions;
    private final Runnable hold = this::hold, tapsDone = this::finishTaps;
    private Touch touch = Touch.IDLE;
    private float downX, downY, previousY, volumeY;
    private long downTime;
    private int edge, taps, volumeStep;

    CompassGestures(float density, Timer timer, Actions actions) {
        this.density = density;
        this.timer = timer;
        this.actions = actions;
    }

    void down(float x, float y, long time, int width) {
        timer.stop(tapsDone);
        timer.stop(hold);
        touch = Touch.STILL;
        downX = x;
        downY = previousY = y;
        downTime = time;
        edge = x <= EDGE_DP * density ? 1 : x >= width - EDGE_DP * density ? -1 : 0;
        timer.start(hold, HOLD_MS);
    }

    void move(float x, float y, long time) {
        if (touch == Touch.IDLE) return;
        // Touches can arrive before the timer does.
        if (touch == Touch.STILL && time - downTime >= HOLD_MS) {
            hold();
            return;
        }
        float dx = x - downX, dy = y - downY, still = STILL_DP * density;
        if (touch == Touch.STILL && Math.hypot(dx, dy) > still) {
            touch = Touch.MOVING;
            timer.stop(hold);
            // Earlier taps were taps, whatever this touch is. They may end the touch by changing the mode.
            finishTaps();
        }
        if (touch == Touch.MOVING) {
            if (Math.abs(dy) >= still && Math.abs(dy) >= CLEARLY * Math.abs(dx)) startVolume(dy, still);
            else if (Math.abs(dx) >= still && Math.abs(dx) >= CLEARLY * Math.abs(dy)) touch = Touch.SIDEWAYS;
        }
        if (touch == Touch.VOLUME) {
            int step = (int) ((volumeY - y) / (VOLUME_STEP_DP * density));
            if (step != volumeStep) {
                // Travel past the cap is used up too, so turning back works on the next step.
                int change = step - volumeStep;
                volumeStep = step;
                actions.volume(change);
            }
        }
        previousY = y;
    }

    /** Counts from where the drag became one, so the volume starts from where it is. */
    private void startVolume(float dy, float still) {
        touch = Touch.VOLUME;
        volumeY = Math.abs(previousY - downY) < still ? downY + Math.signum(dy) * still : previousY;
        volumeStep = 0;
        actions.volume(0);
    }

    void up(float x, float y, long time) {
        move(x, y, time);
        timer.stop(hold);
        Touch was = touch;
        touch = Touch.IDLE;
        if (was == Touch.STILL) {
            taps++;
            timer.start(tapsDone, NightSession.TAP_WINDOW_MS);
        } else if (was == Touch.SIDEWAYS || was == Touch.MOVING) {
            float dx = x - downX, across = Math.abs(dx), along = Math.abs(y - downY);
            if (edge * dx >= BACK_DP * density && across >= 2 * along && time - downTime < HOLD_MS) actions.back();
            else if (across >= FLICK_DP * density && across >= CLEARLY * along) actions.flick(dx > 0 ? 1 : -1);
        }
    }

    /** Forgets this touch and any taps still being counted. Also for a second finger or a palm. */
    void cancel() {
        timer.stop(hold);
        timer.stop(tapsDone);
        touch = Touch.IDLE;
        taps = 0;
    }

    private void hold() {
        if (touch != Touch.STILL) return;
        // A tap just before a hold is dropped: pausing for both would confuse who paused.
        cancel();
        actions.held();
    }

    private void finishTaps() {
        timer.stop(tapsDone);
        int count = taps;
        taps = 0;
        if (count > 0) actions.taps(count);
    }
}
