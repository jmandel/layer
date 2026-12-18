package dev.mandel.antennapod.adcut;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.Test;

public class EditMapTest {
    private static final long S = 1_000_000L;

    @Test
    public void emptyMapIsIdentity() {
        EditMap m = EditMap.EMPTY;
        assertTrue(m.isEmpty());
        assertEquals(0, m.origToVirtualUs(0));
        assertEquals(123 * S, m.origToVirtualUs(123 * S));
        assertEquals(123 * S, m.virtualToOrigUs(123 * S));
        assertEquals(600 * S, m.virtualDurationUs(600 * S));
        assertNull(m.spanContainingUs(50 * S));
        assertNull(m.nextActiveSpanAfterUs(0));
    }

    @Test
    public void bijectionAcrossPreMidAndPostRoll() {
        // Pre-roll [0, 30s), mid-roll [330s, 390s), post-roll [990s, 1020s) on a 1020s file.
        // Virtual programme duration = 900s (300s + 600s).
        EditMap m = EditMap.of(Arrays.asList(
                new EditMap.Span(0, 30 * S, "r1", false),
                new EditMap.Span(330 * S, 390 * S, "r1", false),
                new EditMap.Span(990 * S, 1020 * S, "r1", false)
        ));
        assertEquals(120 * S, m.totalCutUs());
        assertEquals(900 * S, m.virtualDurationUs(1020 * S));

        // Pre-roll collapses to virtual 0, and virtual 0 jumps past pre-roll to 30s
        assertEquals(0, m.origToVirtualUs(0));
        assertEquals(0, m.origToVirtualUs(15 * S));
        assertEquals(0, m.origToVirtualUs(30 * S));
        assertEquals(30 * S, m.virtualToOrigUs(0));

        // First programme segment [30s, 330s) <-> virtual [0, 300s)
        assertEquals(100 * S, m.origToVirtualUs(130 * S));
        assertEquals(130 * S, m.virtualToOrigUs(100 * S));

        // Mid-roll [330s, 390s) collapses to virtual 300s; virtual 300s maps to 390s
        assertEquals(300 * S, m.origToVirtualUs(330 * S));
        assertEquals(300 * S, m.origToVirtualUs(360 * S));
        assertEquals(300 * S, m.origToVirtualUs(390 * S));
        assertEquals(390 * S, m.virtualToOrigUs(300 * S));

        // Second programme segment [390s, 990s) <-> virtual [300s, 900s)
        assertEquals(500 * S, m.origToVirtualUs(590 * S));
        assertEquals(590 * S, m.virtualToOrigUs(500 * S));

        // Post-roll collapses to 900s
        assertEquals(900 * S, m.origToVirtualUs(990 * S));
        assertEquals(900 * S, m.origToVirtualUs(1010 * S));
        assertEquals(900 * S, m.origToVirtualUs(1020 * S));

        // Bijection invariant: origToVirtual(virtualToOrig(v)) == v for all v in [0, 900s)
        for (long v = 0; v < 900 * S; v += 7 * S) {
            long o = m.virtualToOrigUs(v);
            assertNull("virtualToOrig must never land inside an active span", m.spanContainingUs(o));
            assertEquals(v, m.origToVirtualUs(o));
        }
    }

    @Test
    public void normalizesOverlappingAndAdjacentSpans() {
        EditMap m = EditMap.of(Arrays.asList(
                new EditMap.Span(50 * S, 80 * S, "a", false),
                new EditMap.Span(10 * S, 30 * S, "a", true),
                new EditMap.Span(30 * S, 55 * S, "b", false)
        ));
        assertEquals(1, m.activeSpans.size());
        assertEquals(10 * S, m.activeSpans.get(0).startUs);
        assertEquals(80 * S, m.activeSpans.get(0).endUs);
    }

    @Test
    public void spanQueriesAndBypassPreservation() {
        EditMap.Span pre = new EditMap.Span(0, 30 * S, "r1", true);
        EditMap.Span mid = new EditMap.Span(200 * S, 260 * S, "r1", true);
        EditMap m = EditMap.of(Arrays.asList(pre, mid), Collections.emptyList(), false);

        assertEquals(pre, m.spanContainingUs(10 * S));
        assertNull(m.spanContainingUs(30 * S));
        assertEquals(mid, m.nextActiveSpanAfterUs(30 * S));
        assertEquals(mid, m.nextActiveSpanAfterUs(200 * S));
        assertNull(m.nextActiveSpanAfterUs(201 * S));

        // Bypass mid-roll (Undo)
        EditMap undone = m.withBypassed(mid);
        assertEquals(1, undone.activeSpans.size());
        assertEquals(pre, undone.activeSpans.get(0));
        assertNull(undone.spanContainingUs(220 * S));
        assertNotNull(undone.anySpanContainingUs(220 * S));
        assertEquals(190 * S, undone.origToVirtualUs(220 * S));

        // Updating detected spans (e.g. final verdict refining boundary slightly) preserves bypass
        EditMap finalized = undone.withDetectedSpans(Arrays.asList(
                new EditMap.Span(0, 30 * S, "r1", false),
                new EditMap.Span(199 * S, 261 * S, "r1", false)
        ), true);
        assertTrue(finalized.isFinal);
        assertEquals(1, finalized.activeSpans.size());
        assertEquals(30 * S, finalized.totalCutUs());
    }

    @Test
    public void jsonRoundTrip() {
        EditMap original = EditMap.of(
                Arrays.asList(
                        new EditMap.Span(0, 30 * S, "reservoir-free runs", false),
                        new EditMap.Span(300 * S, 360 * S, "header \"fingerprint\"", true)),
                Collections.singletonList(new EditMap.Span(300 * S, 360 * S, null, false)),
                false);
        String json = original.toJson();
        EditMap parsed = EditMap.fromJson(json);
        assertEquals(original, parsed);
        assertFalse(parsed.isFinal);
        assertEquals(1, parsed.activeSpans.size());
        assertEquals(2, parsed.allSpans.size());
        assertEquals(1, parsed.bypassedSpans.size());
        assertEquals(EditMap.EMPTY.withDetectedSpans(Collections.emptyList(), true),
                EditMap.fromJson(EditMap.of(Collections.emptyList()).toJson()));
    }
}
