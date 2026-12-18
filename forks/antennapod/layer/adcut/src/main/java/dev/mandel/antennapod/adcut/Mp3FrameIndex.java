package dev.mandel.antennapod.adcut;

import java.util.Arrays;

/**
 * Compact append-only index of parsed MP3 frames for incremental analysis and exact VBR/CBR seeking.
 * Writers append sequentially from a single parser thread; readers may query seek positions
 * concurrently without blocking the parser.
 */
public final class Mp3FrameIndex {
    private static final int INITIAL_CAP = 256;

    private volatile int[] offset = new int[INITIAL_CAP];
    private volatile int[] length = new int[INITIAL_CAP];
    private volatile int[] header = new int[INITIAL_CAP];
    private volatile int[] mainDataBegin = new int[INITIAL_CAP];
    private volatile int[] mainDataBytes = new int[INITIAL_CAP];
    private volatile boolean[] filler = new boolean[INITIAL_CAP];
    /** Presentation start time (us) of frame i (audio frames only; info frame has duration 0). */
    private volatile long[] startUs = new long[INITIAL_CAP + 1];
    private volatile double[] startSec = new double[INITIAL_CAP + 1];

    private volatile int count;
    private volatile int infoFrame = -1;
    private volatile double totalSeconds;
    private volatile long totalUs;
    private long totalBitrateSum;
    private volatile int audioFrameCount;

    synchronized void append(int frameOffset, int frameLength, int frameHeader, int mdb, int dataBytes,
                             boolean hasFiller, boolean isInfo) {
        int i = count;
        int[] offArr = offset;
        int[] lenArr = length;
        int[] hdrArr = header;
        int[] mdbArr = mainDataBegin;
        int[] mdbBytesArr = mainDataBytes;
        boolean[] fillArr = filler;
        long[] usArr = startUs;
        double[] secArr = startSec;
        if (i == offArr.length) {
            int cap = offArr.length * 3 / 2 + 16;
            offArr = Arrays.copyOf(offArr, cap);
            lenArr = Arrays.copyOf(lenArr, cap);
            hdrArr = Arrays.copyOf(hdrArr, cap);
            mdbArr = Arrays.copyOf(mdbArr, cap);
            mdbBytesArr = Arrays.copyOf(mdbBytesArr, cap);
            fillArr = Arrays.copyOf(fillArr, cap);
            usArr = Arrays.copyOf(usArr, cap + 1);
            secArr = Arrays.copyOf(secArr, cap + 1);
        }
        offArr[i] = frameOffset;
        lenArr[i] = frameLength;
        hdrArr[i] = frameHeader;
        mdbArr[i] = mdb;
        mdbBytesArr[i] = dataBytes;
        fillArr[i] = hasFiller;
        secArr[i] = totalSeconds;
        usArr[i] = totalUs;
        if (isInfo) {
            infoFrame = i;
        } else {
            double dur = Mp3Stream.samplesOf(frameHeader) / (double) Mp3Stream.sampleRateOf(frameHeader);
            totalSeconds += dur;
            totalUs = Math.round(totalSeconds * 1_000_000.0);
            totalBitrateSum += Mp3Stream.bitrateOf(frameHeader);
            audioFrameCount++;
        }
        secArr[i + 1] = totalSeconds;
        usArr[i + 1] = totalUs;
        offset = offArr;
        length = lenArr;
        header = hdrArr;
        mainDataBegin = mdbArr;
        mainDataBytes = mdbBytesArr;
        filler = fillArr;
        startUs = usArr;
        startSec = secArr;
        count = i + 1; // volatile publish after arrays are populated
    }

    public int count() {
        return count;
    }

    public int audioFrameCount() {
        return audioFrameCount;
    }

    public int infoFrame() {
        return infoFrame;
    }

    public long durationUs() {
        return totalUs;
    }

    public double durationSeconds() {
        return totalSeconds;
    }

    public synchronized double averageBitrateBps() {
        return audioFrameCount > 0 ? (double) totalBitrateSum / audioFrameCount : 0;
    }

    public int firstAudioIndex() {
        return infoFrame == 0 ? 1 : 0;
    }

    public int offsetAt(int i) {
        return offset[i];
    }

    public int lengthAt(int i) {
        return length[i];
    }

    public int headerAt(int i) {
        return header[i];
    }

    public int mainDataBeginAt(int i) {
        return mainDataBegin[i];
    }

    public int mainDataBytesAt(int i) {
        return mainDataBytes[i];
    }

    public boolean fillerAt(int i) {
        return filler[i];
    }

    public double startSecondsAt(int i) {
        return startSec[i];
    }

    public long startUsAt(int i) {
        return startUs[i];
    }

    public int spareBytesAt(int i) {
        int h = header[i];
        int payload = length[i] - Mp3Stream.sideInfoOffset(h) - Mp3Stream.sideInfoLength(h);
        return Math.max(0, payload - mainDataBytes[i]);
    }

    /**
     * Exact byte offset of the audio frame at or immediately before {@code timeUs},
     * or {@code -1} if {@code timeUs} lies beyond the currently indexed prefix.
     */
    public synchronized long findByteOffsetForTimeUs(long timeUs) {
        int first = firstAudioIndex();
        if (count <= first) {
            return -1;
        }
        if (timeUs <= 0) {
            return offset[first];
        }
        if (timeUs > totalUs) {
            return -1;
        }
        int lo = first;
        int hi = count - 1;
        while (lo < hi) {
            int mid = (lo + hi + 1) >>> 1;
            if (startUs[mid] <= timeUs) {
                lo = mid;
            } else {
                hi = mid - 1;
            }
        }
        return offset[lo];
    }

    /**
     * Exact presentation time (us) of the frame at or immediately before {@code byteOffset},
     * or {@code -1} if beyond the indexed prefix.
     */
    public synchronized long findTimeUsForByteOffset(long byteOffset) {
        int first = firstAudioIndex();
        if (count <= first) {
            return -1;
        }
        if (byteOffset <= offset[first]) {
            return 0;
        }
        int last = count - 1;
        if (byteOffset > (long) offset[last] + length[last]) {
            return -1;
        }
        int lo = first;
        int hi = last;
        while (lo < hi) {
            int mid = (lo + hi + 1) >>> 1;
            if (offset[mid] <= byteOffset) {
                lo = mid;
            } else {
                hi = mid - 1;
            }
        }
        return startUs[lo];
    }

    /** Snapshot copy as an {@link Mp3Stream} for exact batch analysis and {@link CutLayout}. */
    synchronized Mp3Stream toMp3Stream(int audioStart, int audioEnd, long junkBytes) {
        if (count == 0) {
            return Mp3Stream.unsupported("no MPEG audio frames");
        }
        return new Mp3Stream(
                null,
                audioStart,
                audioEnd,
                count,
                Arrays.copyOf(offset, count),
                Arrays.copyOf(length, count),
                Arrays.copyOf(header, count),
                Arrays.copyOf(mainDataBegin, count),
                Arrays.copyOf(mainDataBytes, count),
                Arrays.copyOf(filler, count),
                infoFrame,
                junkBytes);
    }
}
