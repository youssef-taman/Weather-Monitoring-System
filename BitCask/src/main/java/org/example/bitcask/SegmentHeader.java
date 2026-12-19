package org.example.bitcask;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

final class SegmentHeader {

    private static final byte[] MAGIC = "BITCASK\0".getBytes(StandardCharsets.US_ASCII);
    private static final int MAGIC_BYTES = MAGIC.length;
    private static final int VERSION_BYTES = Integer.BYTES;
    private static final int VERSION_OFFSET = MAGIC_BYTES;
    static final int VERSION = 1;
    static final int HEADER_BYTES = VERSION_OFFSET + VERSION_BYTES;

    private SegmentHeader() {
    }

    static byte[] encode() {
        return ByteBuffer.allocate(HEADER_BYTES)
                .order(ByteOrder.BIG_ENDIAN)
                .put(MAGIC)
                .putInt(VERSION)
                .array();
    }

    static void validate(byte[] bytes) throws IOException {
        if (bytes == null || bytes.length < HEADER_BYTES) {
            throw new IOException("segment header is incomplete");
        }
        for (int i = 0; i < MAGIC.length; i++) {
            if (bytes[i] != MAGIC[i]) {
                throw new IOException("invalid segment magic");
            }
        }
        int version = ByteBuffer.wrap(bytes, VERSION_OFFSET, VERSION_BYTES)
                .order(ByteOrder.BIG_ENDIAN)
                .getInt();
        if (version != VERSION) {
            throw new IOException("unsupported segment version: " + version);
        }
    }
}
