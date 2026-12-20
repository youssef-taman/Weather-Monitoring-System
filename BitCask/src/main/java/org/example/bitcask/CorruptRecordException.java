package org.example.bitcask;

import java.io.IOException;

public final class CorruptRecordException extends IOException {

    private final long segmentId;
    private final long offset;

    CorruptRecordException(long segmentId, long offset, String reason, Throwable cause) {
        super("corrupt record in segment " + segmentId + " at offset " + offset + ": " + reason, cause);
        this.segmentId = segmentId;
        this.offset = offset;
    }

    public long segmentId() {
        return segmentId;
    }

    public long offset() {
        return offset;
    }
}
