package dev.mandel.antennapod.adcut;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The streamed episodes' files ({@link StreamFile}) in one directory: one fetch at a time
 * (starting another cancels an unfinished one), and the [keep] most recently used complete
 * files are kept, so pausing and resuming, or coming back to an episode, needs no new fetch.
 * Each URL's feed duration is kept in a small file of its own beyond that.
 */
public final class StreamCache {
    /** Feed durations are kept longer than the audio (see {@link StreamFile}); a few bytes each. */
    static final int MAX_FEED_FILES = 2000;
    private final File dir;
    private final int keep;
    private final StreamFile.Log log;
    private final StreamFile.Listener listener;
    private final Map<String, StreamFile> files = new HashMap<>();

    public StreamCache(File dir, int keep, StreamFile.Log log, StreamFile.Listener listener) {
        this.dir = dir;
        this.keep = keep;
        this.log = log;
        this.listener = listener;
    }

    /** The file for [url], fetching it if needed. [feedSeconds] is the feed's duration, 0 if unknown. */
    public synchronized StreamFile open(String url, String name, StreamFile.SourceFactory sources,
                                        double feedSeconds) {
        String key = key(url);
        StreamFile f = files.get(key);
        if (f != null && f.usable()) {
            f.done.setLastModified(System.currentTimeMillis());
            return f;
        }
        for (StreamFile other : files.values()) {
            other.cancel();
        }
        files.values().removeIf(other -> !other.usable());
        dir.mkdirs();
        f = new StreamFile(dir, key, url, name, sources, feedSeconds, log, listener);
        files.put(key, f);
        f.done.setLastModified(System.currentTimeMillis());
        f.start();
        evict(key);
        return f;
    }

    /** Deletes all but the most recent complete files, and leftovers of fetches that aren't running. */
    private void evict(String current) {
        File[] all = dir.listFiles();
        if (all == null) {
            return;
        }
        List<File> complete = new ArrayList<>();
        for (File x : all) {
            String n = x.getName();
            if (n.endsWith(".mp3")) {
                complete.add(x);
            } else if (n.endsWith(".part") && !n.startsWith(current + ".")) {
                x.delete();
            }
        }
        complete.sort((a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        for (int k = keep; k < complete.size(); k++) {
            File x = complete.get(k);
            String base = x.getName().substring(0, x.getName().length() - 4);
            if (!base.equals(current)) {
                x.delete();
                files.remove(base);
            }
        }
        List<File> feeds = new ArrayList<>();
        for (File x : all) {
            if (x.getName().endsWith(".feed")) {
                feeds.add(x);
            }
        }
        feeds.sort((a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        for (int k = MAX_FEED_FILES; k < feeds.size(); k++) {
            feeds.get(k).delete();
        }
    }

    static String key(String url) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(url.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : Arrays.copyOf(d, 8)) {
                sb.append(String.format("%02x", b & 0xFF));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
