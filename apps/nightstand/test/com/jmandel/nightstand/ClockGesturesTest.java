package com.jmandel.nightstand;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.MotionEvent;

import com.google.mlkit.vision.digitalink.recognition.Ink;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
public class ClockGesturesTest {
    private static final int WIDTH = 1000;
    private static final float X = 500, Y = 300, STEP = NightSession.PX_PER_STEP;

    private final List<String> log = new ArrayList<>();
    private boolean spelling;
    private long downAt;

    private final ClockGestures gestures = new ClockGestures(new Handler(Looper.getMainLooper()), 8, 1,
            new ClockGestures.Actions() {
                @Override public boolean touched() { return false; }
                @Override public void cancelTouch() { log.add("cancelTouch"); }
                @Override public void taps(int count) { log.add("taps " + count); }
                @Override public void volume(int steps) { log.add("volume " + steps); }
                @Override public void writingStarted() { log.add("writing"); spelling = true; }
                @Override public void handwriting(Ink ink) { log.add("letter of " + ink.getStrokes().size()); }
                @Override public void backspace() { log.add("backspace"); }
                @Override public boolean spellingActive() { return spelling; }
                @Override public void cancelHint(boolean shown) { log.add("hint " + shown); }
                @Override public void cancelSpelling() { log.add("cancelSpelling"); spelling = false; }
                @Override public void exit() { log.add("exit"); }
            });

    private void pass(long ms) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms)); }

    private void send(int action, float x, float y, long time) {
        MotionEvent event = MotionEvent.obtain(downAt, time, action, x, y, 0);
        gestures.touch(event, WIDTH);
        event.recycle();
    }

    private void down(float x, float y) {
        downAt = SystemClock.uptimeMillis();
        send(MotionEvent.ACTION_DOWN, x, y, downAt);
    }
    private void move(float x, float y) { send(MotionEvent.ACTION_MOVE, x, y, SystemClock.uptimeMillis()); }
    private void up(float x, float y) { send(MotionEvent.ACTION_UP, x, y, SystemClock.uptimeMillis()); }

    private void secondFinger(float x, float y) {
        MotionEvent.PointerProperties[] ids = new MotionEvent.PointerProperties[2];
        MotionEvent.PointerCoords[] at = new MotionEvent.PointerCoords[2];
        for (int i = 0; i < 2; i++) {
            ids[i] = new MotionEvent.PointerProperties();
            ids[i].id = i;
            ids[i].toolType = MotionEvent.TOOL_TYPE_FINGER;
            at[i] = new MotionEvent.PointerCoords();
            at[i].x = i == 0 ? x : x + 200;
            at[i].y = y;
        }
        MotionEvent event = MotionEvent.obtain(downAt, SystemClock.uptimeMillis(),
                MotionEvent.ACTION_POINTER_DOWN | 1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT,
                2, ids, at, 0, 0, 1, 1, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
        gestures.touch(event, WIDTH);
        event.recycle();
    }

    /** One stroke of a letter, which leaves the next 450 ms open for another. */
    private void stroke() {
        down(X, Y);
        pass(40);
        move(X, Y + 60);
        pass(40);
        up(X, Y + 60);
    }

    private void edgeSwipe() {
        down(5, Y);
        pass(40);
        move(100, Y);
        pass(40);
        up(100, Y);
    }

    private boolean cancelled() { return log.contains("cancelSpelling"); }

    @Test public void liftingJustBeforeTheHoldIsATap() {
        spelling = true;
        down(X, Y);
        pass(499);
        up(X, Y);
        pass(1000);
        assertEquals(List.of("taps 1"), log);
    }

    @Test public void holdingStillAndLiftingCancelsAndIsNeverATap() {
        for (long held : new long[]{500, 501, 3000}) {
            log.clear();
            spelling = true;
            down(X, Y);
            pass(held);
            assertEquals(List.of("volume 0", "hint true"), log);
            up(X, Y);
            pass(1000);
            assertEquals("after " + held, List.of("volume 0", "hint true", "hint false", "cancelSpelling"), log);
        }
    }

    @Test public void aLiftThatArrivesBeforeTheTimerStillCounts() {
        for (long held : new long[]{499, 500, 501}) {
            log.clear();
            spelling = true;
            down(X, Y);
            // The clock hasn't moved, so only the event's own time says how long it was.
            send(MotionEvent.ACTION_UP, X, Y, downAt + held);
            assertEquals("after " + held, held >= 500, cancelled());
            assertEquals(held >= 500, log.contains("volume 0"));
            gestures.reset();
        }
    }

    @Test public void withoutSpellingAHoldIsOnlyForVolume() {
        down(X, Y);
        pass(600);
        up(X, Y);
        pass(1000);
        assertEquals(List.of("volume 0", "cancelTouch"), log);
    }

    @Test public void slidingChangesTheVolumeAndKeepsSpelling() {
        spelling = true;
        down(X, Y);
        pass(500);
        move(X + STEP + 5, Y);
        assertEquals("Lifting wouldn't cancel now", "hint false", log.get(log.size() - 1));
        up(X + STEP + 5, Y);
        assertEquals(List.of("volume 0", "hint true", "volume 1", "hint false", "cancelTouch"), log);
        assertTrue(spelling);
    }

    @Test public void slidingOutAndBackIsNotACancel() {
        spelling = true;
        down(X, Y);
        pass(500);
        move(X + STEP + 5, Y);
        move(X, Y);
        up(X, Y);
        assertTrue(log.contains("volume 1") && log.contains("volume -1"));
        assertFalse(cancelled());
    }

    @Test public void theNextHoldStartsAfresh() {
        slidingOutAndBackIsNotACancel();
        down(X, Y);
        pass(500);
        up(X, Y);
        assertTrue(cancelled());
    }

    @Test public void driftingLessThanAStepStillCancels() {
        spelling = true;
        down(X, Y);
        pass(500);
        move(X + STEP / 2, Y + 200);
        up(X + STEP / 2, Y + 200);
        assertTrue(cancelled());
    }

    @Test public void aHoldBetweenStrokesCancelsTheLetterToo() {
        stroke();
        pass(100);
        down(X, Y);
        pass(500);
        up(X, Y);
        pass(2000);
        assertEquals(List.of("writing", "volume 0", "hint true", "hint false", "cancelSpelling"), log);
    }

    @Test public void volumeBetweenStrokesKeepsTheLetter() {
        stroke();
        pass(100);
        down(X, Y);
        pass(500);
        move(X - STEP - 5, Y);
        up(X - STEP - 5, Y);
        assertFalse(cancelled());
        pass(Handwriting.PEN_UP_MS);
        assertEquals("letter of 1", log.get(log.size() - 1));
    }

    @Test public void anotherStrokeIsStillPartOfTheLetter() {
        stroke();
        pass(100);
        stroke();
        pass(Handwriting.PEN_UP_MS);
        assertEquals(List.of("writing", "letter of 2"), log);
    }

    @Test public void aSystemCancelIsNotALift() {
        spelling = true;
        down(X, Y);
        pass(600);
        send(MotionEvent.ACTION_CANCEL, X, Y, SystemClock.uptimeMillis());
        pass(1000);
        assertEquals(List.of("volume 0", "hint true", "hint false", "cancelTouch"), log);
        assertTrue(spelling);
    }

    @Test public void aSecondFingerIsNotALift() {
        spelling = true;
        down(X, Y);
        pass(600);
        secondFinger(X, Y);
        up(X, Y);
        pass(1000);
        assertEquals(List.of("volume 0", "hint true", "hint false", "cancelTouch"), log);
        assertTrue(spelling);
    }

    @Test public void aSecondFingerBetweenStrokesNeverBecomesAHold() {
        stroke();
        pass(100);
        down(X, Y);
        pass(200);
        secondFinger(X, Y);
        pass(600);
        up(X, Y);
        assertFalse(cancelled());
        assertFalse(log.contains("volume 0"));

        log.clear();
        stroke();
        pass(100);
        down(X, Y);
        pass(600);
        secondFinger(X, Y);
        up(X, Y);
        pass(1000);
        assertFalse(cancelled());
        assertTrue("The letter is still read", log.get(log.size() - 1).startsWith("letter of"));
    }

    @Test public void theFirstEdgeSwipeCancelsAndTheNextLeaves() {
        spelling = true;
        edgeSwipe();
        assertEquals(List.of("cancelSpelling"), log);
        edgeSwipe();
        assertEquals(List.of("cancelSpelling", "exit"), log);
    }
}
