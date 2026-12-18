package com.jmandel.nightstand;

import android.content.Context;
import android.content.SharedPreferences;

import com.google.mlkit.vision.digitalink.recognition.Ink;
import com.google.mlkit.vision.digitalink.common.Point;
import com.google.mlkit.vision.digitalink.common.Stroke;

import org.json.JSONArray;
import org.json.JSONException;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.HashMap;
import java.util.Map;

/** Local labeled examples of letter shapes, independent of the podcast library. */
final class LetterSamples {
    private static final int POINTS = 32, MAX_PER_LETTER = 12;
    private final SharedPreferences prefs;

    LetterSamples(Context ctx) {
        prefs = ctx.getSharedPreferences("handwriting-letters", Context.MODE_PRIVATE);
    }

    int count(String letter) { return examples(letter).length(); }

    private JSONArray examples(String letter) {
        try { return new JSONArray(prefs.getString(letter, "[]")); }
        catch (JSONException e) { return new JSONArray(); }
    }

    /** Commit all letters from a reviewed phrase together, including repeats such as the two O's in BOOK. */
    boolean save(String word, List<Ink> inks) {
        if (word.isEmpty() || inks.size() != word.length()) return false;
        Map<String, JSONArray> changed = new HashMap<>();
        for (int i = 0; i < inks.size(); i++) {
            float[] shape = shape(inks.get(i).getStrokes());
            if (shape == null) return false;
            String letter = word.substring(i, i + 1);
            JSONArray data = changed.computeIfAbsent(letter, this::examples);
            JSONArray points = new JSONArray();
            for (float value : shape) points.put(Math.round(value * 1000));
            if (data.length() >= MAX_PER_LETTER) data.remove(0);
            data.put(points);
        }
        SharedPreferences.Editor edit = prefs.edit();
        changed.forEach((letter, data) -> edit.putString(letter, data.toString()));
        edit.apply();
        return true;
    }

    void undo(String letter) {
        JSONArray data = examples(letter);
        if (data.length() > 0) data.remove(data.length() - 1);
        prefs.edit().putString(letter, data.toString()).apply();
    }

    private Map<String, ?> loaded = Collections.emptyMap();
    private final Map<String, List<float[]>> templates = new HashMap<>();

    /** Called on the recognizer's worker thread. Decode saved points once per change. */
    private void loadTemplates() {
        Map<String, ?> stored = prefs.getAll();
        if (stored.equals(loaded)) return;
        loaded = stored;
        templates.clear();
        for (String letter : stored.keySet()) {
            JSONArray examples = examples(letter);
            List<float[]> shapes = new ArrayList<>();
            for (int i = 0; i < examples.length(); i++) {
                JSONArray points = examples.optJSONArray(i);
                if (points == null || points.length() != POINTS * 2) continue;
                float[] shape = new float[points.length()];
                for (int j = 0; j < shape.length; j++) shape[j] = points.optInt(j) / 1000f;
                shapes.add(shape);
            }
            if (!shapes.isEmpty()) templates.put(letter, shapes);
        }
    }

    List<Handwriting.Reading> recognize(Ink ink, boolean allowSequence) {
        loadTemplates();
        if (templates.isEmpty()) return List.of();
        List<? extends Stroke> strokes = ink.getStrokes();
        List<Handwriting.Reading> whole = matchShape(strokes);
        if (!allowSequence || strokes.size() < 2) return whole;

        // On the clock, one burst can contain multiple letters written over each other.
        // Try contiguous groups of strokes against the user's examples in drawing order.
        List<List<Handwriting.Reading>> prefixes = new ArrayList<>();
        prefixes.add(List.of(new Handwriting.Reading("", 0)));
        for (int end = 1; end <= strokes.size(); end++) {
            List<Handwriting.Reading> extended = new ArrayList<>();
            for (int start = Math.max(0, end - 6); start < end; start++) {
                if (prefixes.get(start).isEmpty() || (start == 0 && end == strokes.size())) continue;
                for (Handwriting.Reading letter : matchShape(strokes.subList(start, end))) {
                    for (Handwriting.Reading prefix : prefixes.get(start)) {
                        extended.add(new Handwriting.Reading(prefix.text + letter.text, prefix.cost + letter.cost + 0.08));
                    }
                }
            }
            prefixes.add(Handwriting.best(extended, 6));
        }
        for (Handwriting.Reading phrase : prefixes.get(strokes.size())) {
            whole.add(new Handwriting.Reading(phrase.text, phrase.cost / phrase.text.length()));
        }
        return whole;
    }

    private List<Handwriting.Reading> matchShape(List<? extends Stroke> strokes) {
        List<Handwriting.Reading> readings = new ArrayList<>();
        float[] shape = shape(strokes);
        if (shape == null) return readings;
        for (Map.Entry<String, List<float[]>> letter : templates.entrySet()) {
            double best = Double.POSITIVE_INFINITY;
            for (float[] other : letter.getValue()) {
                best = Math.min(best, Math.max(distance(shape, other), distance(other, shape)));
            }
            if (best < 0.095) readings.add(new Handwriting.Reading(letter.getKey(), best * 7));
        }
        return readings;
    }

    /** RMS nearest-point distance. Compare both ways so extra/missing strokes count. */
    private static double distance(float[] from, float[] to) {
        double total = 0;
        for (int i = 0; i < from.length; i += 2) {
            double best = Double.POSITIVE_INFINITY;
            for (int j = 0; j < to.length; j += 2) {
                double dx = from[i] - to[j], dy = from[i+1] - to[j+1];
                best = Math.min(best, dx*dx + dy*dy);
            }
            total += best;
        }
        return Math.sqrt(total / POINTS);
    }

    /** Equally spaced points along the pen strokes, normalized for position and size. */
    private static float[] shape(List<? extends Stroke> strokes) {
        double[] lengths = new double[strokes.size()];
        double total = 0;
        float minX = Float.POSITIVE_INFINITY, minY = Float.POSITIVE_INFINITY;
        float maxX = Float.NEGATIVE_INFINITY, maxY = Float.NEGATIVE_INFINITY;
        for (int i = 0; i < strokes.size(); i++) {
            Point previous = null;
            for (Point p : strokes.get(i).getPointsInGlobalCoordinates()) {
                if (previous != null) lengths[i] += Math.hypot(p.getX() - previous.getX(), p.getY() - previous.getY());
                minX = Math.min(minX, p.getX());
                minY = Math.min(minY, p.getY());
                maxX = Math.max(maxX, p.getX());
                maxY = Math.max(maxY, p.getY());
                previous = p;
            }
            total += lengths[i];
        }
        if (total < 1) return null;
        float scale = Math.max(maxX - minX, maxY - minY);
        float centerX = (minX + maxX) / 2, centerY = (minY + maxY) / 2;
        float[] shape = new float[POINTS * 2];
        // Reserve a point per stroke, even for a stationary dot. Distribute the rest by arc length.
        int reserved = strokes.size() <= POINTS ? 1 : 0;
        int remaining = POINTS - reserved * strokes.size();
        double cumulative = 0;
        int written = 0;
        for (int i = 0; i < strokes.size(); i++) {
            List<? extends Point> path = strokes.get(i).getPointsInGlobalCoordinates();
            cumulative += lengths[i];
            int until = (i + 1) * reserved + (int) Math.round(remaining * cumulative / total);
            int count = until - written;
            double walked = 0;
            int segment = 0;
            for (int j = 0; j < count; j++) {
                double target = lengths[i] * (count == 1 ? 0.5 : (double) j / (count - 1));
                Point a = path.get(segment), b = a;
                double length = 0;
                while (segment + 1 < path.size()) {
                    a = path.get(segment);
                    b = path.get(segment + 1);
                    length = Math.hypot(b.getX() - a.getX(), b.getY() - a.getY());
                    if (walked + length >= target || segment == path.size() - 2) break;
                    walked += length;
                    segment++;
                }
                float t = length == 0 ? 0 : (float) ((target - walked) / length);
                shape[2 * written] = (a.getX() + t * (b.getX() - a.getX()) - centerX) / scale;
                shape[2 * written + 1] = (a.getY() + t * (b.getY() - a.getY()) - centerY) / scale;
                written++;
            }
        }
        return shape;
    }
}
