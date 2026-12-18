package de.danoeh.antennapod.playback.service.internal;

import android.content.Context;
import android.net.Uri;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.database.StandaloneDatabaseProvider;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.HttpDataSource;
import androidx.media3.datasource.TransferListener;
import androidx.media3.datasource.cache.CacheDataSource;
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor;
import androidx.media3.datasource.cache.SimpleCache;
import androidx.media3.datasource.okhttp.OkHttpDataSource;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.SeekParameters;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.audio.DefaultAudioSink;
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy;
import androidx.media3.extractor.DefaultExtractorsFactory;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorsFactory;
import androidx.media3.extractor.mp3.Mp3Extractor;
import de.danoeh.antennapod.net.common.AntennapodHttpClient;
import de.danoeh.antennapod.net.common.NetworkUtils;
import de.danoeh.antennapod.playback.base.MediaItemAdapter;
import de.danoeh.antennapod.playback.service.R;
import de.danoeh.antennapod.storage.preferences.UserPreferences;
import dev.mandel.adcut.media3.CrossfadeAudioProcessor;
import dev.mandel.adcut.media3.IndexedMp3Extractor;

import java.io.File;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

@OptIn(markerClass = UnstableApi.class)
public class ExoPlayerUtils {
    private static volatile SimpleCache simpleCache;
    /** TTL for GET-learned redirect resolution on passthrough streams to avoid stale signed tokens. */
    static final long REDIRECT_CACHE_TTL_MS = TimeUnit.MINUTES.toMillis(5);

    @OptIn(markerClass = UnstableApi.class)
    public static ExoPlayer buildPlayer(Context context) {
        return buildPlayer(context, null);
    }

    @OptIn(markerClass = UnstableApi.class)
    public static ExoPlayer buildPlayer(Context context, @Nullable CrossfadeAudioProcessor crossfadeProcessor) {
        if (simpleCache == null) {
            simpleCache = new SimpleCache(new File(context.getCacheDir(), "streaming"),
                    new LeastRecentlyUsedCacheEvictor(100 * 1024 * 1024),
                    new StandaloneDatabaseProvider(context));
        }
        DefaultRenderersFactory renderersFactory = new DefaultRenderersFactory(context) {
            @Nullable
            @Override
            protected AudioSink buildAudioSink(@NonNull Context ctx, boolean enableFloatOutput,
                                               boolean enableAudioTrackPlaybackParams) {
                DefaultAudioSink.Builder builder = new DefaultAudioSink.Builder(ctx)
                        .setEnableFloatOutput(enableFloatOutput)
                        .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams);
                if (crossfadeProcessor != null) {
                    builder.setAudioProcessors(new AudioProcessor[] {crossfadeProcessor});
                }
                return builder.build();
            }
        };
        return new ExoPlayer.Builder(context, renderersFactory)
                .setLoadControl(new DefaultLoadControl.Builder()
                        .setBufferDurationsMs(
                                (int) TimeUnit.MINUTES.toMillis(5),
                                (int) TimeUnit.MINUTES.toMillis(5),
                                DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_MS,
                                DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS)
                        .setBackBuffer((int) TimeUnit.MINUTES.toMillis(5), true)
                        .build())
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(C.USAGE_MEDIA)
                        .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
                        .build(), true)
                .setMediaSourceFactory(new ApMediaSourceFactory(context, simpleCache))
                .setSeekParameters(SeekParameters.EXACT)
                .setHandleAudioBecomingNoisy(UserPreferences.isPauseOnHeadsetDisconnect())
                .build();
    }

    public static void releaseCache() {
        if (simpleCache != null) {
            simpleCache.release();
            simpleCache = null;
        }
    }

    public static String translateErrorReason(@NonNull PlaybackException error, Context context) {
        if (NetworkUtils.wasDownloadBlocked(error)) {
            return context.getString(R.string.download_error_blocked);
        }

        Throwable cause = error.getCause();
        if (cause instanceof HttpDataSource.HttpDataSourceException) {
            if (cause.getCause() != null) {
                cause = cause.getCause();
            }
        }
        if (cause != null && "Source error".equals(cause.getMessage())) {
            cause = cause.getCause();
        }
        if (cause != null && cause.getMessage() != null) {
            return cause.getMessage();
        } else if (error.getMessage() != null && cause != null) {
            return error.getMessage() + ": " + cause.getClass().getSimpleName();
        } else {
            return "Unknown error";
        }
    }

    static final class CachedRedirect {
        final String url;
        final long expiresAtMs;

        CachedRedirect(String url, long expiresAtMs) {
            this.url = url;
            this.expiresAtMs = expiresAtMs;
        }
    }

    /**
     * Wraps a {@link DataSource} so HTTP redirects are followed directly on {@code GET} (no serial
     * {@code HEAD} probe via {@code RedirectChecker}) while caching the final redirect URI from the
     * {@code GET} response for {@value #REDIRECT_CACHE_TTL_MS} ms for subsequent Range seeks.
     */
    static final class RedirectCachingDataSource implements DataSource {
        private final DataSource delegate;
        private final ConcurrentHashMap<String, CachedRedirect> redirectCache;

        RedirectCachingDataSource(DataSource delegate,
                                  ConcurrentHashMap<String, CachedRedirect> redirectCache) {
            this.delegate = delegate;
            this.redirectCache = redirectCache;
        }

        @Override
        public void addTransferListener(@NonNull TransferListener transferListener) {
            delegate.addTransferListener(transferListener);
        }

        @Override
        public long open(@NonNull DataSpec dataSpec) throws IOException {
            String originalUrl = dataSpec.uri.toString();
            DataSpec spec = dataSpec;
            boolean usedCache = false;
            if (originalUrl.startsWith("http")) {
                CachedRedirect cached = redirectCache.get(originalUrl);
                if (cached != null && cached.expiresAtMs > System.currentTimeMillis()) {
                    spec = dataSpec.withUri(Uri.parse(cached.url));
                    usedCache = true;
                }
            }
            long length;
            try {
                length = delegate.open(spec);
            } catch (IOException e) {
                if (usedCache) {
                    redirectCache.remove(originalUrl);
                    try {
                        delegate.close();
                    } catch (IOException ignore) {
                        // ignore close failure before fallback retry
                    }
                    length = delegate.open(dataSpec);
                } else {
                    throw e;
                }
            }
            if (originalUrl.startsWith("http")) {
                Uri finalUri = delegate.getUri();
                if (finalUri != null) {
                    String finalUrl = finalUri.toString();
                    if (finalUrl.startsWith("http") && !finalUrl.equals(originalUrl)) {
                        redirectCache.put(originalUrl,
                                new CachedRedirect(finalUrl, System.currentTimeMillis() + REDIRECT_CACHE_TTL_MS));
                    }
                }
            }
            return length;
        }

        @Override
        public int read(@NonNull byte[] buffer, int offset, int length) throws IOException {
            return delegate.read(buffer, offset, length);
        }

        @Nullable
        @Override
        public Uri getUri() {
            return delegate.getUri();
        }

        @NonNull
        @Override
        public Map<String, List<String>> getResponseHeaders() {
            return delegate.getResponseHeaders();
        }

        @Override
        public void close() throws IOException {
            delegate.close();
        }
    }

    @OptIn(markerClass = UnstableApi.class)
    public static class ApMediaSourceFactory implements MediaSource.Factory {
        private LoadErrorHandlingPolicy loadErrorHandlingPolicy;
        private DrmSessionManagerProvider drmSessionManagerProvider;
        private final DefaultExtractorsFactory defaultExtractorsFactory;
        private final Context context;
        private final SimpleCache simpleCache;
        private final ConcurrentHashMap<String, CachedRedirect> redirectCache = new ConcurrentHashMap<>();

        public ApMediaSourceFactory(Context context, SimpleCache simpleCache) {
            super();
            this.context = context;
            this.simpleCache = simpleCache;
            this.defaultExtractorsFactory = new DefaultExtractorsFactory();
            this.defaultExtractorsFactory.setConstantBitrateSeekingEnabled(true);
            this.defaultExtractorsFactory.setMp3ExtractorFlags(
                    Mp3Extractor.FLAG_ENABLE_INDEX_SEEKING | Mp3Extractor.FLAG_DISABLE_ID3_METADATA);
        }

        @NonNull
        @Override
        public MediaSource.Factory setDrmSessionManagerProvider(
                @NonNull DrmSessionManagerProvider drmSessionManagerProvider) {
            this.drmSessionManagerProvider = drmSessionManagerProvider;
            return this;
        }

        @NonNull
        @Override
        public MediaSource.Factory setLoadErrorHandlingPolicy(@NonNull LoadErrorHandlingPolicy policy) {
            this.loadErrorHandlingPolicy = policy;
            return this;
        }

        @NonNull
        @Override
        public MediaSource createMediaSource(@NonNull MediaItem mediaItem) {
            String uri = mediaItem.localConfiguration != null
                    ? mediaItem.localConfiguration.uri.toString() : "";
            boolean useInsertedAudio = uri.startsWith("http") && UserPreferences.isRemoveInsertedAudio();
            DataSource.Factory dsFactory = buildDataSourceFactory(mediaItem, uri, useInsertedAudio);
            ExtractorsFactory extractors = useInsertedAudio
                    ? createIndexedExtractorsFactory(uri) : defaultExtractorsFactory;
            DefaultMediaSourceFactory factory = new DefaultMediaSourceFactory(dsFactory, extractors);
            if (loadErrorHandlingPolicy != null) {
                factory.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy);
            }
            if (drmSessionManagerProvider != null) {
                factory.setDrmSessionManagerProvider(drmSessionManagerProvider);
            }
            return factory.createMediaSource(mediaItem);
        }

        private ExtractorsFactory createIndexedExtractorsFactory(String url) {
            return new ExtractorsFactory() {
                @NonNull
                @Override
                public Extractor[] createExtractors() {
                    return wrapMp3(defaultExtractorsFactory.createExtractors(), url);
                }

                @NonNull
                @Override
                public Extractor[] createExtractors(@NonNull Uri uri,
                                                    @NonNull Map<String, List<String>> responseHeaders) {
                    return wrapMp3(defaultExtractorsFactory.createExtractors(uri, responseHeaders), url);
                }
            };
        }

        private static Extractor[] wrapMp3(Extractor[] base, String url) {
            Extractor[] out = base.clone();
            for (int i = 0; i < out.length; i++) {
                if (out[i] instanceof Mp3Extractor) {
                    out[i] = new IndexedMp3Extractor(
                            () -> InsertedAudioStream.frameIndexFor(url),
                            () -> InsertedAudioStream.estimatedDurationUsFor(url),
                            timeUs -> InsertedAudioStream.frameIndexForSeek(url, timeUs));
                }
            }
            return out;
        }

        private DataSource.Factory buildDataSourceFactory(MediaItem mediaItem, String uri,
                                                          boolean useInsertedAudio) {
            OkHttpDataSource.Factory httpDataSourceFactory = new OkHttpDataSource.Factory(
                    AntennapodHttpClient.getHttpClient().newBuilder().cache(null).build());
            String authHeader = mediaItem.requestMetadata.extras != null
                    ? mediaItem.requestMetadata.extras.getString(
                            MediaItemAdapter.KEY_AUTHORIZATION_HEADER)
                    : null;
            if (authHeader != null) {
                httpDataSourceFactory.setDefaultRequestProperties(
                        Collections.singletonMap("Authorization", authHeader));
            }
            DataSource.Factory dataSourceFactory = new DefaultDataSource.Factory(context, httpDataSourceFactory);
            DataSource.Factory redirectCachingFactory = () ->
                    new RedirectCachingDataSource(dataSourceFactory.createDataSource(), redirectCache);
            if (uri.startsWith("http")) {
                DataSource.Factory cachedFactory = new CacheDataSource.Factory()
                        .setCache(simpleCache)
                        .setUpstreamDataSourceFactory(redirectCachingFactory);
                if (useInsertedAudio) {
                    // InsertedAudioStream issues its own single canonical GET directly over OkHttp
                    // (no separate HEAD redirect probe); passthrough handles non-MP3 formats.
                    return InsertedAudioStream.factory(context, mediaItem, cachedFactory, authHeader);
                }
                return cachedFactory;
            }
            return redirectCachingFactory;
        }

        @NonNull
        @Override
        public int[] getSupportedTypes() {
            return new DefaultMediaSourceFactory(context, defaultExtractorsFactory).getSupportedTypes();
        }
    }
}
