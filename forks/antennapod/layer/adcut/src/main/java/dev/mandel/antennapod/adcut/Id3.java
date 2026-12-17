package dev.mandel.antennapod.adcut;

import java.nio.ByteBuffer;

/** Looks through an ID3v2 tag for frames that hold times into the audio. */
final class Id3 {
    private Id3() {
    }

    /** The id of a chapter, table-of-contents, length or synced-lyrics frame, or null. */
    static String timeDependentFrame(ByteBuffer b) {
        int size = Mp3Stream.id3v2Size(b);
        if (size == 0) {
            return null;
        }
        int version = b.get(3);
        int flags = b.get(5);
        int end = Math.min(size, b.limit());
        int p = 10;
        if ((flags & 0x40) != 0 && version >= 3 && p + 4 <= end) {
            int ext = version == 4 ? syncsafe(b, p) : b.getInt(p) + 4;
            p += ext;
        }
        int idLength = version == 2 ? 3 : 4;
        int headerLength = version == 2 ? 6 : 10;
        while (p + headerLength <= end) {
            if (b.get(p) == 0) {
                break;
            }
            StringBuilder id = new StringBuilder();
            for (int k = 0; k < idLength; k++) {
                id.append((char) (b.get(p + k) & 0xFF));
            }
            int len;
            if (version == 2) {
                len = ((b.get(p + 3) & 0xFF) << 16) | ((b.get(p + 4) & 0xFF) << 8) | (b.get(p + 5) & 0xFF);
            } else if (version == 4) {
                len = syncsafe(b, p + 4);
            } else {
                len = b.getInt(p + 4);
            }
            String s = id.toString();
            if (s.equals("CHAP") || s.equals("CTOC") || s.equals("TLEN") || s.equals("TLE")
                    || s.equals("SYLT") || s.equals("SLT") || s.equals("ETCO") || s.equals("ETC")) {
                return s;
            }
            if (len < 0) {
                break;
            }
            p += headerLength + len;
        }
        return null;
    }

    private static int syncsafe(ByteBuffer b, int p) {
        return ((b.get(p) & 0x7F) << 21) | ((b.get(p + 1) & 0x7F) << 14) | ((b.get(p + 2) & 0x7F) << 7)
                | (b.get(p + 3) & 0x7F);
    }
}
