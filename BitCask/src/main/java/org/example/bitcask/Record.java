package org.example.bitcask;

import java.util.Objects;

final class Record {

    static final int FLAG_NONE = 0;
    static final int FLAG_TOMBSTONE = 1;
    private static final int MAX_FLAGS = 0xFF;

    private final String key;
    private final String value;
    private final long sequence;
    private final int flags;

    Record(String key, String value, long sequence, int flags) {
        this.key = Objects.requireNonNull(key, "key");
        this.value = Objects.requireNonNull(value, "value");
        if (flags < 0 || flags > MAX_FLAGS) {
            throw new IllegalArgumentException("flags must fit in one byte");
        }
        this.sequence = sequence;
        this.flags = flags;
    }

    String key() {
        return key;
    }

    String value() {
        return value;
    }

    long sequence() {
        return sequence;
    }

    int flags() {
        return flags;
    }

    boolean tombstone() {
        return (flags & FLAG_TOMBSTONE) != 0;
    }
}
