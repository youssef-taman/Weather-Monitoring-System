package org.example.bitcask;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.zip.CRC32C;

final class RecordCodec {

    static final int CHECKSUM_BYTES = Integer.BYTES;
    static final int SEQUENCE_BYTES = Long.BYTES;
    static final int KEY_SIZE_BYTES = Integer.BYTES;
    static final int VALUE_SIZE_BYTES = Integer.BYTES;
    static final int FLAGS_BYTES = Byte.BYTES;

    static final int CHECKSUM_OFFSET = 0;
    static final int BODY_OFFSET = CHECKSUM_OFFSET + CHECKSUM_BYTES;
    static final int SEQUENCE_OFFSET = BODY_OFFSET;
    static final int KEY_SIZE_OFFSET = SEQUENCE_OFFSET + SEQUENCE_BYTES;
    static final int VALUE_SIZE_OFFSET = KEY_SIZE_OFFSET + KEY_SIZE_BYTES;
    static final int FLAGS_OFFSET = VALUE_SIZE_OFFSET + VALUE_SIZE_BYTES;
    static final int KEY_OFFSET = FLAGS_OFFSET + FLAGS_BYTES;
    static final int RECORD_HEADER_BYTES = KEY_OFFSET;

    private RecordCodec() {
    }

    static byte[] encode(Record record) {
        byte[] keyBytes = record.key().getBytes(StandardCharsets.UTF_8);
        byte[] valueBytes = record.value().getBytes(StandardCharsets.UTF_8);
        int totalLength = Math.toIntExact(recordLength(keyBytes.length, valueBytes.length));
        ByteBuffer buffer = ByteBuffer.allocate(totalLength).order(ByteOrder.BIG_ENDIAN);
        buffer.putLong(SEQUENCE_OFFSET, record.sequence());
        buffer.putInt(KEY_SIZE_OFFSET, keyBytes.length);
        buffer.putInt(VALUE_SIZE_OFFSET, valueBytes.length);
        buffer.put(FLAGS_OFFSET, (byte) record.flags());
        buffer.position(KEY_OFFSET);
        buffer.put(keyBytes);
        buffer.put(valueBytes);
        byte[] encoded = buffer.array();
        buffer.putInt(CHECKSUM_OFFSET, checksum(encoded));
        return encoded;
    }

    static Record decode(byte[] encoded) throws RecordDecodeException {
        if (encoded == null || encoded.length < RECORD_HEADER_BYTES) {
            throw new RecordDecodeException("incomplete record header");
        }
        ByteBuffer buffer = ByteBuffer.wrap(encoded).order(ByteOrder.BIG_ENDIAN);
        int storedChecksum = buffer.getInt(CHECKSUM_OFFSET);
        long sequence = buffer.getLong(SEQUENCE_OFFSET);
        int keySize = buffer.getInt(KEY_SIZE_OFFSET);
        int valueSize = buffer.getInt(VALUE_SIZE_OFFSET);
        int flags = Byte.toUnsignedInt(buffer.get(FLAGS_OFFSET));
        if (keySize < 0 || valueSize < 0) {
            throw new RecordDecodeException("negative record field size");
        }
        if (recordLength(keySize, valueSize) != encoded.length) {
            throw new RecordDecodeException("record length mismatch");
        }
        if (checksum(encoded) != storedChecksum) {
            throw new RecordDecodeException("record checksum mismatch");
        }
        String key = new String(encoded, KEY_OFFSET, keySize, StandardCharsets.UTF_8);
        String value = new String(encoded, KEY_OFFSET + keySize, valueSize, StandardCharsets.UTF_8);
        return new Record(key, value, sequence, flags);
    }

    private static long recordLength(int keyByteLength, int valueByteLength) {
        return (long) RECORD_HEADER_BYTES + keyByteLength + valueByteLength;
    }

    private static int checksum(byte[] encoded) {
        CRC32C crc = new CRC32C();
        crc.update(encoded, BODY_OFFSET, encoded.length - BODY_OFFSET);
        return (int) crc.getValue();
    }
}
