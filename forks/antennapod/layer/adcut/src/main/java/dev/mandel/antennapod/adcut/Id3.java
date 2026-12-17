package dev.mandel.antennapod.adcut;

import java.nio.ByteBuffer;

/** Looks through an ID3v2 tag for frames that hold times into the audio, and fixes the length frame. */
final class Id3 {
    private Id3() {
    }

    /** The id of a chapter, table-of-contents, event-timing or synced-lyrics frame, or null. */
    static String timeDependentFrame(ByteBuffer b) {
        String[] found = new String[1];
        walk(b, (id, p, headerLength, len) -> {
            if (found[0] == null && (id.equals("CHAP") || id.equals("CTOC") || id.equals("SYLT")
                    || id.equals("SLT") || id.equals("ETCO") || id.equals("ETC"))) {
                found[0] = id;
            }
        });
        return found[0];
    }

    /**
     * Sets the length frame (TLEN, ms) of the tag at the start of [tag] to [ms]: the digits are
     * rewritten in place, zero-padded to the old width. A length frame that can't be rewritten in
     * place (UTF-16 text, or more digits than before) is renamed to an experimental id players
     * ignore. The tag never changes size.
     */
    static void setLength(byte[] tag, long ms) {
        ByteBuffer b = ByteBuffer.wrap(tag);
        walk(b, (id, p, headerLength, len) -> {
            if (!id.equals("TLEN") && !id.equals("TLE")) {
                return;
            }
            int text = p + headerLength;
            int end = text + len;
            if (len < 2 || end > tag.length) {
                return;
            }
            int encoding = tag[text];
            int digitsEnd = end;
            while (digitsEnd > text + 1 && tag[digitsEnd - 1] == 0) {
                digitsEnd--;
            }
            int width = digitsEnd - (text + 1);
            String v = Long.toString(ms);
            if ((encoding == 0 || encoding == 3) && v.length() <= width) {
                for (int k = 0; k < width; k++) {
                    int d = k - (width - v.length());
                    tag[text + 1 + k] = (byte) (d < 0 ? '0' : v.charAt(d));
                }
            } else {
                tag[p] = 'X';
            }
        });
    }

    private interface FrameVisitor {
        void visit(String id, int position, int headerLength, int length);
    }

    private static void walk(ByteBuffer b, FrameVisitor visitor) {
        int size = Mp3Stream.id3v2Size(b);
        if (size == 0) {
            return;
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
            if (len < 0) {
                break;
            }
            visitor.visit(id.toString(), p, headerLength, len);
            p += headerLength + len;
        }
    }

    private static int syncsafe(ByteBuffer b, int p) {
        return ((b.get(p) & 0x7F) << 21) | ((b.get(p + 1) & 0x7F) << 14) | ((b.get(p + 2) & 0x7F) << 7)
                | (b.get(p + 3) & 0x7F);
    }
}
