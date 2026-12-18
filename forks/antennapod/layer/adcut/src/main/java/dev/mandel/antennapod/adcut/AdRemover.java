package dev.mandel.antennapod.adcut;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.WritableByteChannel;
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
        return analyze(b, rules, false);
    }

    /**
     * Analyses {@code b} via {@link StreamingMp3Analyzer} so download and streaming paths execute
     * the exact same parser and rules. Set {@code allowTimeDependentId3} to {@code true} for
     * non-destructive {@link EditMap} playback (where ID3 {@code CHAP}/{@code CTOC} timestamps are
     * preserved on the virtual timeline).
     */
    public static InsertedAudio.Plan analyze(ByteBuffer b, InsertedAudio.Rules rules,
                                             boolean allowTimeDependentId3) {
        StreamingMp3Analyzer analyzer = new StreamingMp3Analyzer(rules, b.limit(), allowTimeDependentId3, false, null);
        ByteBuffer dup = b.duplicate();
        dup.position(0);
        byte[] chunk = new byte[65536];
        while (dup.hasRemaining()) {
            int n = Math.min(chunk.length, dup.remaining());
            dup.get(chunk, 0, n);
            analyzer.append(chunk, 0, n);
        }
        return analyzer.finish();
    }

    /** As {@link #analyze(ByteBuffer, InsertedAudio.Rules)}, with the frames already parsed (or null). */
    static InsertedAudio.Plan analyze(ByteBuffer b, Mp3Stream s, InsertedAudio.Rules rules) {
        if (s == null) {
            return analyze(b, rules, false);
        }
        String tagProblem = Id3.timeDependentFrame(b);
        if (tagProblem != null) {
            return new InsertedAudio.Plan(Collections.emptyList(),
                    "ID3 tag has " + tagProblem + " (times would shift)", 0, Collections.emptyList());
        }
        return InsertedAudio.analyze(s, rules);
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
        CutLayout.of(b, s, plan).write(b, out);
    }

    private static MappedByteBuffer map(FileChannel ch) throws IOException {
        return ch.map(FileChannel.MapMode.READ_ONLY, 0, ch.size());
    }
}
