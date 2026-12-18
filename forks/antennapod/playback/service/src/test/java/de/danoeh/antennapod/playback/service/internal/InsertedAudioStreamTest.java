package de.danoeh.antennapod.playback.service.internal;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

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
import java.util.Arrays;
import java.util.Random;

import de.danoeh.antennapod.playback.base.MediaItemAdapter;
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

    private static DataSource source(String url, byte[] network, byte[] passthrough, int feedMs) {
        Context context = ApplicationProvider.getApplicationContext();
        Bundle extras = new Bundle();
        extras.putInt(MediaItemAdapter.KEY_FEED_DURATION_MS, feedMs);
        MediaItem item = new MediaItem.Builder().setUri(url)
                .setMediaMetadata(new MediaMetadata.Builder().setTitle("test").build())
                .setRequestMetadata(new MediaItem.RequestMetadata.Builder().setExtras(extras).build()).build();
        return InsertedAudioStream.factory(context, item, () -> new ByteArrayDataSource(passthrough),
                () -> new ByteArrayDataSource(network)).createDataSource();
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
    public void streamedMp3IsServedCutAndSeekable() throws IOException {
        byte[] a = frames(600, 1, 0, 129, 1);
        byte[] ad = frames(30, 0, 0, 300, 2);
        byte[] b = frames(600, 1, 129, 129, 3);
        String url = "https://example.com/cut.mp3";
        DataSource ds = source(url, concat(a, ad, b), new byte[] {1}, 1_200_000);
        byte[] programme = concat(a, b);
        assertArrayEquals(programme, read(ds, new DataSpec(Uri.parse(url))));
        Random r = new Random(4);
        for (int k = 0; k < 20; k++) {
            int pos = r.nextInt(programme.length);
            int len = 1 + r.nextInt(50_000);
            int end = Math.min(programme.length, pos + len);
            DataSpec seek = new DataSpec.Builder().setUri(url).setPosition(pos).setLength(end - pos).build();
            assertArrayEquals(Arrays.copyOfRange(programme, pos, end), read(ds, seek));
        }
    }

    @Test
    public void mp3WithNothingToCutIsServedAsFetched() throws IOException {
        byte[] f = frames(300, 1, 0, 129, 5);
        String url = "https://example.com/clean.mp3";
        DataSource ds = source(url, f, new byte[] {1}, 300_000);
        assertArrayEquals(f, read(ds, new DataSpec(Uri.parse(url))));
        DataSpec seek = new DataSpec.Builder().setUri(url).setPosition(12345).build();
        assertArrayEquals(Arrays.copyOfRange(f, 12345, f.length), read(ds, seek));
    }

    @Test
    public void otherFormatsGoThroughAsUsual() throws IOException {
        byte[] m4a = new byte[300_000];
        System.arraycopy("\0\0\0 ftypM4A ".getBytes(), 0, m4a, 0, 12);
        byte[] usual = {7, 7, 7};
        String url = "https://example.com/e.m4a";
        DataSource ds = source(url, m4a, usual, 0);
        assertArrayEquals(usual, read(ds, new DataSpec(Uri.parse(url))));
        assertArrayEquals(usual, read(ds, new DataSpec(Uri.parse(url))));
    }
}
