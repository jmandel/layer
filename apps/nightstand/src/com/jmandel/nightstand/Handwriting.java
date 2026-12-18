package com.jmandel.nightstand;

import android.content.Context;
import android.util.Log;

import com.google.android.gms.tasks.Task;
import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.common.model.DownloadConditions;
import com.google.mlkit.common.model.RemoteModelManager;
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognition;
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognitionModel;
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognitionModelIdentifier;
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognizer;
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognizerOptions;
import com.google.mlkit.vision.digitalink.recognition.Ink;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Set;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Combines the general English recognizer with examples of this user's individual letters. */
final class Handwriting {
    static final int PEN_UP_MS = 450;
    static final int MAX_SEQUENCES = 16;

    static final class Reading {
        final String text;
        final double cost;  // relative ranking penalty, not a probability
        Reading(String text, double cost) { this.text = text; this.cost = cost; }
    }

    private final DigitalInkRecognitionModel model = DigitalInkRecognitionModel.builder(
            DigitalInkRecognitionModelIdentifier.EN_US).build();
    private final DigitalInkRecognizer recognizer = DigitalInkRecognition.getClient(
            DigitalInkRecognizerOptions.builder(model).build());
    private final LetterSamples samples;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private Task<Void> ready = prepare();
    private boolean closed;

    Handwriting(Context context) { samples = new LetterSamples(context); }

    private Task<Void> prepare() {
        RemoteModelManager manager = RemoteModelManager.getInstance();
        return manager.isModelDownloaded(model).onSuccessTask(downloaded -> downloaded
                ? Tasks.forResult(null) : manager.download(model, new DownloadConditions.Builder().build()));
    }

    boolean isReady() { return ready.isSuccessful(); }

    void read(Ink ink, boolean allowSequence, Consumer<List<Reading>> result) {
        read(ink, allowSequence, 3, 4, result);
    }

    void readForTest(Ink ink, Consumer<List<Reading>> result) {
        read(ink, true, MAX_SEQUENCES, MAX_SEQUENCES, result);
    }

    private void read(Ink ink, boolean allowSequence, int generalLimit, int combinedLimit,
            Consumer<List<Reading>> result) {
        var trained = Tasks.call(worker, () -> samples.recognize(ink, allowSequence));
        if (ready.isComplete() && !ready.isSuccessful()) ready = prepare();
        var general = ready.onSuccessTask(unused -> closed ? Tasks.forCanceled() : recognizer.recognize(ink));
        Tasks.whenAllComplete(trained, general).addOnCompleteListener(unused -> {
            if (closed) return;
            List<Reading> readings = new ArrayList<>();
            if (trained.isSuccessful()) readings.addAll(trained.getResult());
            if (general.isSuccessful()) {
                double base = readings.isEmpty() ? 0 : 0.30;
                Set<String> seen = new HashSet<>();
                for (var guess : general.getResult().getCandidates()) {
                    String text = PodcastMatch.normalize(guess.getText());
                    if (text.isEmpty() || !seen.add(text)) continue;
                    readings.add(new Reading(text, base + (seen.size() - 1) * 0.38));
                    if (seen.size() == generalLimit) break;
                }
            } else {
                Log.w(Podcasts.TAG, "General handwriting model unavailable", general.getException());
            }
            result.accept(best(readings, combinedLimit));
        });
    }

    static boolean hasCloseAlternative(List<Reading> readings) {
        return readings.size() > 1 && readings.get(1).cost - readings.get(0).cost < 0.55;
    }

    /** Normalize the ranking costs over the displayed candidates. Assign rounding remainders
     * in rank order on ties so the displayed shares add up to exactly 100.0%. */
    static int[] shareTenths(List<Reading> ranked) {
        int[] tenths = new int[ranked.size()];
        if (ranked.isEmpty()) return tenths;
        double[] weights = new double[ranked.size()];
        double total = 0;
        for (int i = 0; i < weights.length; i++) {
            weights[i] = Math.exp(ranked.get(0).cost - ranked.get(i).cost);
            total += weights[i];
        }
        double[] remainders = new double[weights.length];
        int left = 1000;
        for (int i = 0; i < weights.length; i++) {
            double exact = 1000 * weights[i] / total;
            tenths[i] = (int) exact;
            remainders[i] = exact - tenths[i];
            left -= tenths[i];
        }
        while (left-- > 0) {
            int largest = 0;
            for (int i = 1; i < remainders.length; i++) {
                if (remainders[i] > remainders[largest]) largest = i;
            }
            tenths[largest]++;
            remainders[largest] = -1;
        }
        return tenths;
    }

    static List<Reading> best(List<Reading> input, int limit) {
        input.sort(Comparator.comparingDouble(r -> r.cost));
        Map<String, Reading> distinct = new LinkedHashMap<>();
        for (Reading reading : input) {
            distinct.putIfAbsent(reading.text, reading);
            if (distinct.size() == limit) break;
        }
        return new ArrayList<>(distinct.values());
    }

    void close() {
        closed = true;
        worker.shutdownNow();
        recognizer.close();
    }
}
