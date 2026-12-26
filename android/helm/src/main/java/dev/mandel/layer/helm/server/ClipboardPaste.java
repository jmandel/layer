package dev.mandel.layer.helm.server;

import android.content.ClipData;
import android.os.PersistableBundle;
import java.util.UUID;

/** Shell-side only. Neither the snapshot nor an exception involving it crosses Binder to Helm. */
final class ClipboardPaste {
    interface Port {
        ClipData read() throws Exception;
        void write(ClipData clip) throws Exception;
        void clear() throws Exception;
        boolean paste() throws Exception;
        void waitForReader();
        default void pauseForVerify() {}
    }

    private static final String MARK = "dev.mandel.layer.helm.paste";
    private static final int VERIFY_READS = 3;

    private static boolean simple(ClipData clip) {
        if (clip == null || clip.getItemCount() != 1) return false;
        ClipData.Item item = clip.getItemAt(0);
        return item.getText() != null && item.getIntent() == null && item.getUri() == null;
    }

    private static String mismatch(ClipData clip, String mark, String text, String html) {
        if (clip == null) return "null clip, Android may block readback while locked or unfocused. "
                + "No paste attempted. Try ui.setText or ui.keys for ASCII";
        if (clip.getItemCount() != 1) return "itemCount=" + clip.getItemCount();
        ClipData.Item item = clip.getItemAt(0);
        if (item.getText() == null || item.getIntent() != null || item.getUri() != null) return "non-text clip";
        PersistableBundle extras = clip.getDescription().getExtras();
        if (extras == null || !mark.equals(extras.getString(MARK))) return "marker lost";
        if (!text.contentEquals(item.getText())) return "text mismatch";
        if (!java.util.Objects.equals(html, item.getHtmlText())) return "html mismatch";
        return null;
    }

    private static boolean ours(ClipData clip, String mark, String text, String html) {
        return mismatch(clip, mark, text, html) == null;
    }

    private static boolean samePrior(ClipData seen, ClipData prior) {
        if (seen == null || prior == null || seen.getItemCount() != 1 || prior.getItemCount() != 1) return false;
        ClipData.Item a = seen.getItemAt(0);
        ClipData.Item b = prior.getItemAt(0);
        return java.util.Objects.equals(a.getText(), b.getText())
                && java.util.Objects.equals(a.getHtmlText(), b.getHtmlText())
                && java.util.Objects.equals(seen.getDescription().getLabel(), prior.getDescription().getLabel());
    }

    static synchronized String run(Port port, String text, String html) {
        ClipData prior = null;
        try {
            ClipData clip = port.read();
            if (simple(clip)) prior = clip;
        } catch (Exception ignored) {}
        String mark = UUID.randomUUID().toString();
        try {
            ClipData temp = html == null ? ClipData.newPlainText("helm", text) : ClipData.newHtmlText("helm", text, html);
            PersistableBundle extras = new PersistableBundle();
            extras.putString(MARK, mark);
            temp.getDescription().setExtras(extras);
            port.write(temp);
            String why = null;
            for (int attempt = 0; attempt < VERIFY_READS; attempt++) {
                ClipData seen = port.read();
                why = mismatch(seen, mark, text, html);
                if (why == null) break;
                // Only retry a transient null or stale prior clip; never retry or overwrite a foreign clip.
                if (attempt + 1 < VERIFY_READS && (seen == null || samePrior(seen, prior))) {
                    port.pauseForVerify();
                    continue;
                }
                break;
            }
            if (why != null) return "error: couldn't confirm the temporary clip (" + why + ")";
            if (!port.paste()) return "error: the field didn't take paste";
            port.waitForReader();
            return "ok";
        } catch (Exception ignored) {
            return "error: paste unavailable";
        } finally {
            // Android has no atomic compare-and-set. Recheck immediately before restoring.
            try {
                if (ours(port.read(), mark, text, html)) {
                    if (prior == null) port.clear();
                    else port.write(prior);
                }
            } catch (Exception ignored) {}
        }
    }
}
