package com.jmandel.nightstand;

import android.content.Intent;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
public class BedsideActivityTest {
    @Test public void dreamHandsOffWithoutAnimationAndExitsOnUnplug() {
        Intent launch = BedsideActivity.fromDream(RuntimeEnvironment.getApplication());
        assertEquals(BedsideActivity.class.getName(), launch.getComponent().getClassName());
        assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION, launch.getFlags());
        assertTrue(BedsideActivity.exitOnUnplug(launch));
    }

    @Test public void manualClockCanRunOnBattery() {
        assertFalse(BedsideActivity.exitOnUnplug(new Intent()));
    }
}
