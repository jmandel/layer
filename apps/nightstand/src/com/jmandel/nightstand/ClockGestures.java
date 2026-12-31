package com.jmandel.nightstand;

import android.os.Handler;
import android.view.MotionEvent;

import com.google.mlkit.vision.digitalink.recognition.Ink;

/** Touches while spelling. Keeps handwriting and taps separate from live volume drags. */
final class ClockGestures {
    private static final long VOLUME_HOLD_MS = 500;
    private static final long QUICK_TAP_MS = 220;

    interface Actions {
        boolean touched();
        void cancelTouch();
        void taps(int count);
        void volume(int steps);
        void writingStarted();
        void handwriting(Ink ink);
        void backspace();
        /** Letters, a spoken match, or a pause that spelling made are still waiting for the owner. */
        boolean spellingActive();
        /** While {@code shown}, lifting the held finger would call {@link #cancelSpelling}. */
        void cancelHint(boolean shown);
        void cancelSpelling();
        void exit();

        /** Back, from an edge or from Android, leaves spelling first and Nightstand only after that. */
        default void back() {
            if (spellingActive()) cancelSpelling();
            else exit();
        }
    }

    private final Handler handler;
    private final Actions actions;
    private final float slop, tapRadius, density;
    private Ink.Builder ink;
    private Ink.Stroke.Builder stroke;
    private float downX, downY;
    private float minY, maxY, previousX, travelX, farthest;
    private int edgeDirection;
    private long downTime;
    private int penId;
    // moved and cannotHold are about the finger that's down. hasMovement is about every stroke so far.
    private boolean moved, slidingVolume, hasMovement, heardTitle, cannotHold;
    private boolean cancelOnLift, volumeStepped, hinting;
    private float volumeX;
    private int count, lastVolumeStep;
    private final Runnable complete = this::complete, held = this::startVolume;

    ClockGestures(Handler handler, float slop, float density, Actions actions) {
        this.handler = handler;
        this.slop = slop;
        tapRadius = Math.max(slop, 20 * density);
        this.density = density;
        this.actions = actions;
        reset();
    }

    boolean touch(MotionEvent event, int width) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                heardTitle = actions.touched();
                handler.removeCallbacks(complete);
                handler.removeCallbacks(held);
                handler.postDelayed(held, VOLUME_HOLD_MS);
                penId = event.getPointerId(0);
                downX = event.getX();
                downY = event.getY();
                minY = maxY = downY;
                previousX = downX;
                travelX = 0;
                farthest = 0;
                cannotHold = false;
                edgeDirection = downX <= 20 * density ? 1 : downX >= width - 20 * density ? -1 : 0;
                downTime = event.getEventTime();
                moved = false;
                slidingVolume = false;
                lastVolumeStep = 0;
                stroke = Ink.Stroke.builder();
                point(downX, downY, event.getEventTime());
                break;
            case MotionEvent.ACTION_MOVE:
                if (stroke != null) trackMovement(event);
                break;
            case MotionEvent.ACTION_POINTER_DOWN:
                if (stroke != null) {
                    addPoints(event);
                    // Keep tracing the writing finger. An extra contact ends a hold or volume slide.
                    if (slidingVolume) endHold();
                    else if (!hasMovement && !moved) cancel();
                    else {
                        cannotHold = true;
                        handler.removeCallbacks(held);
                    }
                }
                break;
            case MotionEvent.ACTION_POINTER_UP:
            case MotionEvent.ACTION_UP:
                if (stroke == null || event.getPointerId(event.getActionIndex()) != penId) break;
                if ((event.getFlags() & MotionEvent.FLAG_CANCELED) != 0) cancel();
                else finishStroke(event);
                break;
            case MotionEvent.ACTION_CANCEL:
                if (stroke != null || count != 0) cancel();
                break;
        }
        return true;
    }

    /** A finger held still changes the volume from here on, whichever way it then goes. */
    private void startVolume() {
        // Earlier strokes of a letter don't matter: a finger can rest between two of them.
        if (stroke == null || moved || cannotHold) return;
        slidingVolume = moved = true;
        volumeStepped = false;
        volumeX = previousX;
        cancelOnLift = actions.spellingActive();
        actions.volume(0); // shows the bar
        hint(cancelOnLift);
    }

    /** The finger was lifted on purpose. If it never changed the volume, it was to get out of spelling. */
    private void liftHold() {
        if (cancelOnLift && !volumeStepped) {
            reset();
            actions.cancelSpelling();
        } else {
            endHold();
        }
    }

    /** Ends a hold and nothing else. A letter that was under way waits for its next stroke again. */
    private void endHold() {
        if (!hasMovement) {
            cancel();
            return;
        }
        hint(false);
        stroke = null;
        handler.postDelayed(complete, Handwriting.PEN_UP_MS);
    }

    private void hint(boolean show) {
        if (hinting == show) return;
        hinting = show;
        actions.cancelHint(show);
    }

    private void finishStroke(MotionEvent event) {
        handler.removeCallbacks(held);
        trackMovement(event);
        if (slidingVolume) {
            liftHold();
            return;
        }
        long duration = event.getEventTime() - downTime;
        float dx = event.getX(event.getActionIndex()) - downX;
        float distance = Math.abs(dx);
        // Allow jitter and the small correction after Android resamples a fast finger's position.
        boolean straight = maxY - minY <= Math.max(2 * slop, distance * .2f)
                && travelX <= distance + Math.max(3 * slop, distance * .35f);
        if (straight && edgeDirection * dx >= 56 * density && duration < VOLUME_HOLD_MS) {
            reset();
            actions.back();
            return;
        }
        if (moved && !hasMovement) beginWriting();
        if (straight && count == 0 && dx <= -64 * density && duration <= 280) {
            reset();
            actions.backspace();
            return;
        }
        ink.addStroke(stroke.build());
        stroke = null;
        count++;
        if (heardTitle && !hasMovement) complete();
        else handler.postDelayed(complete, hasMovement ? Handwriting.PEN_UP_MS : NightSession.TAP_WINDOW_MS);
    }

    private void trackMovement(MotionEvent event) {
        addPoints(event);
        if (!slidingVolume) return;
        float x = event.getX(event.findPointerIndex(penId));
        // Only the sideways part of the drag counts.
        int step = (int) ((x - volumeX) / NightSession.PX_PER_STEP);
        if (step != lastVolumeStep) {
            // Consume travel even at the volume cap, so reversing works on the next step.
            actions.volume(step - lastVolumeStep);
            lastVolumeStep = step;
            // Sliding back to where it began is still a volume change, not a cancel.
            volumeStepped = true;
            hint(false);
        }
    }

    private void addPoints(MotionEvent event) {
        int p = event.findPointerIndex(penId);
        for (int i = 0; i < event.getHistorySize(); i++) {
            point(event.getHistoricalX(p, i), event.getHistoricalY(p, i), event.getHistoricalEventTime(i));
        }
        point(event.getX(p), event.getY(p), event.getEventTime());
    }

    private void point(float x, float y, long time) {
        // Touches can arrive before the timer does.
        if (time - downTime >= VOLUME_HOLD_MS) startVolume();
        minY = Math.min(minY, y);
        maxY = Math.max(maxY, y);
        travelX += Math.abs(x - previousX);
        previousX = x;
        float dx = x - downX, dy = y - downY;
        float distance = (float) Math.hypot(dx, dy);
        long elapsed = time - downTime;
        farthest = Math.max(farthest, distance);
        if (distance > slop && elapsed < VOLUME_HOLD_MS) cannotHold = true;
        // A fingertip can roll on a quick tap. A larger stroke, a deliberate small
        // stroke, or a small stroke that doubles back can start handwriting.
        if (!moved && farthest > slop && (farthest > tapRadius || elapsed > QUICK_TAP_MS
                || farthest - distance > slop)) {
            if (edgeDirection * dx <= Math.abs(dy)) edgeDirection = 0;
            moved = true;
        }
        // An inward stroke from an edge can still be Back. Let it resolve before pausing audio.
        if (moved && !slidingVolume && !hasMovement && (edgeDirection == 0 || time - downTime >= VOLUME_HOLD_MS)) {
            beginWriting();
        }
        if (!slidingVolume) stroke.addPoint(Ink.Point.create(x, y, time));
    }

    private void beginWriting() {
        hasMovement = true;
        actions.writingStarted();
    }

    private void complete() {
        int n = count;
        boolean writing = hasMovement;
        Ink snapshot = ink.build();
        reset();
        if (!writing) actions.taps(n);
        else actions.handwriting(snapshot);
    }

    private void cancel() {
        reset();
        actions.cancelTouch();
    }

    void reset() {
        handler.removeCallbacks(complete);
        handler.removeCallbacks(held);
        count = 0;
        hasMovement = false;
        ink = Ink.builder();
        stroke = null;
        hint(false);
    }
}
