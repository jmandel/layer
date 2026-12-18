package de.danoeh.antennapod.net.download.service.episode;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

import de.danoeh.antennapod.net.download.service.R;
import dev.mandel.antennapod.adcut.AdRemover;
import dev.mandel.antennapod.adcut.InsertedAudio;

/**
 * Layer fork: removes audio a podcast host spliced into a downloaded MP3
 * (dynamic ad insertion), see the adcut module and LAYER.md. Returns a line for
 * the download log, or null when there was nothing to report. The feed's duration
 * (0 if unknown) confirms or vetoes a cut.
 */
final class InsertedAudioStep {
    private static final String TAG = "InsertedAudio";

    private InsertedAudioStep() {
    }

    static String run(Context context, File file, int feedDurationMs) {
        try {
            long t0 = System.currentTimeMillis();
            InsertedAudio.Rules rules = new InsertedAudio.Rules();
            rules.expectedSeconds = Math.max(0, feedDurationMs) / 1000.0;
            AdRemover.Result result = AdRemover.process(file, rules);
            InsertedAudio.Plan plan = result.plan;
            Log.i(TAG, "download: " + file.getName() + ": " + plan + " (" + (System.currentTimeMillis() - t0) + " ms)");
            if (result.changed) {
                List<String> spans = new ArrayList<>();
                for (InsertedAudio.Span span : plan.cut) {
                    spans.add(span.toString());
                }
                return context.getString(R.string.inserted_audio_removed, plan.cut.size(),
                        Math.round(plan.cutSeconds()), String.join(", ", spans));
            }
            if (plan.refused != null && !plan.candidates.isEmpty()) {
                return context.getString(R.string.inserted_audio_kept, plan.refused);
            }
        } catch (Exception e) {
            Log.e(TAG, "Removing inserted audio failed for " + file, e);
        }
        return null;
    }
}
