package org.example.bitcask;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DeletionTest {

    @TempDir
    Path tempDir;

    @Test
    void deleteHidesKeyFromGetKeysAndFold() throws Exception {
        Path storeDir = tempDir.resolve("store");
        try (BitCask store = TestSupport.open(storeDir, 4096)) {
            store.put("a", "1");
            store.put("b", "2");
            store.delete("a");

            assertEquals(Optional.empty(), store.get("a"));
            assertEquals(Optional.of("2"), store.get("b"));
            assertEquals(Set.of("b"), store.keys());
            Map<String, String> collected = store.fold((key, value, acc) -> {
                acc.put(key, value);
                return acc;
            }, new HashMap<String, String>());
            assertEquals(Map.of("b", "2"), collected);

            List<Record> records = TestSupport.readRecords(storeDir.resolve("0.data"));
            assertEquals(3, records.size());
            Record tombstone = records.get(2);
            assertEquals("a", tombstone.key());
            assertEquals("", tombstone.value());
            assertEquals(Record.FLAG_TOMBSTONE, tombstone.flags());
            assertTrue(tombstone.tombstone());
        }
    }

    @Test
    void deleteMissingKeyIsNoOp() throws Exception {
        Path storeDir = tempDir.resolve("store");
        try (BitCask store = TestSupport.open(storeDir, 4096)) {
            store.put("a", "1");
            Path dataFile = storeDir.resolve("0.data");
            long sizeBefore = Files.size(dataFile);

            store.delete("missing");

            assertEquals(sizeBefore, Files.size(dataFile));
            assertEquals(Optional.empty(), store.get("missing"));
            assertEquals(Set.of("a"), store.keys());
            store.put("b", "2");
            List<Record> records = TestSupport.readRecords(dataFile);
            assertEquals(2, records.size());
            assertEquals(0L, records.get(0).sequence());
            assertEquals(1L, records.get(1).sequence());
        }

        Path alreadyDeletedDir = tempDir.resolve("already-deleted");
        try (BitCask store = TestSupport.open(alreadyDeletedDir, 4096)) {
            store.put("a", "1");
            store.delete("a");
            Path dataFile = alreadyDeletedDir.resolve("0.data");
            long sizeAfterDelete = Files.size(dataFile);

            store.delete("a");

            assertEquals(sizeAfterDelete, Files.size(dataFile));
            assertEquals(Optional.empty(), store.get("a"));
            store.put("b", "2");
            List<Record> records = TestSupport.readRecords(dataFile);
            assertEquals(3, records.size());
            assertEquals(2L, records.get(2).sequence());
        }
    }

    @Test
    void deletePersistsAcrossReopen() throws Exception {
        Path storeDir = tempDir.resolve("store");
        try (BitCask store = TestSupport.open(storeDir, 4096)) {
            store.put("a", "1");
            store.put("b", "2");
            store.delete("a");
        }
        try (BitCask store = TestSupport.open(storeDir, 4096)) {
            assertEquals(Optional.empty(), store.get("a"));
            assertEquals(Optional.of("2"), store.get("b"));
            assertEquals(Set.of("b"), store.keys());
            Map<String, String> collected = store.fold((key, value, acc) -> {
                acc.put(key, value);
                return acc;
            }, new HashMap<String, String>());
            assertEquals(Map.of("b", "2"), collected);
        }
    }

    @Test
    void putAfterDeleteWins() throws Exception {
        Path storeDir = tempDir.resolve("store");
        try (BitCask store = TestSupport.open(storeDir, 4096)) {
            store.put("a", "1");
            store.delete("a");
            store.put("a", "2");

            assertEquals(Optional.of("2"), store.get("a"));
            assertEquals(Set.of("a"), store.keys());
            List<Record> records = TestSupport.readRecords(storeDir.resolve("0.data"));
            assertEquals(3, records.size());
            assertTrue(records.get(1).tombstone());
            assertFalse(records.get(2).tombstone());
        }
        try (BitCask store = TestSupport.open(storeDir, 4096)) {
            assertEquals(Optional.of("2"), store.get("a"));
            assertEquals(Set.of("a"), store.keys());
            Map<String, String> collected = store.fold((key, value, acc) -> {
                acc.put(key, value);
                return acc;
            }, new HashMap<String, String>());
            assertEquals(Map.of("a", "2"), collected);
        }
    }

    @Test
    void tombstoneSequenceWinsOverOlderValue() throws Exception {
        Path tombstoneFirstDir = tempDir.resolve("tombstone-first");
        Files.createDirectories(tombstoneFirstDir);
        TestSupport.writeSegment(tombstoneFirstDir.resolve("0.data"), List.of(
                new Record("k", "", 2L, Record.FLAG_TOMBSTONE),
                new Record("k", "older", 1L, Record.FLAG_NONE)));
        try (BitCask store = TestSupport.open(tombstoneFirstDir, 4096)) {
            assertEquals(Optional.empty(), store.get("k"));
            assertEquals(Set.of(), store.keys());
            Map<String, String> collected = store.fold((key, value, acc) -> {
                acc.put(key, value);
                return acc;
            }, new HashMap<String, String>());
            assertEquals(Map.of(), collected);
            store.put("next", "value");
        }
        List<Record> after = TestSupport.readRecords(tombstoneFirstDir.resolve("0.data"));
        assertEquals(3, after.size());
        assertEquals(3L, after.get(2).sequence());

        Path valueFirstDir = tempDir.resolve("value-first");
        Files.createDirectories(valueFirstDir);
        TestSupport.writeSegment(valueFirstDir.resolve("0.data"), List.of(
                new Record("k", "", 1L, Record.FLAG_TOMBSTONE),
                new Record("k", "newer", 2L, Record.FLAG_NONE)));
        try (BitCask store = TestSupport.open(valueFirstDir, 4096)) {
            assertEquals(Optional.of("newer"), store.get("k"));
            assertEquals(Set.of("k"), store.keys());
        }
    }

    @Test
    void tombstoneSurvivesRotationAndReopen() throws Exception {
        Path storeDir = tempDir.resolve("store");
        long recordLength = RecordCodec.encode(
                new Record("key-a", "value-a", 0L, Record.FLAG_NONE)).length;
        long limit = SegmentHeader.HEADER_BYTES + 2L * recordLength;
        try (BitCask store = TestSupport.open(storeDir, limit)) {
            store.put("key-a", "value-a");
            store.put("key-b", "value-b");
            store.put("key-c", "value-c");
            store.delete("key-a");
            for (char suffix = 'd'; suffix <= 'g'; suffix++) {
                store.put("key-" + suffix, "value-x");
            }
            assertTrue(TestSupport.dataFileIds(storeDir).size() > 1);
            assertEquals(Optional.empty(), store.get("key-a"));
        }
        try (BitCask store = TestSupport.open(storeDir, limit)) {
            assertEquals(Optional.empty(), store.get("key-a"));
            assertEquals(Set.of("key-b", "key-c", "key-d", "key-e", "key-f", "key-g"),
                    store.keys());
            Map<String, String> collected = store.fold((key, value, acc) -> {
                acc.put(key, value);
                return acc;
            }, new HashMap<String, String>());
            assertFalse(collected.containsKey("key-a"));
            assertEquals(Map.of(
                    "key-b", "value-b",
                    "key-c", "value-c",
                    "key-d", "value-x",
                    "key-e", "value-x",
                    "key-f", "value-x",
                    "key-g", "value-x"), collected);
        }
    }
}
