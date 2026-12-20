package org.example.bitcask;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

final class KeyDirectory {

    record Entry(long segmentId, long recordOffset, int recordLength, long sequence, boolean tombstone) {
    }

    private final Map<String, Entry> entries = new HashMap<>();

    Entry get(String key) {
        return entries.get(key);
    }

    void put(String key, Entry entry) {
        entries.put(key, entry);
    }

    Map<String, Entry> copyEntries() {
        return new LinkedHashMap<>(entries);
    }
}
