package de.danoeh.antennapod.playback.service.internal;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.PositionHolder;
import androidx.media3.extractor.SeekMap;
import androidx.media3.extractor.SeekPoint;
import androidx.media3.extractor.TrackOutput;
import androidx.media3.extractor.mp3.Mp3Extractor;

import java.io.IOException;
import java.util.function.LongFunction;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import dev.mandel.antennapod.adcut.Mp3FrameIndex;

/**
 * Media3 {@link Extractor} delegating to the {@code final} {@link Mp3Extractor} while substituting
 * exact frame-level seek points from {@link Mp3FrameIndex} whenever available.
 * <p>
 * Eliminates VBR seek drift on MP3 files that lack a Xing/Info TOC while seamlessly falling back
 * to {@link Mp3Extractor}'s own {@link SeekMap} (with {@link Mp3Extractor#FLAG_ENABLE_INDEX_SEEKING}
 * and {@link Mp3Extractor#FLAG_ENABLE_CONSTANT_BITRATE_SEEKING}) for regions beyond the currently
 * indexed prefix.
 */
@OptIn(markerClass = UnstableApi.class)
public final class IndexedMp3Extractor implements Extractor {
    private final Mp3Extractor delegate;
    private final Supplier<Mp3FrameIndex> indexSupplier;
    private final LongSupplier estimatedDurationUsSupplier;
    @Nullable
    private final LongFunction<Mp3FrameIndex> seekIndexSupplier;

    public IndexedMp3Extractor(@NonNull Supplier<Mp3FrameIndex> indexSupplier,
                               @NonNull LongSupplier estimatedDurationUsSupplier) {
        this(indexSupplier, estimatedDurationUsSupplier, null);
    }

    public IndexedMp3Extractor(@NonNull Supplier<Mp3FrameIndex> indexSupplier,
                               @NonNull LongSupplier estimatedDurationUsSupplier,
                               @Nullable LongFunction<Mp3FrameIndex> seekIndexSupplier) {
        this.delegate = new Mp3Extractor(
                Mp3Extractor.FLAG_ENABLE_CONSTANT_BITRATE_SEEKING
                        | Mp3Extractor.FLAG_ENABLE_INDEX_SEEKING
                        | Mp3Extractor.FLAG_DISABLE_ID3_METADATA);
        this.indexSupplier = indexSupplier;
        this.estimatedDurationUsSupplier = estimatedDurationUsSupplier;
        this.seekIndexSupplier = seekIndexSupplier;
    }

    @Override
    public boolean sniff(@NonNull ExtractorInput input) throws IOException {
        return delegate.sniff(input);
    }

    @Override
    public void init(@NonNull ExtractorOutput output) {
        delegate.init(new ExtractorOutput() {
            @NonNull
            @Override
            public TrackOutput track(int id, int type) {
                return output.track(id, type);
            }

            @Override
            public void endTracks() {
                output.endTracks();
            }

            @Override
            public void seekMap(@NonNull SeekMap seekMap) {
                output.seekMap(new IndexedSeekMap(seekMap, indexSupplier,
                        estimatedDurationUsSupplier, seekIndexSupplier));
            }
        });
    }

    @Override
    public int read(@NonNull ExtractorInput input, @NonNull PositionHolder seekPosition) throws IOException {
        return delegate.read(input, seekPosition);
    }

    @Override
    public void seek(long position, long timeUs) {
        delegate.seek(position, timeUs);
    }

    @Override
    public void release() {
        delegate.release();
    }

    /** {@link SeekMap} consulting {@link Mp3FrameIndex} first for drift-free VBR/CBR seeking. */
    static final class IndexedSeekMap implements SeekMap {
        private final SeekMap fallback;
        private final Supplier<Mp3FrameIndex> indexSupplier;
        private final LongSupplier estimatedDurationUsSupplier;
        @Nullable
        private final LongFunction<Mp3FrameIndex> seekIndexSupplier;

        IndexedSeekMap(SeekMap fallback, Supplier<Mp3FrameIndex> indexSupplier,
                       LongSupplier estimatedDurationUsSupplier) {
            this(fallback, indexSupplier, estimatedDurationUsSupplier, null);
        }

        IndexedSeekMap(SeekMap fallback, Supplier<Mp3FrameIndex> indexSupplier,
                       LongSupplier estimatedDurationUsSupplier,
                       @Nullable LongFunction<Mp3FrameIndex> seekIndexSupplier) {
            this.fallback = fallback;
            this.indexSupplier = indexSupplier;
            this.estimatedDurationUsSupplier = estimatedDurationUsSupplier;
            this.seekIndexSupplier = seekIndexSupplier;
        }

        @Override
        public boolean isSeekable() {
            Mp3FrameIndex idx = indexSupplier.get();
            return (idx != null && idx.audioFrameCount() > 0)
                    || estimatedDurationUsSupplier.getAsLong() > 0
                    || fallback.isSeekable();
        }

        @Override
        public long getDurationUs() {
            long dur = fallback.getDurationUs();
            if (dur != C.TIME_UNSET && dur > 0) {
                return dur;
            }
            long est = estimatedDurationUsSupplier.getAsLong();
            if (est > 0) {
                return est;
            }
            Mp3FrameIndex idx = indexSupplier.get();
            return idx != null && idx.durationUs() > 0 ? idx.durationUs() : C.TIME_UNSET;
        }

        @NonNull
        @Override
        public SeekPoints getSeekPoints(long timeUs) {
            Mp3FrameIndex idx = indexSupplier.get();
            long byteOffset = idx != null ? idx.findByteOffsetForTimeUs(timeUs) : -1;
            if (byteOffset < 0 && timeUs > 0 && seekIndexSupplier != null) {
                idx = seekIndexSupplier.apply(timeUs);
                if (idx != null) {
                    byteOffset = idx.findByteOffsetForTimeUs(timeUs);
                }
            }
            if (idx != null && byteOffset >= 0) {
                long exactTimeUs = idx.findTimeUsForByteOffset(byteOffset);
                if (exactTimeUs < 0) {
                    exactTimeUs = timeUs;
                }
                return new SeekPoints(new SeekPoint(exactTimeUs, byteOffset));
            }
            return fallback.getSeekPoints(timeUs);
        }
    }
}
