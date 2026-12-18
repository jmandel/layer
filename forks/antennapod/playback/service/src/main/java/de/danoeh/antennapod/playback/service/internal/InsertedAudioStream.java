package de.danoeh.antennapod.playback.service.internal;

import android.content.Context;
import android.net.ConnectivityManager;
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
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSourceException;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.TransferListener;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import de.danoeh.antennapod.net.common.AntennapodHttpClient;
import de.danoeh.antennapod.playback.base.MediaItemAdapter;
import dev.mandel.adcut.media3.AdSkipController;
import dev.mandel.antennapod.adcut.EditMap;
import dev.mandel.antennapod.adcut.EpisodeStreamStore;
import dev.mandel.antennapod.adcut.Mp3FrameIndex;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Streaming ad-unsplicing coordinator for AntennaPod L.
 * <p>
 * Streams each HTTP MP3 episode once into {@link EpisodeStreamStore} (probing headers on the
 * initial GET with no separate HEAD, adaptive 0–3 s pre-roll probe, demand-driven lookahead, and
 * Range/If-Range + 64 KiB overlap verification) and pushes live incremental {@link EditMap}
 * updates into {@link AdSkipController} without ever reloading or interrupting {@code ExoPlayer}.
 */
@OptIn(markerClass = UnstableApi.class)
public final class InsertedAudioStream {
    private static final String TAG = "InsertedAudio";
    static final long MAX_PROBE_MS = EpisodeStreamStore.DEFAULT_MAX_PROBE_MS;
    private static final int KEEP_FILES = 3;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static EpisodeStreamStore store;
    @Nullable
    private static volatile AdSkipController skipController;

    private InsertedAudioStream() {
    }

    /** Attaches the active {@link AdSkipController} (main thread); pass null to detach. */
    public static void attach(@Nullable AdSkipController controller) {
        skipController = controller;
    }

    private static synchronized EpisodeStreamStore store(Context context) {
        if (store == null) {
            store = new EpisodeStreamStore(
                    new File(context.getCacheDir(), "adcut-stream"),
                    KEEP_FILES,
                    line -> Log.i(TAG, line),
                    (stream, editMap, settled) -> MAIN.post(() -> onEditMapUpdated(stream)));
        }
        return store;
    }

    private static void onEditMapUpdated(EpisodeStreamStore.EpisodeStream stream) {
        AdSkipController ctrl = skipController;
        if (ctrl != null) {
            ctrl.updateEditMap(stream.url, stream.editMap(), stream.isDurationSettled());
        }
    }

    /** Updates playback speed on any active stream so metered lookahead scales with speed. */
    public static void setPlaybackSpeed(@Nullable Context context, @Nullable String url, float speed) {
        if (context == null || url == null) {
            return;
        }
        EpisodeStreamStore s;
        synchronized (InsertedAudioStream.class) {
            s = store;
        }
        if (s != null) {
            EpisodeStreamStore.EpisodeStream stream = s.peek(url);
            if (stream != null) {
                stream.setPlaybackSpeed(speed);
            }
        }
    }

    /** Returns the live {@link Mp3FrameIndex} for {@code url}, or null if not active. */
    @Nullable
    public static Mp3FrameIndex frameIndexFor(@Nullable String url) {
        EpisodeStreamStore s;
        synchronized (InsertedAudioStream.class) {
            s = store;
        }
        if (s == null || url == null) {
            return null;
        }
        EpisodeStreamStore.EpisodeStream stream = s.peek(url);
        return stream != null ? stream.frameIndex() : null;
    }

    /**
     * Returns the {@link Mp3FrameIndex} for {@code url}, awaiting lazy warm-cache index rebuild
     * up to {@code timeUs} if needed so seeks stay exact without stalling startup.
     */
    @Nullable
    public static Mp3FrameIndex frameIndexForSeek(@Nullable String url, long timeUs) {
        EpisodeStreamStore s;
        synchronized (InsertedAudioStream.class) {
            s = store;
        }
        if (s == null || url == null) {
            return null;
        }
        EpisodeStreamStore.EpisodeStream stream = s.peek(url);
        return stream != null ? stream.awaitFrameIndexForTimeUs(timeUs, 5_000L) : null;
    }

    /** Returns the estimated total duration (us) for {@code url}, or 0 if unknown. */
    public static long estimatedDurationUsFor(@Nullable String url) {
        EpisodeStreamStore s;
        synchronized (InsertedAudioStream.class) {
            s = store;
        }
        if (s == null || url == null) {
            return 0;
        }
        EpisodeStreamStore.EpisodeStream stream = s.peek(url);
        return stream != null ? stream.estimatedTotalDurationUs() : 0;
    }

    /**
     * Opens a shared {@link InputStream} from byte 0 of an active {@link EpisodeStreamStore}
     * entry for {@code ChapterUtils}, avoiding a duplicate HTTP GET on DAI hosts.
     */
    @Nullable
    public static InputStream openChapterStream(@Nullable String url) {
        EpisodeStreamStore s;
        synchronized (InsertedAudioStream.class) {
            s = store;
        }
        if (s == null || url == null) {
            return null;
        }
        EpisodeStreamStore.EpisodeStream stream = s.peek(url);
        return stream != null ? stream.openChapterStream() : null;
    }

    /**
     * DataSource factory for streamed episodes: uses {@link EpisodeStreamStore} directly over
     * OkHttp (no separate HEAD redirect probe) for MP3s, falling back to {@code passthrough} for
     * non-MP3 formats or initial fetch failures.
     */
    static DataSource.Factory factory(Context context, MediaItem mediaItem,
                                      DataSource.Factory passthrough,
                                      @Nullable String authHeader) {
        OkHttpClient client = AntennapodHttpClient.getHttpClient().newBuilder().cache(null).build();
        return factory(context, mediaItem, passthrough,
                targetUrl -> new OkHttpStreamSource(client, targetUrl, authHeader));
    }

    /** Package-private factory overload for unit tests injecting a custom {@link EpisodeStreamStore.SourceFactory}. */
    static DataSource.Factory factory(Context context, MediaItem mediaItem,
                                      DataSource.Factory passthrough,
                                      EpisodeStreamStore.SourceFactory sourceFactory) {
        Context app = context.getApplicationContext();
        String url = mediaItem.localConfiguration != null ? mediaItem.localConfiguration.uri.toString() : "";
        String mediaId = mediaItem.mediaId;
        Bundle extras = mediaItem.requestMetadata.extras;
        int feedDurationMs = extras != null ? extras.getInt(MediaItemAdapter.KEY_FEED_DURATION_MS, 0) : 0;
        CharSequence title = mediaItem.mediaMetadata.title;
        String name = title != null ? title.toString() : url;
        if (url.startsWith("http")) {
            // Open eagerly inside ApMediaSourceFactory.createMediaSource() so EpisodeStreamStore.peek(url)
            // hits BEFORE onMediaItemTransition() calls ChapterUtils.loadChapters(), eliminating the
            // duplicate DAI HTTP GET and overlapping TCP/TLS/redirects with ExoPlayer.prepare().
            store(app).open(url, name, sourceFactory, feedDurationMs / 1000.0, isMetered(app));
        }
        return () -> new StreamDataSource(app, mediaId, url, name, feedDurationMs, passthrough, sourceFactory);
    }

    private static boolean isMetered(Context context) {
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            return cm != null && cm.isActiveNetworkMetered();
        } catch (Exception e) {
            return false;
        }
    }

    private static final class StreamDataSource implements DataSource {
        private final Context context;
        private final String mediaId;
        private final String url;
        private final String name;
        private final int feedDurationMs;
        private final DataSource.Factory passthroughFactory;
        private final EpisodeStreamStore.SourceFactory sourceFactory;
        private final List<TransferListener> listeners = new ArrayList<>();

        private EpisodeStreamStore.EpisodeStream stream;
        private EpisodeStreamStore.ProbeOutcome outcome;
        private EpisodeStreamStore.EpisodeStream.Reader reader;
        private DataSource delegate;
        private DataSpec dataSpec;
        private long position;
        private long remaining;

        StreamDataSource(Context context, String mediaId, String url, String name, int feedDurationMs,
                         DataSource.Factory passthroughFactory,
                         EpisodeStreamStore.SourceFactory sourceFactory) {
            this.context = context;
            this.mediaId = mediaId;
            this.url = url;
            this.name = name;
            this.feedDurationMs = feedDurationMs;
            this.passthroughFactory = passthroughFactory;
            this.sourceFactory = sourceFactory;
        }

        @Override
        public void addTransferListener(@NonNull TransferListener transferListener) {
            listeners.add(transferListener);
        }

        @Override
        public long open(@NonNull DataSpec spec) throws IOException {
            dataSpec = spec;
            if (outcome == null) {
                if (!url.equals(spec.uri.toString())) {
                    outcome = EpisodeStreamStore.ProbeOutcome.PASS;
                } else {
                    stream = store(context).open(
                            url, name, sourceFactory, feedDurationMs / 1000.0, isMetered(context));
                    outcome = stream.awaitInitialProbe(MAX_PROBE_MS);
                    if (outcome == EpisodeStreamStore.ProbeOutcome.STREAM) {
                        final EpisodeStreamStore.EpisodeStream bound = stream;
                        MAIN.post(() -> {
                            AdSkipController ctrl = skipController;
                            if (ctrl != null) {
                                ctrl.bindEpisode(mediaId, url,
                                        bound.editMap(), bound.isDurationSettled(), bound::bypassSpan);
                            }
                        });
                    }
                }
            }
            if (outcome == EpisodeStreamStore.ProbeOutcome.PASS) {
                return openDelegate(spec);
            }
            reader = stream.openReader();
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
            } catch (EpisodeStreamStore.Unavailable e) {
                // Only fall back to a fresh network Range if the host is known Range-safe;
                // never mix bytes from two stitches on a SEQUENTIAL_ONLY DAI host!
                if (stream.rangeMode() == EpisodeStreamStore.RangeMode.RANGE_ENABLED) {
                    Log.i(TAG, "stream: " + name + ": " + e.getMessage() + ", falling back at " + position);
                    reader.close();
                    reader = null;
                    openDelegate(dataSpec.subrange(position - dataSpec.position));
                    return delegate.read(buffer, offset, length);
                }
                throw e;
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
    }

    /** Direct OkHttp GET transport that captures headers & redirect URL on first GET (no HEAD). */
    private static final class OkHttpStreamSource implements EpisodeStreamStore.Source {
        private final OkHttpClient client;
        private final String url;
        @Nullable
        private final String authHeader;
        private Response response;
        private InputStream stream;

        OkHttpStreamSource(OkHttpClient client, String url, @Nullable String authHeader) {
            this.client = client;
            this.url = url;
            this.authHeader = authHeader;
        }

        @Override
        public EpisodeStreamStore.OpenResponse open(long position, @Nullable String ifRange) throws IOException {
            Request.Builder req = new Request.Builder().url(url);
            if (authHeader != null) {
                req.header("Authorization", authHeader);
            }
            if (position > 0) {
                req.header("Range", "bytes=" + position + "-");
                if (ifRange != null) {
                    req.header("If-Range", ifRange);
                }
            }
            response = client.newCall(req.build()).execute();
            int code = response.code();
            if (code >= 400) {
                response.close();
                throw new IOException("HTTP " + code);
            }
            ResponseBody body = response.body();
            if (body == null) {
                response.close();
                throw new IOException("empty response body");
            }
            stream = body.byteStream();
            long contentLength = body.contentLength();
            long totalLength = parseTotalLength(response.header("Content-Range"), code, position, contentLength);
            String acceptRanges = response.header("Accept-Ranges");
            boolean acceptsRanges = code == 206 || (acceptRanges != null && acceptRanges.contains("bytes"));
            String finalUrl = response.request().url().toString();
            return new EpisodeStreamStore.OpenResponse(
                    code, contentLength, totalLength,
                    response.header("ETag"), response.header("Last-Modified"),
                    acceptsRanges, finalUrl);
        }

        private static long parseTotalLength(@Nullable String contentRange, int code,
                                             long position, long contentLength) {
            if (contentRange != null) {
                int slash = contentRange.lastIndexOf('/');
                if (slash >= 0 && slash + 1 < contentRange.length()) {
                    String totalStr = contentRange.substring(slash + 1).trim();
                    if (!"*".equals(totalStr)) {
                        try {
                            return Long.parseLong(totalStr);
                        } catch (NumberFormatException ignore) {
                            // fall through
                        }
                    }
                }
            }
            if (code == 200 && position == 0) {
                return contentLength;
            }
            return contentLength >= 0 && code == 206 ? position + contentLength : -1;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            return stream.read(b, off, len);
        }

        @Override
        public void close() {
            if (response != null) {
                response.close();
                response = null;
                stream = null;
            }
        }
    }
}
