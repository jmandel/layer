package com.jmandel.nightstand;

import org.json.JSONObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class AutoStartShowSettingTest {
    private static JSONObject proposal(String field) throws Exception {
        return new JSONObject("{\"kind\":\"nightstand-policy\"," + field + "}");
    }

    @Test public void aPodcastAlreadyChosenIsTheAutoStartShow() throws Exception {
        assertEquals("My Show", new Settings(new JSONObject("{\"podcast\": \"My Show\"}")).podcast());
    }

    @Test public void anEmptyShowMeansLastPlayed() throws Exception {
        Settings settings = new Settings((JSONObject) null);
        List<String> errors = new ArrayList<>();
        JSONObject proposed = settings.parse(proposal("\"podcast\":\"\""), errors);
        assertNotNull(errors.toString(), proposed);
        assertEquals(List.of("Auto-start show: Spilled Milk → last played"), settings.changes(proposed));
        settings.replace(proposed);
        assertEquals("", settings.podcast());
        assertEquals("", new Settings(new JSONObject(settings.toJson())).podcast());
    }

    @Test public void otherTextStillCannotBeEmpty() throws Exception {
        List<String> errors = new ArrayList<>();
        assertNull(new Settings((JSONObject) null).parse(proposal("\"headphones\":\"\""), errors));
        assertEquals(1, errors.size());
    }

    @Test public void cuesAndSimulationAreOnByDefault() {
        Settings settings = new Settings((JSONObject) null);
        assertTrue(settings.soundCues());
        assertTrue(settings.simulate());
    }
}
