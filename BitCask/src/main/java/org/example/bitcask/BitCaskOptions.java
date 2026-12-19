package org.example.bitcask;

import java.time.Duration;

/**
 * Options for opening a {@link BitCask} store.
 *
 * @param readOnly            reject writes when true
 * @param syncOnPut           force a disk sync after every put and delete when true
 * @param maxSegmentBytes     rotate the active segment when an append would exceed this size
 * @param compactionInterval  delay between automatic compaction checks; {@link Duration#ZERO} disables the scheduler
 * @param minGarbageRatio     fraction of stale bytes in sealed segments that triggers automatic compaction
 */
public record BitCaskOptions(
        boolean readOnly,
        boolean syncOnPut,
        long maxSegmentBytes,
        Duration compactionInterval,
        double minGarbageRatio
) {

    public static final long DEFAULT_MAX_SEGMENT_BYTES = 10L * 1024 * 1024;
    public static final Duration DEFAULT_COMPACTION_INTERVAL = Duration.ofMinutes(10);
    public static final double DEFAULT_MIN_GARBAGE_RATIO = 0.5;

    public BitCaskOptions {
        if (maxSegmentBytes <= 0) {
            throw new IllegalArgumentException("maxSegmentBytes must be positive");
        }
        if (compactionInterval == null || compactionInterval.isNegative()) {
            throw new IllegalArgumentException("compactionInterval must be zero or positive");
        }
        if (minGarbageRatio < 0.0 || minGarbageRatio > 1.0) {
            throw new IllegalArgumentException("minGarbageRatio must be between 0 and 1");
        }
    }

    public static BitCaskOptions defaults() {
        return new BitCaskOptions(false, false, DEFAULT_MAX_SEGMENT_BYTES,
                DEFAULT_COMPACTION_INTERVAL, DEFAULT_MIN_GARBAGE_RATIO);
    }
}
