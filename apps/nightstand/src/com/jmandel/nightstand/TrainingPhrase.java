package com.jmandel.nightstand;

import android.graphics.RectF;

import com.google.mlkit.vision.digitalink.recognition.Ink;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/** Aligns a known sequence of letters with strokes in writing order. Position and size are free. */
final class TrainingPhrase {
    private final List<Ink.Stroke> strokes;
    private final String letters;
    private final double[] boundary;
    private final int[] moving;
    private final Map<Long, List<Handwriting.Reading>> readings = new HashMap<>();

    TrainingPhrase(List<Ink.Stroke> strokes, String letters) {
        this.strokes = new ArrayList<>(strokes);
        this.letters = letters;
        boundary = new double[strokes.size() + 1];
        moving = new int[strokes.size() + 1];
        RectF priorBounds = null;
        for (int i = 0; i < strokes.size(); i++) {
            List<Ink.Point> points = strokes.get(i).getPoints();
            float minX = points.get(0).getX(), minY = points.get(0).getY(), maxX = minX, maxY = minY;
            for (Ink.Point p : points) {
                minX = Math.min(minX, p.getX());
                minY = Math.min(minY, p.getY());
                maxX = Math.max(maxX, p.getX());
                maxY = Math.max(maxY, p.getY());
            }
            moving[i + 1] = moving[i] + (maxX - minX + maxY - minY >= 1 ? 1 : 0);
            RectF bounds = new RectF(minX, minY, maxX, maxY);
            if (priorBounds != null) {
                List<Ink.Point> previous = strokes.get(i - 1).getPoints();
                long gap = points.get(0).getTimestamp() - previous.get(previous.size() - 1).getTimestamp();
                // Widely separated strokes often start a new letter. Use separation relative to
                // stroke size as evidence only: consecutive letters can occupy the very same spot.
                float dx = Math.max(0, Math.max(bounds.left - priorBounds.right, priorBounds.left - bounds.right));
                float dy = Math.max(0, Math.max(bounds.top - priorBounds.bottom, priorBounds.top - bounds.bottom));
                double scale = Math.max(Math.hypot(bounds.width(), bounds.height()),
                        Math.hypot(priorBounds.width(), priorBounds.height()));
                double separation = Math.hypot(dx, dy) / Math.max(1, scale);
                boundary[i] = Math.min(2.5, separation * 1.8)
                        + Math.min(1.5, Math.log1p(Math.max(0, gap) / 180.0));
            }
            priorBounds = bounds;
        }
    }

    /** First find likely pen-up boundaries. Then compare neighboring splits using letter readings. */
    CompletableFuture<List<Ink>> align(Handwriting reader,
            Map<List<Ink.Stroke>, CompletableFuture<List<Handwriting.Reading>>> cache) {
        int[] initial = split(null);
        if (initial == null) return CompletableFuture.completedFuture(List.of());
        if (letters.length() == 1 || strokes.size() == letters.length() || !reader.isReady()) {
            return CompletableFuture.completedFuture(inks(initial));
        }
        List<CompletableFuture<Void>> pending = new ArrayList<>();
        for (int k = 0; k < letters.length(); k++) {
            for (int start = low(k, initial); start <= high(k, initial); start++) {
                for (int end = low(k + 1, initial); end <= high(k + 1, initial); end++) {
                    if (end <= start || moving[end] == moving[start]) continue;
                    long key = ((long) start << 32) | end;
                    if (readings.putIfAbsent(key, List.of()) != null) continue;
                    List<Ink.Stroke> input = new ArrayList<>(strokes.subList(start, end));
                    CompletableFuture<List<Handwriting.Reading>> recognition = cache.get(input);
                    if (recognition == null) {
                        recognition = new CompletableFuture<>();
                        cache.put(input, recognition);
                        reader.read(ink(start, end), false, recognition::complete);
                    }
                    pending.add(recognition.thenAccept(results -> readings.put(key, results)));
                }
            }
        }
        return CompletableFuture.allOf(pending.toArray(new CompletableFuture<?>[0]))
                .thenApply(unused -> inks(split(initial)));
    }

    private int low(int k, int[] initial) {
        if (k == 0) return 0;
        if (k == letters.length()) return strokes.size();
        return initial == null || strokes.size() <= 12 ? k : Math.max(k, initial[k] - 2);
    }

    private int high(int k, int[] initial) {
        if (k == 0) return 0;
        int last = strokes.size() - letters.length() + k;
        if (k == letters.length() || initial == null || strokes.size() <= 12) return last;
        return Math.min(last, initial[k] + 2);
    }

    private int[] split(int[] initial) {
        int n = strokes.size(), count = letters.length();
        if (moving[n] < count) return null;
        int[][] previous = new int[count + 1][n + 1];
        double[] best = new double[n + 1];
        Arrays.fill(best, Double.POSITIVE_INFINITY);
        best[0] = 0;
        for (int k = 1; k <= count; k++) {
            double[] next = new double[n + 1];
            Arrays.fill(next, Double.POSITIVE_INFINITY);
            for (int end = low(k, initial); end <= high(k, initial); end++) {
                for (int start = low(k - 1, initial); start < end && start <= high(k - 1, initial); start++) {
                    if (moving[start] == moving[end]) continue;
                    double score = best[start] - boundary[start];
                    char label = letters.charAt(k - 1);
                    int marks = end - start - (moving[end] - moving[start]);
                    if (marks > 0 && (label == 'I' || label == 'J')) score -= 1.8;
                    if (initial != null) {
                        List<Handwriting.Reading> options = readings.get(((long) start << 32) | end);
                        double mismatch = 1.8;
                        for (Handwriting.Reading r : options) {
                            if (r.text.equals(letters.substring(k - 1, k))) mismatch = Math.min(mismatch, r.cost);
                        }
                        score += mismatch;
                    }
                    if (score < next[end]) {
                        next[end] = score;
                        previous[k][end] = start;
                    }
                }
            }
            best = next;
        }
        int[] ends = new int[count + 1];
        ends[count] = n;
        for (int k = count; k > 0; k--) ends[k-1] = previous[k][ends[k]];
        return ends;
    }

    private Ink ink(int first, int end) {
        Ink.Builder ink = Ink.builder();
        for (int j = first; j < end; j++) ink.addStroke(strokes.get(j));
        return ink.build();
    }

    private List<Ink> inks(int[] ends) {
        List<Ink> result = new ArrayList<>();
        for (int k = 0; k < letters.length(); k++) result.add(ink(ends[k], ends[k + 1]));
        return result;
    }
}
