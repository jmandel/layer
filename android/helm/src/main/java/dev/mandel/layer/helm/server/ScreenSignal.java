package dev.mandel.layer.helm.server;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/** Pure timing and text limits, independent of interactive element references. */
final class ScreenSignal {
    private long first = -1;
    long due;
    long dirty(long now) {
        if (first < 0) first = now;
        return due = Math.min(now + 400, first + 1500);
    }
    void delivered() { first = -1; due = 0; }

    static boolean window(int display, int actual, String app, CharSequence pkg, String helm) {
        return display == actual && app != null && !app.equals(helm) && app.equals(String.valueOf(pkg));
    }

    static boolean readable(boolean password, CharSequence pkg, String helm) {
        return !password && !helm.equals(String.valueOf(pkg));
    }

    static final class Text {
        private final List<String> lines = new ArrayList<>();
        private int visited, bytes;
        boolean truncated;
        private boolean full;
        private String nodeLast;

        boolean visit() {
            if (++visited > 2000 || lines.size() >= 256) { truncated = true; full = true; }
            return !full;
        }

        void startNode() { nodeLast = null; }

        void add(CharSequence raw) {
            if (raw == null || full) return;
            int n = Math.min(raw.length(), 4096);
            String line = raw.subSequence(0, n).toString().replaceAll("[\\s\\p{Z}]+", " ").trim();
            if (n < raw.length() || line.length() > 512) truncated = true;
            if (line.length() > 512) line = line.substring(0, 512);
            if (!line.isEmpty() && Character.isHighSurrogate(line.charAt(line.length()-1)))
                line = line.substring(0, line.length()-1);
            if (line.isEmpty() || line.equals(nodeLast)) return;
            nodeLast = line;
            bytes += line.getBytes(StandardCharsets.UTF_8).length + 1;
            if (bytes > 24576 || lines.size() >= 256) { truncated = true; full = true; }
            else lines.add(line);
        }

        String encode(String app) throws Exception {
            while (true) {
                String json = new JSONObject().put("app", app).put("lines", new JSONArray(lines))
                    .put("text", String.join("\n", lines)).put("truncated", truncated).toString();
                if (json.getBytes(StandardCharsets.UTF_8).length <= 65536) return json;
                truncated = true;
                lines.subList(lines.size()*3/4, lines.size()).clear();
            }
        }
    }
}
