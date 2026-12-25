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
    }

    private static final String MARK = "dev.mandel.layer.helm.paste";

    private static boolean simple(ClipData clip) {
        if (clip == null || clip.getItemCount() != 1) return false;
        ClipData.Item item = clip.getItemAt(0);
        return item.getText() != null && item.getIntent() == null && item.getUri() == null;
    }

    private static String mismatch(ClipData clip, String mark, String text, String html) {
        if (clip == null) return "null clip";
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
            String why = mismatch(port.read(), mark, text, html);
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
