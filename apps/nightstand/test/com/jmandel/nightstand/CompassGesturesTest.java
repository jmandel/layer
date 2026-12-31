package com.jmandel.nightstand;

import org.junit.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;

public class CompassGesturesTest {
    /** Not 1, so that a threshold in pixels instead of dp would show. */
    private static final float DENSITY = 2;
    private static final int WIDTH = 2000;
    private static final float X = 500, Y = 400;   // dp

    private final List<String> log = new ArrayList<>();
    private final Map<Runnable, Long> timers = new HashMap<>();
    private long now = 1000;

    private final CompassGestures gestures = new CompassGestures(DENSITY, new CompassGestures.Timer() {
        @Override public void start(Runnable what, long delayMs) { timers.put(what, now + delayMs); }
        @Override public void stop(Runnable what) { timers.remove(what); }
    }, new CompassGestures.Actions() {
        @Override public void taps(int count) {
            log.add("taps " + count);
            if (cancelOnTaps) gestures().cancel();
        }
        @Override public void volume(int steps) { log.add("volume " + steps); }
        @Override public void flick(int direction) { log.add("flick " + direction); }
        @Override public void held() { log.add("held"); }
        @Override public void back() { log.add("back"); }
    });
    private boolean cancelOnTaps;

    private CompassGestures gestures() { return gestures; }

    private void pass(long ms) {
        long end = now + ms;
        while (true) {
            Runnable next = null;
            for (Runnable r : timers.keySet()) {
                if (timers.get(r) <= end && (next == null || timers.get(r) < timers.get(next))) next = r;
            }
            if (next == null) break;
            now = timers.remove(next);
            next.run();
        }
        now = end;
    }

    private void down(float x, float y) { gestures.down(x * DENSITY, y * DENSITY, now, WIDTH); }
    private void move(float x, float y) { gestures.move(x * DENSITY, y * DENSITY, now); }
    private void up(float x, float y) { gestures.up(x * DENSITY, y * DENSITY, now); }

    private void tap() {
        down(X, Y);
        pass(80);
        up(X, Y);
        pass(100);
    }

    private void drag(float dx, float dy) { dragFrom(X, Y, dx, dy); }

    private void dragFrom(float x, float y, float dx, float dy) {
        down(x, y);
        for (int i = 1; i <= 20; i++) {
            pass(10);
            move(x + dx * i / 20, y + dy * i / 20);
        }
        up(x + dx, y + dy);
    }

    private void expect(String... actions) {
        pass(2000);
        assertEquals(List.of(actions), log);
    }

    @Test public void countsTaps() {
        tap();
        expect("taps 1");
        log.clear();
        tap();
        tap();
        expect("taps 2");
        log.clear();
        tap();
        tap();
        tap();
        expect("taps 3");
    }

    @Test public void aTapMayRollFortyDpAndLastJustUnderTheHold() {
        down(X, Y);
        pass(300);
        move(X + 27, Y + 27);
        pass(349);
        up(X, Y - 39);
        expect("taps 1");
    }

    @Test public void aStillFingerHoldsOnceEvenWobbling() {
        down(X, Y);
        pass(300);
        move(X - 25, Y + 25);
        pass(349);
        assertEquals(List.of(), log);
        pass(1);
        assertEquals(List.of("held"), log);
        // The rest of that touch means nothing.
        move(X + 200, Y);
        up(X + 200, Y);
        expect("held");
    }

    @Test public void aLiftThatArrivesBeforeTheTimerIsStillAHold() {
        down(X, Y);
        gestures.up(X * DENSITY, Y * DENSITY, now + 650);
        expect("held");
    }

    @Test public void volumeNeedsNoHoldAndCountsFromTheThreshold() {
        drag(0, -(CompassGestures.STILL_DP + 2.5f * CompassGestures.VOLUME_STEP_DP));
        expect("volume 0", "volume 1", "volume 1");
        log.clear();
        drag(0, CompassGestures.STILL_DP + 1.5f * CompassGestures.VOLUME_STEP_DP);
        expect("volume 0", "volume -1");
    }

    @Test public void oneBigMoveCountsTheSameAsManySmallOnes() {
        down(X, Y);
        pass(16);
        move(X, Y - CompassGestures.STILL_DP - 2.5f * CompassGestures.VOLUME_STEP_DP);
        assertEquals(List.of("volume 0", "volume 2"), log);
    }

    @Test public void turningBackPastTheCapWorksOnTheNextStep() {
        down(X, Y);
        pass(16);
        move(X, Y - 300);
        log.clear();
        move(X, Y - 300 + CompassGestures.VOLUME_STEP_DP + 1);
        assertEquals(1, log.size());
        assertEquals(true, log.get(0).startsWith("volume -"));
    }

    @Test public void aVolumeDragStaysOneHoweverItEnds() {
        down(X, Y);
        pass(20);
        move(X, Y + 45);
        pass(2000);
        move(X + 300, Y + 45);
        up(X + 300, Y + 45);
        expect("volume 0");
    }

    @Test public void flicksNeedSixtyFourDp() {
        drag(66, 10);
        expect("flick 1");
        log.clear();
        drag(-66, -10);
        expect("flick -1");
        log.clear();
        drag(60, 0);
        expect();
    }

    @Test public void aSidewaysDragThatDriftsIsNeverVolume() {
        down(X, Y);
        pass(20);
        move(X + 70, Y);
        pass(20);
        move(X + 70, Y + 150);
        up(X + 70, Y + 150);
        expect();
    }

    @Test public void aDiagonalDoesNothing() {
        drag(100, 95);
        expect();
    }

    @Test public void swipingInFromEitherEdgeIsBack() {
        dragFrom(5, Y, 80, 5);
        expect("back");
        log.clear();
        dragFrom(WIDTH / DENSITY - 5, Y, -80, 5);
        expect("back");
    }

    @Test public void outwardOrInnerFlicksAreNotBack() {
        dragFrom(100, Y, -95, 0);
        expect("flick -1");
        log.clear();
        dragFrom(25, Y, 80, 0);
        expect("flick 1");
    }

    @Test public void aTapBeforeADragStillCounts() {
        tap();
        drag(0, -50);
        expect("taps 1", "volume 0");
    }

    @Test public void aTapThatLeavesTheShelfTakesTheRestOfTheTouchWithIt() {
        cancelOnTaps = true;
        tap();
        drag(100, 0);
        expect("taps 1");
    }

    @Test public void aTapBeforeAHoldIsDropped() {
        tap();
        down(X, Y);
        expect("held");
    }

    @Test public void aSecondFingerEndsEverything() {
        tap();
        down(X, Y);
        pass(50);
        gestures.cancel();
        move(X + 200, Y);
        up(X + 200, Y);
        expect();
    }
}
