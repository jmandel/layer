package de.danoeh.antennapod.playback.service.internal;

import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSourceException;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.TransferListener;
import androidx.media3.exoplayer.ExoPlayer;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import de.danoeh.antennapod.playback.base.MediaItemAdapter;
import dev.mandel.antennapod.adcut.StreamCache;
import dev.mandel.antennapod.adcut.StreamFile;

/**
 * Layer fork: removes inserted audio from streamed MP3 episodes (LAYER.md, "Streaming").
 * The episode is fetched once into a file ({@link StreamFile}) and the player reads that
 * file, cut like a download once the analysis is done. Playback waits up to
 * {@link #HOLD_MS} for the analysis; if it isn't done by then the player starts on the file
 * as fetched and is reloaded on the cut file, at the matching position, when it is.
 */
@OptIn(markerClass = UnstableApi.class)
public final class InsertedAudioStream {
    private static final String TAG = "InsertedAudio";
    static final long HOLD_MS = 10_000;
    private static final int KEEP_FILES = 3;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static StreamCache cache;
    @Nullable
    private static ExoPlayer player;

    private InsertedAudioStream() {
    }

    /** The player to reload when an analysis finishes after playback started; null to detach. Main thread. */
    public static void attach(@Nullable ExoPlayer exoPlayer) {
        player = exoPlayer;
    }

    private static synchronized StreamCache cache(Context context) {
        if (cache == null) {
            cache = new StreamCache(new File(context.getCacheDir(), "adcut-stream"), KEEP_FILES,
                    line -> Log.i(TAG, line), file -> MAIN.post(() -> reload(file)));
        }
        return cache;
    }

    /**
     * Data source for a streamed episode: [passthrough] (AntennaPod's usual cached network
     * source) for anything this doesn't handle, [network] for the one fetch.
     */
    static DataSource.Factory factory(Context context, MediaItem mediaItem, DataSource.Factory passthrough,
                                      DataSource.Factory network) {
        Context app = context.getApplicationContext();
        String url = mediaItem.localConfiguration != null ? mediaItem.localConfiguration.uri.toString() : "";
        Bundle extras = mediaItem.requestMetadata.extras;
        int feedDurationMs = extras != null ? extras.getInt(MediaItemAdapter.KEY_FEED_DURATION_MS, 0) : 0;
        CharSequence title = mediaItem.mediaMetadata.title;
        String name = title != null ? title.toString() : url;
        return () -> new StreamDataSource(app, url, name, feedDurationMs, passthrough, network);
    }

    private static void reload(StreamFile file) {
        ExoPlayer p = player;
        StreamFile.Verdict verdict = file.verdict();
        if (p == null || verdict == null || verdict.layout == null || !file.servedRawBeforeVerdict()) {
            return;
        }
        MediaItem item = p.getCurrentMediaItem();
        if (item == null || item.localConfiguration == null
                || !file.url.equals(item.localConfiguration.uri.toString())
                || p.getPlaybackState() == Player.STATE_IDLE) {
            return;
        }
        long stitched = p.getCurrentPosition();
        long programme = Math.round(1000 * verdict.plan.programmeSeconds(stitched / 1000.0));
        Log.i(TAG, "stream: " + file.name + ": reloading cut at " + programme + " ms (" + stitched
                + " ms in the file as fetched)");
        p.setMediaItem(item, programme);
        p.prepare();
    }

    private static final class StreamDataSource implements DataSource {
        private final Context context;
        private final String url;
        private final String name;
        private final int feedDurationMs;
        private final DataSource.Factory passthroughFactory;
        private final DataSource.Factory networkFactory;
        private final List<TransferListener> listeners = new ArrayList<>();
        private StreamFile file;
        private StreamFile.Kind kind;
        private StreamFile.Reader reader;
        private DataSource delegate;
        private DataSpec dataSpec;
        private long position;
        private long remaining;

        StreamDataSource(Context context, String url, String name, int feedDurationMs,
                         DataSource.Factory passthroughFactory, DataSource.Factory networkFactory) {
            this.context = context;
            this.url = url;
            this.name = name;
            this.feedDurationMs = feedDurationMs;
            this.passthroughFactory = passthroughFactory;
            this.networkFactory = networkFactory;
        }

        @Override
        public void addTransferListener(@NonNull TransferListener transferListener) {
            listeners.add(transferListener);
        }

        @Override
        public long open(@NonNull DataSpec spec) throws IOException {
            dataSpec = spec;
            if (kind == null) {
                if (!url.equals(spec.uri.toString())) {
                    kind = StreamFile.Kind.PASS;
                } else {
                    file = cache(context).open(url, name, this::source, feedDurationMs / 1000.0);
                    kind = file.choose(HOLD_MS);
                }
            }
            if (kind == StreamFile.Kind.PASS) {
                return openDelegate(spec);
            }
            reader = file.reader(kind);
            position = spec.position;
            long length = reader.length();
            if (length >= 0 && position > length) {
                throw new DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE);
            }
            long available = length < 0 ? C.LENGTH_UNSET : length - position;
            remaining = spec.length == C.LENGTH_UNSET ? available
                    : available == C.LENGTH_UNSET ? spec.length : Math.min(spec.length, available);
            return remaining;
        }

        private long openDelegate(DataSpec spec) throws IOException {
            delegate = passthroughFactory.createDataSource();
            for (TransferListener l : listeners) {
                delegate.addTransferListener(l);
            }
            return delegate.open(spec);
        }

        @Override
        public int read(@NonNull byte[] buffer, int offset, int length) throws IOException {
            if (length == 0) {
                return 0;
            }
            if (delegate != null) {
                return delegate.read(buffer, offset, length);
            }
            if (remaining == 0) {
                return C.RESULT_END_OF_INPUT;
            }
            int want = remaining == C.LENGTH_UNSET ? length : (int) Math.min(length, remaining);
            int n;
            try {
                n = reader.read(position, buffer, offset, want);
            } catch (StreamFile.Unavailable e) {
                Log.i(TAG, "stream: " + name + ": " + e.getMessage() + ", reading the network from " + position);
                reader.close();
                reader = null;
                openDelegate(dataSpec.subrange(position - dataSpec.position));
                return delegate.read(buffer, offset, length);
            }
            if (n < 0) {
                return C.RESULT_END_OF_INPUT;
            }
            position += n;
            if (remaining != C.LENGTH_UNSET) {
                remaining -= n;
            }
            return n;
        }

        @Nullable
        @Override
        public Uri getUri() {
            if (delegate != null) {
                return delegate.getUri();
            }
            return dataSpec != null ? dataSpec.uri : null;
        }

        @NonNull
        @Override
        public Map<String, List<String>> getResponseHeaders() {
            return delegate != null ? delegate.getResponseHeaders() : Collections.emptyMap();
        }

        @Override
        public void close() throws IOException {
            try {
                if (delegate != null) {
                    delegate.close();
                }
            } finally {
                delegate = null;
                if (reader != null) {
                    reader.close();
                    reader = null;
                }
            }
        }

        private StreamFile.Source source() {
            DataSource network = networkFactory.createDataSource();
            return new StreamFile.Source() {
                @Override
                public long open(long from) throws IOException {
                    long n = network.open(new DataSpec.Builder().setUri(Uri.parse(url)).setPosition(from).build());
                    return n == C.LENGTH_UNSET ? -1 : n;
                }

                @Override
                public int read(byte[] b, int off, int len) throws IOException {
                    int n = network.read(b, off, len);
                    return n == C.RESULT_END_OF_INPUT ? -1 : n;
                }

                @Override
                public void close() throws IOException {
                    network.close();
                }
            };
        }
    }
}
