package dev.mandel.antennapod.adcut;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;

/**
 * Command line for measuring the heuristic on downloaded files:
 * {@code [--stream-only] FILE...} prints (--stream-only skips the ID3 check) the plan per file; {@code cut IN OUT} writes the result.
 */
public final class Main {
    private Main() {
    }

    private static MappedByteBuffer map(String path) throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(path, "r"); FileChannel ch = raf.getChannel()) {
            return ch.map(FileChannel.MapMode.READ_ONLY, 0, ch.size());
        }
    }

    public static void main(String[] args) throws Exception {
        InsertedAudio.Rules rules = new InsertedAudio.Rules();
        if (args.length == 3 && args[0].equals("cut")) {
            try (RandomAccessFile raf = new RandomAccessFile(args[1], "r"); FileChannel ch = raf.getChannel();
                 FileOutputStream out = new FileOutputStream(args[2])) {
                MappedByteBuffer b = ch.map(FileChannel.MapMode.READ_ONLY, 0, ch.size());
                InsertedAudio.Plan plan = AdRemover.analyze(b, rules);
                System.out.println(plan);
                if (!plan.cut.isEmpty()) {
                    AdRemover.write(b, Mp3Stream.parse(b), plan, out.getChannel());
                }
            }
            return;
        }
        boolean streamOnly = args.length > 0 && args[0].equals("--stream-only");
        for (String a : args) {
            if (a.startsWith("--")) {
                continue;
            }
            InsertedAudio.Plan plan = streamOnly
                    ? InsertedAudio.analyze(Mp3Stream.parse(map(a)), rules) : AdRemover.analyze(new File(a), rules);
            System.out.println(a + ": " + plan);
        }
    }
}
