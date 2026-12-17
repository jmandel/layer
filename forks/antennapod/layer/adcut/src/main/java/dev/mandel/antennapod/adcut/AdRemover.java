package dev.mandel.antennapod.adcut;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.WritableByteChannel;
import java.util.Arrays;
import java.util.Collections;

/**
 * Removes inserted audio from a downloaded MP3 in place: analyses the frames
 * ({@link InsertedAudio}), and if spans are to be cut, copies every other byte
 * (ID3 tag, kept frames, trailing tags) to a temporary file next to it and
 * renames it over the original. Frames are copied, never re-encoded.
 */
public final class AdRemover {
    private AdRemover() {
    }

    public static final class Result {
        public final InsertedAudio.Plan plan;
        public final boolean changed;
        public final long sizeBefore;
        public final long sizeAfter;

        Result(InsertedAudio.Plan plan, boolean changed, long sizeBefore, long sizeAfter) {
            this.plan = plan;
            this.changed = changed;
            this.sizeBefore = sizeBefore;
            this.sizeAfter = sizeAfter;
        }

        @Override
        public String toString() {
            return plan.toString();
        }
    }

    public static InsertedAudio.Plan analyze(File file, InsertedAudio.Rules rules) throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(file, "r"); FileChannel ch = raf.getChannel()) {
            return analyze(map(ch), rules);
        }
    }

    static InsertedAudio.Plan analyze(ByteBuffer b, InsertedAudio.Rules rules) {
        String tagProblem = Id3.timeDependentFrame(b);
        if (tagProblem != null) {
            return new InsertedAudio.Plan(Collections.emptyList(),
                    "ID3 tag has " + tagProblem + " (times would shift)", 0, Collections.emptyList());
        }
        return InsertedAudio.analyze(Mp3Stream.parse(b), rules);
    }

    public static Result process(File file, InsertedAudio.Rules rules) throws IOException {
        long size = file.length();
        if (size > Integer.MAX_VALUE) {
            return new Result(new InsertedAudio.Plan(Collections.emptyList(), "file too large", 0,
                    Collections.emptyList()), false, size, size);
        }
        File tmp = new File(file.getParentFile(), file.getName() + ".adcut.tmp");
        InsertedAudio.Plan plan;
        try (RandomAccessFile raf = new RandomAccessFile(file, "r"); FileChannel ch = raf.getChannel()) {
            MappedByteBuffer b = map(ch);
            plan = analyze(b, rules);
            if (plan.cut.isEmpty()) {
                return new Result(plan, false, size, size);
            }
            Mp3Stream s = Mp3Stream.parse(b);
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                write(b, s, plan, out.getChannel());
                out.getFD().sync();
            }
        } catch (IOException | RuntimeException e) {
            tmp.delete();
            throw e;
        }
        if (!tmp.renameTo(file)) {
            tmp.delete();
            throw new IOException("rename failed: " + tmp);
        }
        return new Result(plan, true, size, file.length());
    }

    /** Writes the file without the plan's spans. */
    static void write(ByteBuffer b, Mp3Stream s, InsertedAudio.Plan plan, WritableByteChannel out)
            throws IOException {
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
        out.write(ByteBuffer.wrap(head));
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
            out.write(ByteBuffer.wrap(info));
        }
        int runStart = -1;
        for (int i = from; i <= s.count; i++) {
            boolean keep = i < s.count && !drop[i];
            if (keep && runStart < 0) {
                runStart = i;
            } else if (!keep && runStart >= 0) {
                out.write(slice(b, s.start(runStart), s.end(i - 1)));
                runStart = -1;
            }
        }
        out.write(slice(b, s.audioEnd, b.limit()));
    }

    private static ByteBuffer slice(ByteBuffer b, int from, int to) {
        ByteBuffer d = b.duplicate();
        d.limit(to);
        d.position(from);
        return d;
    }

    private static MappedByteBuffer map(FileChannel ch) throws IOException {
        return ch.map(FileChannel.MapMode.READ_ONLY, 0, ch.size());
    }
}
