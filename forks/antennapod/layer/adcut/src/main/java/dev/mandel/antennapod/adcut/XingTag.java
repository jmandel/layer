package dev.mandel.antennapod.adcut;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * Xing/Info tag in the first frame (frame count, byte count, seek TOC) and the
 * LAME extension's tag CRC. After frames are removed the counts and TOC are
 * rewritten so players compute the right duration and seek positions.
 */
final class XingTag {
    private XingTag() {
    }

    static int tagOffset(int header) {
        return Mp3Stream.sideInfoOffset(header) + Mp3Stream.sideInfoLength(header);
    }

    static boolean isInfoFrame(ByteBuffer b, int frame, int header, int length) {
        int p = frame + tagOffset(header);
        if (p + 8 > frame + length) {
            return false;
        }
        int magic = b.getInt(p);
        return magic == 0x58696E67 || magic == 0x496E666F; // "Xing", "Info"
    }

    static boolean isVbriFrame(ByteBuffer b, int frame, int length) {
        int p = frame + 36;
        return p + 4 <= frame + length && b.getInt(p) == 0x56425249; // "VBRI"
    }

    /** Returns the audio frame count declared in a Xing/Info tag, or -1 if absent. */
    static int frameCount(ByteBuffer b, int frame, int header, int length) {
        int p = frame + tagOffset(header);
        if (p + 12 > frame + length) {
            return -1;
        }
        int magic = b.getInt(p);
        if (magic != 0x58696E67 && magic != 0x496E666F) {
            return -1;
        }
        int flags = b.getInt(p + 4);
        if ((flags & 1) == 0) {
            return -1;
        }
        int frames = b.getInt(p + 8);
        return frames > 0 ? frames : -1;
    }

    /**
     * Rewrites the tag in a copy of the Info frame.
     *
     * @param frame       the Info frame's bytes (modified in place)
     * @param base        where the frame header starts in {@code frame} (junk may precede it)
     * @param audioFrames audio frames kept
     * @param frameEnds   for each kept audio frame, the end offset of its bytes
     *                    counted from the start of the Info frame
     * @param totalBytes  bytes from the start of the Info frame to the end of the last frame
     */
    static void rewrite(byte[] frame, int base, int header, int audioFrames, long[] frameEnds, long totalBytes) {
        ByteBuffer b = ByteBuffer.wrap(frame);
        int p = base + tagOffset(header) + 4;
        int flags = b.getInt(p);
        p += 4;
        if ((flags & 1) != 0) {
            b.putInt(p, audioFrames);
            p += 4;
        }
        if ((flags & 2) != 0) {
            b.putInt(p, (int) totalBytes);
            p += 4;
        }
        if ((flags & 4) != 0) {
            for (int i = 0; i < 100; i++) {
                long frameIndex = (long) i * audioFrames / 100;
                long byteOffset = frameIndex == 0 ? 0 : frameEnds[(int) frameIndex - 1];
                int v = (int) Math.min(255, byteOffset * 256 / Math.max(1, totalBytes));
                frame[p + i] = (byte) v;
            }
            p += 100;
        }
        if ((flags & 8) != 0) {
            p += 4;
        }
        int lame = p;
        if (lame + 36 <= frame.length && isEncoderTag(frame, lame)) {
            int musicLength = lame + 28;
            b.putInt(musicLength, (int) totalBytes);
            int crc = crc16(frame, base, base + 190);
            frame[lame + 34] = (byte) (crc >>> 8);
            frame[lame + 35] = (byte) crc;
        }
    }

    private static boolean isEncoderTag(byte[] f, int p) {
        String s = new String(f, p, 4, StandardCharsets.ISO_8859_1);
        return s.equals("LAME") || s.equals("Lavc") || s.equals("Lavf") || s.startsWith("L3.9");
    }

    /** CRC-16 as LAME computes its tag CRC (polynomial 0x8005, reflected, initial 0). */
    static int crc16(byte[] data, int from, int to) {
        int crc = 0;
        for (int i = from; i < to; i++) {
            crc ^= data[i] & 0xFF;
            for (int k = 0; k < 8; k++) {
                crc = (crc & 1) != 0 ? (crc >>> 1) ^ 0xA001 : crc >>> 1;
            }
        }
        return crc & 0xFFFF;
    }
}
