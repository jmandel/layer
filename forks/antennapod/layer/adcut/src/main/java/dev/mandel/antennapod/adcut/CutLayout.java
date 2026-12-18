package dev.mandel.antennapod.adcut;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.WritableByteChannel;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The bytes of a file with a plan's spans removed, as a list of pieces: a few rewritten
 * bytes (the ID3 tag with its length frame, the Xing/Info frame) and ranges of the original
 * file (the kept frames, the trailing tags). {@link AdRemover} writes them out to a file; a
 * streamed episode is served from them directly, so both paths produce the same bytes.
 */
public final class CutLayout {
    /** Reads bytes of the original file. */
    public interface Source {
        void readFully(long position, byte[] dst, int off, int len) throws IOException;
    }

    private final long[] start;
    private final byte[][] literal;
    private final long[] sourceStart;
    public final long length;

    private CutLayout(List<Object> pieces, List<long[]> ranges) {
        int n = pieces.size();
        start = new long[n + 1];
        literal = new byte[n][];
        sourceStart = new long[n];
        long pos = 0;
        for (int k = 0; k < n; k++) {
            start[k] = pos;
            Object p = pieces.get(k);
            if (p instanceof byte[]) {
                literal[k] = (byte[]) p;
                pos += literal[k].length;
            } else {
                long[] r = ranges.get((Integer) p);
                sourceStart[k] = r[0];
                pos += r[1] - r[0];
            }
        }
        start[n] = pos;
        length = pos;
    }

    /** The layout of [b] (parsed as [s]) without the plan's spans. */
    public static CutLayout of(ByteBuffer b, Mp3Stream s, InsertedAudio.Plan plan) {
        List<Object> pieces = new ArrayList<>();
        List<long[]> ranges = new ArrayList<>();
        boolean[] drop = new boolean[s.count];
        for (InsertedAudio.Span x : plan.cut) {
            for (int i = x.startFrame; i < x.endFrame; i++) {
                drop[i] = true;
            }
        }
        byte[] head = new byte[s.audioStart];
        ByteBuffer tag = b.duplicate();
        tag.position(0);
        tag.get(head);
        Id3.setLength(head, Math.round(1000 * (plan.totalSeconds - plan.cutSeconds())));
        pieces.add(head);
        int from = s.infoFrame == 0 ? 1 : 0;
        if (s.infoFrame == 0) {
            int kept = 0;
            long pos = s.end(0) - s.start(0);
            long[] ends = new long[s.count];
            for (int i = 1; i < s.count; i++) {
                if (!drop[i]) {
                    pos += s.end(i) - s.start(i);
                    ends[kept++] = pos;
                }
            }
            byte[] info = new byte[s.end(0) - s.start(0)];
            ByteBuffer src = b.duplicate();
            src.position(s.start(0));
            src.get(info);
            XingTag.rewrite(info, s.offset(0) - s.start(0), s.header(0), kept,
                    Arrays.copyOf(ends, kept), pos);
            pieces.add(info);
        }
        int runStart = -1;
        for (int i = from; i <= s.count; i++) {
            boolean keep = i < s.count && !drop[i];
            if (keep && runStart < 0) {
                runStart = i;
            } else if (!keep && runStart >= 0) {
                addRange(pieces, ranges, s.start(runStart), s.end(i - 1));
                runStart = -1;
            }
        }
        addRange(pieces, ranges, s.audioEnd, b.limit());
        return new CutLayout(pieces, ranges);
    }

    private static void addRange(List<Object> pieces, List<long[]> ranges, long from, long to) {
        if (to > from) {
            pieces.add(ranges.size());
            ranges.add(new long[] {from, to});
        }
    }

    /** Writes the layout, taking the original bytes from [b]. */
    void write(ByteBuffer b, WritableByteChannel out) throws IOException {
        for (int k = 0; k < literal.length; k++) {
            if (literal[k] != null) {
                out.write(ByteBuffer.wrap(literal[k]));
            } else {
                ByteBuffer d = b.duplicate();
                d.limit((int) (sourceStart[k] + start[k + 1] - start[k]));
                d.position((int) sourceStart[k]);
                while (d.hasRemaining()) {
                    out.write(d);
                }
            }
        }
    }

    /**
     * Copies up to [len] bytes from position [pos] of the cut file into [dst]; returns the number
     * copied, -1 at the end.
     */
    public int read(long pos, byte[] dst, int off, int len, Source source) throws IOException {
        if (pos >= length) {
            return -1;
        }
        int k = Arrays.binarySearch(start, pos);
        if (k < 0) {
            k = -k - 2;
        }
        while (start[k + 1] == start[k]) {
            k++;
        }
        long inPiece = pos - start[k];
        int n = (int) Math.min(len, start[k + 1] - pos);
        if (literal[k] != null) {
            System.arraycopy(literal[k], (int) inPiece, dst, off, n);
        } else {
            source.readFully(sourceStart[k] + inPiece, dst, off, n);
        }
        return n;
    }
}
