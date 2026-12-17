package dev.mandel.antennapod.adcut;

import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;

/**
 * Command line for measuring the heuristic on downloaded files:
 * {@code [--expected SECONDS] FILE...} prints the plan per file;
 * {@code [--expected SECONDS] cut IN OUT} also writes the result.
 */
public final class Main {
    private Main() {
    }

    public static void main(String[] args) throws Exception {
        InsertedAudio.Rules rules = new InsertedAudio.Rules();
        int a = 0;
        if (args.length > 1 && args[0].equals("--expected")) {
            rules.expectedSeconds = Double.parseDouble(args[1]);
            a = 2;
        }
        if (args.length == a + 3 && args[a].equals("cut")) {
            try (RandomAccessFile raf = new RandomAccessFile(args[a + 1], "r"); FileChannel ch = raf.getChannel();
                 FileOutputStream out = new FileOutputStream(args[a + 2])) {
                MappedByteBuffer b = ch.map(FileChannel.MapMode.READ_ONLY, 0, ch.size());
                InsertedAudio.Plan plan = AdRemover.analyze(b, rules);
                System.out.println(plan);
                if (!plan.cut.isEmpty()) {
                    AdRemover.write(b, Mp3Stream.parse(b), plan, out.getChannel());
                }
            }
            return;
        }
        for (int k = a; k < args.length; k++) {
            System.out.println(args[k] + ": " + AdRemover.analyze(new File(args[k]), rules));
        }
    }
}
