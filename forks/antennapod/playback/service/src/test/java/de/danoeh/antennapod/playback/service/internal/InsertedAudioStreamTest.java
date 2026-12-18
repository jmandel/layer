package de.danoeh.antennapod.playback.service.internal;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.datasource.ByteArrayDataSource;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.test.core.app.ApplicationProvider;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;

import de.danoeh.antennapod.playback.base.MediaItemAdapter;
import dev.mandel.antennapod.adcut.EpisodeStreamStore;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

@RunWith(RobolectricTestRunner.class)
public class InsertedAudioStreamTest {
    private static final double FRAME = 1152 / 44100.0;

    /** MPEG-1 Layer III 128 kbps frames; [original] is the header's original bit, mdb main_data_begin. */
    private static byte[] frames(double seconds, int original, int firstMdb, int mdb, int seed) {
        int count = (int) Math.round(seconds / FRAME);
        int header = 0xFFFB9040 | (original << 2);
        Random r = new Random(seed);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 0; i < count; i++) {
            byte[] f = new byte[417];
            r.nextBytes(f);
            f[0] = (byte) (header >>> 24);
            f[1] = (byte) (header >>> 16);
            f[2] = (byte) (header >>> 8);
            f[3] = (byte) header;
            int m = i == 0 ? firstMdb : mdb;
            f[4] = (byte) (m >>> 1);
            f[5] = (byte) ((f[5] & 0x7F) | ((m & 1) << 7));
            out.write(f, 0, f.length);
        }
        return out.toByteArray();
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            out.write(p, 0, p.length);
        }
        return out.toByteArray();
    }

    private static EpisodeStreamStore.SourceFactory byteSources(byte[] data, AtomicInteger opens) {
        return url -> new EpisodeStreamStore.Source() {
            private int pos;

            @Override
            public EpisodeStreamStore.OpenResponse open(long position, String ifRange) {
                if (opens != null) {
                    opens.incrementAndGet();
                }
                pos = (int) position;
                int code = position > 0 ? 206 : 200;
                return new EpisodeStreamStore.OpenResponse(
                        code, data.length - position, data.length, "\"e1\"", null, true, url);
            }

            @Override
            public int read(byte[] b, int off, int len) {
                if (pos >= data.length) {
                    return -1;
                }
                int n = Math.min(len, data.length - pos);
                System.arraycopy(data, pos, b, off, n);
                pos += n;
                return n;
            }

            @Override
            public void close() {
            }
        };
    }

    private static DataSource source(String url, byte[] network, byte[] passthrough, int feedMs,
                                     AtomicInteger opens) {
        Context context = ApplicationProvider.getApplicationContext();
        Bundle extras = new Bundle();
        extras.putInt(MediaItemAdapter.KEY_FEED_DURATION_MS, feedMs);
        MediaItem item = new MediaItem.Builder().setMediaId("1").setUri(url)
                .setMediaMetadata(new MediaMetadata.Builder().setTitle("test").build())
                .setRequestMetadata(new MediaItem.RequestMetadata.Builder().setExtras(extras).build()).build();
        return InsertedAudioStream.factory(context, item, () -> new ByteArrayDataSource(passthrough),
                byteSources(network, opens)).createDataSource();
    }

    private static byte[] read(DataSource ds, DataSpec spec) throws IOException {
        long length = ds.open(spec);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[3000];
        int n;
        while ((n = ds.read(buf, 0, buf.length)) != C.RESULT_END_OF_INPUT) {
            out.write(buf, 0, n);
        }
        ds.close();
        if (length != C.LENGTH_UNSET) {
            assertEquals(length, out.size());
        }
        return out.toByteArray();
    }

    @Test
    public void streamedMp3ServesCanonicalBytesSeekableAndSharesChapterStream() throws IOException {
        byte[] a = frames(300, 1, 0, 129, 1);
        byte[] ad = frames(30, 0, 0, 300, 2);
        byte[] b = frames(300, 1, 129, 129, 3);
        byte[] full = concat(a, ad, b);
        String url = "https://example.com/stream-canonical.mp3";
        AtomicInteger opens = new AtomicInteger();

        DataSource ds = source(url, full, new byte[] {1}, 600_000, opens);
        assertArrayEquals(full, read(ds, new DataSpec(Uri.parse(url))));

        // Random seeks read exact canonical bytes (unsplicing happens in Media3 timeline, not byte mutation)
        Random r = new Random(4);
        for (int k = 0; k < 10; k++) {
            int pos = r.nextInt(full.length);
            int len = 1 + r.nextInt(50_000);
            int end = Math.min(full.length, pos + len);
            DataSpec seek = new DataSpec.Builder().setUri(url).setPosition(pos).setLength(end - pos).build();
            assertArrayEquals(Arrays.copyOfRange(full, pos, end), read(ds, seek));
        }

        // Frame index and shared chapter stream are both available without a second HTTP open
        assertNotNull(InsertedAudioStream.frameIndexFor(url));
        try (InputStream chap = InsertedAudioStream.openChapterStream(url)) {
            assertNotNull(chap);
            byte[] head = new byte[16];
            assertEquals(16, chap.read(head));
            assertArrayEquals(Arrays.copyOf(full, 16), head);
        }
        assertEquals(1, opens.get());
    }

    @Test
    public void otherFormatsGoThroughAsUsual() throws IOException {
        byte[] m4a = new byte[300_000];
        System.arraycopy("\0\0\0 ftypM4A ".getBytes(), 0, m4a, 0, 12);
        byte[] usual = {7, 7, 7};
        String url = "https://example.com/e.m4a";
        DataSource ds = source(url, m4a, usual, 0, null);
        assertArrayEquals(usual, read(ds, new DataSpec(Uri.parse(url))));
        assertArrayEquals(usual, read(ds, new DataSpec(Uri.parse(url))));
    }
}
