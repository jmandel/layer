package com.jmandel.nightstand;

import org.json.JSONObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class SkipBehaviorTest {

    @Test
    public void defaultSkipBackIsShorterThanForward() {
        Settings settings = new Settings((JSONObject) null);
        assertEquals(30, settings.skipSeconds());
        assertEquals(10, settings.skipBackSeconds());
        assertTrue(settings.skipBackSeconds() < settings.skipSeconds());
    }

    @Test
    public void existingPolicyWithoutSkipBackGetsDefault() throws Exception {
        Settings settings = new Settings(new JSONObject("{\"skipSeconds\": 45}"));
        assertEquals(45, settings.skipSeconds());
        assertEquals(10, settings.skipBackSeconds());
    }

    @Test
    public void parseAcceptsValidSkipBackAndRejectsOutOfRange() throws Exception {
        Settings settings = new Settings((JSONObject) null);

        List<String> errors = new ArrayList<>();
        JSONObject proposed = settings.parse(
                new JSONObject("{\"kind\":\"nightstand-policy\",\"skipSeconds\":45,\"skipBackSeconds\":15}"),
                errors);
        assertNotNull(proposed);
        assertTrue(errors.isEmpty());
        assertEquals(45, proposed.getInt("skipSeconds"));
        assertEquals(15, proposed.getInt("skipBackSeconds"));

        List<String> changes = settings.changes(proposed);
        assertTrue(changes.contains("Double-tap skips forward: 30 → 45"));
        assertTrue(changes.contains("Triple-tap skips back: 10 → 15"));

        for (String bad : new String[]{"0", "4", "61", "10.5", "\"10\""}) {
            List<String> badErrors = new ArrayList<>();
            JSONObject rejected = settings.parse(
                    new JSONObject("{\"kind\":\"nightstand-policy\",\"skipBackSeconds\":" + bad + "}"),
                    badErrors);
            assertNull("expected rejection for skipBackSeconds=" + bad, rejected);
            assertEquals(1, badErrors.size());
            assertTrue(badErrors.get(0).contains("\"skipBackSeconds\""));
        }
    }

    @Test
    public void roundTripAndPromptIncludeSkipBackSeconds() throws Exception {
        Settings settings = new Settings((JSONObject) null);
        settings.set("skipBackSeconds", 15);
        JSONObject exported = new JSONObject(settings.toJson());
        assertEquals(30, exported.getInt("skipSeconds"));
        assertEquals(15, exported.getInt("skipBackSeconds"));

        String prompt = PolicyTransfer.prompt(settings);
        assertTrue(prompt.contains("\"skipSeconds\""));
        assertTrue(prompt.contains("\"skipBackSeconds\""));
    }

    @Test
    public void skipDeltaMsUsesForwardForDoubleTapAndShorterBackForTripleTap() {
        Settings settings = new Settings((JSONObject) null);
        long forward = NightSession.skipDeltaMs(2, settings.skipSeconds(), settings.skipBackSeconds());
        long back = NightSession.skipDeltaMs(3, settings.skipSeconds(), settings.skipBackSeconds());
        long quadTapBack = NightSession.skipDeltaMs(4, settings.skipSeconds(), settings.skipBackSeconds());

        assertEquals(30_000L, forward);
        assertEquals(-10_000L, back);
        assertEquals(-10_000L, quadTapBack);
        assertEquals(0L, NightSession.skipDeltaMs(1, settings.skipSeconds(), settings.skipBackSeconds()));
        assertEquals(0L, NightSession.skipDeltaMs(0, settings.skipSeconds(), settings.skipBackSeconds()));

        // Overshoot-correction ergonomics: forward + one back lands ahead of start, not oscillating.
        assertEquals(20_000L, forward + back);
        assertEquals(10_000L, forward + 2 * back);
    }
}
