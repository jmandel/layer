package dev.mandel.antennapod.adcut;

import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * The MPEG audio frames of an MP3 file (MPEG 1, 2 and 2.5 Layer III), parsed
 * from the encoded stream without decoding. Per frame it keeps the byte range,
 * the 4-byte header and main_data_begin (the bit-reservoir back pointer; 0 when
 * the frame's audio data doesn't reach into earlier frames, which is how every
 * freshly started encoder begins).
 *
 * Layout of the file as parsed: [0, audioStart) is kept verbatim (ID3v2 tag,
 * leading junk); then frames; then [audioEnd, length) kept verbatim (ID3v1,
 * APE, a truncated last frame). Bytes between two frames (junk, or an inserted
 * file's own ID3 tag) belong to the frame after them: frame i covers
 * [start(i), end(i)) where start(i) = end(i-1) and the header is at offset(i).
 */
public final class Mp3Stream {
    static final int[] BITRATE_V1 = {0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320};
    static final int[] BITRATE_V2 = {0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160};
    static final int[][] SAMPLE_RATE = {
        {11025, 12000, 8000}, // version bits 00: MPEG 2.5
        null,                 // 01: reserved
        {22050, 24000, 16000}, // 10: MPEG 2
        {44100, 48000, 32000}, // 11: MPEG 1
    };

    /** Why a file can't be parsed; null when it parsed. */
    public final String unsupported;
    public final int audioStart;
    public final int audioEnd;
    public final int count;
    final int[] offset;
    final int[] length;
    final int[] header;
    final int[] mainDataBegin;
    /** Bytes of the frame's own audio data (from part2_3_length in its side information). */
    final int[] mainDataBytes;
    /** Whether the frame carries LAME's padding pattern ("LAME…" / "UUUU") in unused bytes. */
    final boolean[] filler;
    /** Index of a leading Xing/Info frame, or -1. Not audio. */
    public final int infoFrame;
    /** Bytes skipped between frames while resyncing. */
    public final long junkBytes;

    private Mp3Stream(String unsupported, int audioStart, int audioEnd, int count, int[] offset, int[] length,
                      int[] header, int[] mainDataBegin, int[] mainDataBytes, boolean[] filler, int infoFrame,
                      long junkBytes) {
        this.unsupported = unsupported;
        this.audioStart = audioStart;
        this.audioEnd = audioEnd;
        this.count = count;
        this.offset = offset;
        this.length = length;
        this.header = header;
        this.mainDataBegin = mainDataBegin;
        this.mainDataBytes = mainDataBytes;
        this.filler = filler;
        this.infoFrame = infoFrame;
        this.junkBytes = junkBytes;
    }

    static Mp3Stream unsupported(String why) {
        return new Mp3Stream(why, 0, 0, 0, null, null, null, null, null, null, -1, 0);
    }

    public int offset(int i) {
        return offset[i];
    }

    public int length(int i) {
        return length[i];
    }

    /** First byte that belongs to frame i (junk before its header included). */
    public int start(int i) {
        return i == 0 ? audioStart : offset[i - 1] + length[i - 1];
    }

    public int end(int i) {
        return offset[i] + length[i];
    }

    public int header(int i) {
        return header[i];
    }

    public boolean filler(int i) {
        return filler[i];
    }

    public int mainDataBegin(int i) {
        return mainDataBegin[i];
    }

    /**
     * Bytes at the end of frame i that its own audio data doesn't use, when its data starts in
     * the frame itself (main_data_begin 0): room the next frame's data may start in.
     */
    public int spareBytes(int i) {
        int h = header[i];
        int payload = length[i] - sideInfoOffset(h) - sideInfoLength(h);
        return Math.max(0, payload - mainDataBytes[i]);
    }

    public int sampleRate(int i) {
        return sampleRateOf(header[i]);
    }

    public double seconds(int i) {
        return samplesOf(header[i]) / (double) sampleRateOf(header[i]);
    }

    public boolean isAudio(int i) {
        return i != infoFrame;
    }

    // --- header fields -------------------------------------------------------------------------

    static int versionBits(int h) {
        return (h >>> 19) & 3;
    }

    static int layerBits(int h) {
        return (h >>> 17) & 3;
    }

    static boolean hasCrc(int h) {
        return ((h >>> 16) & 1) == 0;
    }

    static int bitrateIndex(int h) {
        return (h >>> 12) & 15;
    }

    static int sampleRateIndex(int h) {
        return (h >>> 10) & 3;
    }

    static int padding(int h) {
        return (h >>> 9) & 1;
    }

    static int channelMode(int h) {
        return (h >>> 6) & 3;
    }

    static boolean isMpeg1(int h) {
        return versionBits(h) == 3;
    }

    static int sampleRateOf(int h) {
        return SAMPLE_RATE[versionBits(h)][sampleRateIndex(h)];
    }

    static int samplesOf(int h) {
        return isMpeg1(h) ? 1152 : 576;
    }

    static int bitrateOf(int h) {
        return (isMpeg1(h) ? BITRATE_V1 : BITRATE_V2)[bitrateIndex(h)] * 1000;
    }

    static int frameLength(int h) {
        int coefficient = isMpeg1(h) ? 144 : 72;
        return coefficient * bitrateOf(h) / sampleRateOf(h) + padding(h);
    }

    static int sideInfoLength(int h) {
        boolean mono = channelMode(h) == 3;
        if (isMpeg1(h)) {
            return mono ? 17 : 32;
        }
        return mono ? 9 : 17;
    }

    /** Offset of the side information (and of a Xing/Info tag's position) from the frame start. */
    static int sideInfoOffset(int h) {
        return 4 + (hasCrc(h) ? 2 : 0);
    }

    /** 0 valid Layer III header; 1 not a header; 2 a header we refuse (other layer, free format). */
    static int check(int h) {
        if ((h >>> 21) != 0x7FF) {
            return 1;
        }
        if (versionBits(h) == 1 || layerBits(h) == 0 || bitrateIndex(h) == 15 || sampleRateIndex(h) == 3
                || (h & 3) == 2) {
            return 1;
        }
        if (layerBits(h) != 1 || bitrateIndex(h) == 0) {
            return 2;
        }
        return 0;
    }

    // --- parsing ---------------------------------------------------------------------------------

    /** Size of an ID3v2 tag at the start of the buffer, or 0. */
    static int id3v2Size(ByteBuffer b) {
        if (b.limit() < 10 || b.get(0) != 'I' || b.get(1) != 'D' || b.get(2) != '3') {
            return 0;
        }
        int size = ((b.get(6) & 0x7F) << 21) | ((b.get(7) & 0x7F) << 14) | ((b.get(8) & 0x7F) << 7)
                | (b.get(9) & 0x7F);
        boolean footer = (b.get(5) & 0x10) != 0;
        return 10 + size + (footer ? 10 : 0);
    }

    private static int headerAt(ByteBuffer b, int pos) {
        if (pos < 0 || pos + 4 > b.limit()) {
            return 0;
        }
        return b.getInt(pos);
    }

    /** A valid Layer III header at pos, followed by two more at the positions its length predicts. */
    private static boolean chainAt(ByteBuffer b, int pos) {
        int p = pos;
        for (int k = 0; k < 3; k++) {
            int h = headerAt(b, p);
            if (check(h) != 0) {
                return false;
            }
            p += frameLength(h);
            if (k < 2 && p + 4 > b.limit()) {
                return false;
            }
        }
        return true;
    }

    public static Mp3Stream parse(ByteBuffer b) {
        int n = b.limit();
        int pos = id3v2Size(b);
        if (pos > n) {
            return unsupported("ID3 tag larger than file");
        }
        int audioStart = pos;
        // the first frame: a chain of three within the first 64 KiB after the tag
        int searchEnd = Math.min(n - 4, pos + 65536);
        int first = -1;
        for (int p = pos; p < searchEnd; p++) {
            if ((b.get(p) & 0xFF) != 0xFF) {
                continue;
            }
            int h = headerAt(b, p);
            int c = check(h);
            if (c == 2 && chainOfAny(b, p)) {
                return unsupported(layerBits(h) != 1 ? "not Layer III" : "free-format bitrate");
            }
            if (c == 0 && chainAt(b, p)) {
                first = p;
                break;
            }
        }
        if (first < 0) {
            return unsupported("no MPEG audio frames");
        }
        int cap = Math.max(16, (int) ((long) (n - first) / 384));
        int[] offset = new int[cap];
        int[] length = new int[cap];
        int[] header = new int[cap];
        int[] mdb = new int[cap];
        int[] dataBytes = new int[cap];
        boolean[] fill = new boolean[cap];
        int count = 0;
        long junk = 0;
        pos = first;
        int end = first;
        while (pos + 4 <= n) {
            int h = headerAt(b, pos);
            int c = check(h);
            if (c == 2) {
                return unsupported("mixed layers or free-format frames");
            }
            int len = c == 0 ? frameLength(h) : 0;
            if (c != 0 || pos + len > n) {
                if (c == 0) {
                    break; // truncated last frame: kept as trailing bytes
                }
                int next = resync(b, pos + 1);
                if (next < 0) {
                    break;
                }
                junk += next - pos;
                pos = next;
                continue;
            }
            if (count == cap) {
                cap = cap * 3 / 2 + 16;
                offset = Arrays.copyOf(offset, cap);
                length = Arrays.copyOf(length, cap);
                header = Arrays.copyOf(header, cap);
                mdb = Arrays.copyOf(mdb, cap);
                dataBytes = Arrays.copyOf(dataBytes, cap);
                fill = Arrays.copyOf(fill, cap);
            }
            offset[count] = pos;
            length[count] = len;
            header[count] = h;
            int s = pos + sideInfoOffset(h);
            if (s + 2 <= n) {
                int v = ((b.get(s) & 0xFF) << 8) | (b.get(s + 1) & 0xFF);
                mdb[count] = isMpeg1(h) ? v >>> 7 : v >>> 8;
            }
            if (s + sideInfoLength(h) <= n) {
                dataBytes[count] = (mainDataBits(b, s, h) + 7) / 8;
            }
            fill[count] = hasFiller(b, pos + 4, pos + len);
            count++;
            pos += len;
            end = pos;
        }
        if (count == 0) {
            return unsupported("no MPEG audio frames");
        }
        int info = XingTag.isInfoFrame(b, offset[0], header[0], length[0]) ? 0 : -1;
        if (info < 0 && XingTag.isVbriFrame(b, offset[0], length[0])) {
            return unsupported("VBRI header");
        }
        return new Mp3Stream(null, audioStart, end, count, offset, length, header, mdb, dataBytes, fill, info,
                junk);
    }

    private static boolean hasFiller(ByteBuffer b, int from, int to) {
        for (int p = from; p + 4 <= to; p++) {
            int v = b.getInt(p);
            if (v == 0x55555555 || v == 0x4C414D45) { // "UUUU", "LAME"
                return true;
            }
        }
        return false;
    }

    /** Sum of part2_3_length over the frame's granules and channels. */
    static int mainDataBits(ByteBuffer b, int sideInfo, int h) {
        boolean mono = channelMode(h) == 3;
        int channels = mono ? 1 : 2;
        int bit;
        int granules;
        int block;
        if (isMpeg1(h)) {
            bit = mono ? 18 : 20;
            granules = 2;
            block = 59;
        } else {
            bit = mono ? 9 : 10;
            granules = 1;
            block = 63;
        }
        int sum = 0;
        for (int g = 0; g < granules * channels; g++) {
            sum += bits(b, sideInfo, bit, 12);
            bit += block;
        }
        return sum;
    }

    private static int bits(ByteBuffer b, int base, int bit, int count) {
        int v = 0;
        for (int k = 0; k < count; k++) {
            int p = bit + k;
            v = (v << 1) | ((b.get(base + p / 8) >>> (7 - p % 8)) & 1);
        }
        return v;
    }

    private static boolean chainOfAny(ByteBuffer b, int pos) {
        int h = headerAt(b, pos);
        if (bitrateIndex(h) == 0) {
            return true; // free format: length unknown; a sync with this header is enough to refuse
        }
        int len = layerBits(h) == 3
                ? (12 * ((isMpeg1(h) ? L1[bitrateIndex(h)] : L1V2[bitrateIndex(h)]) * 1000)
                        / sampleRateOf(h) + padding(h)) * 4
                : 144 * (isMpeg1(h) ? L2[bitrateIndex(h)] : BITRATE_V2[bitrateIndex(h)]) * 1000
                        / sampleRateOf(h) + padding(h);
        int h2 = headerAt(b, pos + len);
        return (h2 >>> 21) == 0x7FF && layerBits(h2) == layerBits(h);
    }

    private static final int[] L1 = {0, 32, 64, 96, 128, 160, 192, 224, 256, 288, 320, 352, 384, 416, 448};
    private static final int[] L1V2 = {0, 32, 48, 56, 64, 80, 96, 112, 128, 144, 160, 176, 192, 224, 256};
    private static final int[] L2 = {0, 32, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384};

    /** The next position with a chain of three frames, or -1 (end of audio: tags or junk). */
    private static int resync(ByteBuffer b, int from) {
        int n = b.limit();
        for (int p = from; p + 4 <= n; p++) {
            if ((b.get(p) & 0xFF) == 0xFF && chainAt(b, p)) {
                return p;
            }
        }
        return -1;
    }
}
