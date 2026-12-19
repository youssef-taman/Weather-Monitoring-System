package org.example.bitcask;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BitCaskTest {

    private static final String KEY_A = "key-a";
    private static final String VALUE_A = "value-a";

    @TempDir
    Path tempDir;

    @Test
    void recordRoundTripPreservesKeyValueSequenceAndFlags() throws Exception {
        for (int flags : new int[]{Record.FLAG_NONE, Record.FLAG_TOMBSTONE}) {
            Record original = new Record("key", flags == Record.FLAG_NONE ? "value" : "", 42L, flags);
            byte[] encoded = RecordCodec.encode(original);
            Record decoded = RecordCodec.decode(encoded);
            assertEquals("key", decoded.key());
            assertEquals(flags == Record.FLAG_NONE ? "value" : "", decoded.value());
            assertEquals(42L, decoded.sequence());
            assertEquals(flags, decoded.flags());
        }
    }

    @Test
    void emptyDirectoryCreatesInitialSegment() throws Exception {
        Path storeDir = tempDir.resolve("store");
        try (BitCask store = open(storeDir, 1024)) {
            assertTrue(Files.isDirectory(storeDir));
            assertEquals(Set.of("0.data"), dataFileNames(storeDir));
            assertValidHeader(storeDir.resolve("0.data"));
        }
    }

    @Test
    void putThenGetReturnsValue() throws Exception {
        Path storeDir = tempDir.resolve("store");
        try (BitCask store = open(storeDir, 1024)) {
            store.put("station-1", "reading-1");
            assertEquals(Optional.of("reading-1"), store.get("station-1"));
        }
    }

    @Test
    void overwriteReturnsLatestValueWithoutTimestampSleeps() throws Exception {
        Path storeDir = tempDir.resolve("store");
        try (BitCask store = open(storeDir, 1024)) {
            store.put("station-1", "first");
            store.put("station-1", "second");
            assertEquals(Optional.of("second"), store.get("station-1"));
        }
    }

    @Test
    void missingKeyReturnsEmpty() throws Exception {
        Path storeDir = tempDir.resolve("store");
        try (BitCask store = open(storeDir, 1024)) {
            assertEquals(Optional.empty(), store.get("missing"));
        }
    }

    @Test
    void keysReturnsStoredKeys() throws Exception {
        Path storeDir = tempDir.resolve("store");
        try (BitCask store = open(storeDir, 1024)) {
            store.put("a", "1");
            store.put("b", "2");
            store.put("c", "3");
            assertEquals(Set.of("a", "b", "c"), store.keys());
        }
    }

    @Test
    void foldAccumulatesAllPairs() throws Exception {
        Path storeDir = tempDir.resolve("store");
        try (BitCask store = open(storeDir, 1024)) {
            store.put("a", "1");
            store.put("b", "2");
            store.put("c", "3");
            Map<String, String> collected = store.fold((key, value, acc) -> {
                acc.put(key, value);
                return acc;
            }, new HashMap<String, String>());
            assertEquals(Map.of("a", "1", "b", "2", "c", "3"), collected);
        }
    }

    @Test
    void reopenRestoresKeysAndValues() throws Exception {
        Path storeDir = tempDir.resolve("store");
        try (BitCask store = open(storeDir, 1024)) {
            store.put("a", "1");
            store.put("b", "2");
        }
        try (BitCask store = open(storeDir, 1024)) {
            assertEquals(Optional.of("1"), store.get("a"));
            assertEquals(Optional.of("2"), store.get("b"));
            assertEquals(Set.of("a", "b"), store.keys());
        }
    }

    @Test
    void reopenReusesActiveSegmentInsteadOfCreatingEmptyFile() throws Exception {
        Path storeDir = tempDir.resolve("store");
        try (BitCask store = open(storeDir, 1024)) {
            store.put("a", "1");
        }
        Path active = storeDir.resolve("0.data");
        long sizeBeforeReopen = Files.size(active);
        try (BitCask store = open(storeDir, 1024)) {
            assertEquals(Set.of("0.data"), dataFileNames(storeDir));
            assertEquals(sizeBeforeReopen, Files.size(active));
            assertEquals(Optional.of("1"), store.get("a"));
            store.put("b", "2");
            assertEquals(Set.of("0.data"), dataFileNames(storeDir));
            assertTrue(Files.size(active) > sizeBeforeReopen);
        }
    }

    @Test
    void incompleteActiveTailIsTruncatedOnOpen() throws Exception {
        Path storeDir = tempDir.resolve("store");
        try (BitCask store = open(storeDir, 4096)) {
            store.put("a", "1");
            store.put("b", "2");
        }
        Path active = storeDir.resolve("0.data");
        long validSize = Files.size(active);
        byte[] completeRecord = RecordCodec.encode(new Record("c", "3", 2L, Record.FLAG_NONE));
        int partialLength = Math.min(completeRecord.length - 1,
                RecordCodec.RECORD_HEADER_BYTES + 3);
        Files.write(active, Arrays.copyOf(completeRecord, partialLength), StandardOpenOption.APPEND);
        assertTrue(Files.size(active) > validSize);
        try (BitCask store = open(storeDir, 4096)) {
            assertEquals(Optional.of("1"), store.get("a"));
            assertEquals(Optional.of("2"), store.get("b"));
            assertEquals(Optional.empty(), store.get("c"));
            assertEquals(validSize, Files.size(active));
            store.put("d", "4");
            assertEquals(Optional.of("4"), store.get("d"));
        }
    }

    @Test
    void rotationCreatesNewSegmentAtSizeLimit() throws Exception {
        Path storeDir = tempDir.resolve("store");
        int recordSize = RecordCodec.encode(new Record(KEY_A, VALUE_A, 0L, Record.FLAG_NONE)).length;
        long limit = SegmentHeader.HEADER_BYTES + recordSize;
        try (BitCask store = open(storeDir, limit)) {
            store.put(KEY_A, VALUE_A);
            assertEquals(Set.of("0.data"), dataFileNames(storeDir));
            assertEquals(Optional.of(VALUE_A), store.get(KEY_A));
            store.put("key-b", "value-b");
            assertEquals(Set.of("0.data", "1.data"), dataFileNames(storeDir));
            assertEquals(Optional.of(VALUE_A), store.get(KEY_A));
            assertEquals(Optional.of("value-b"), store.get("key-b"));
        }
    }

    @Test
    void reopenAfterRotationRestoresAllKeys() throws Exception {
        Path storeDir = tempDir.resolve("store");
        int recordSize = RecordCodec.encode(new Record("k1", "v1", 0L, Record.FLAG_NONE)).length;
        long limit = SegmentHeader.HEADER_BYTES + 2L * recordSize;
        Set<String> keys = Set.of("k1", "k2", "k3", "k4", "k5");
        try (BitCask store = open(storeDir, limit)) {
            for (int i = 1; i <= 5; i++) {
                store.put("k" + i, "v" + i);
            }
        }
        Set<String> filesBeforeReopen = dataFileNames(storeDir);
        assertTrue(filesBeforeReopen.size() > 1);
        try (BitCask store = open(storeDir, limit)) {
            assertEquals(filesBeforeReopen, dataFileNames(storeDir));
            assertEquals(keys, store.keys());
            for (int i = 1; i <= 5; i++) {
                assertEquals(Optional.of("v" + i), store.get("k" + i));
            }
        }
    }

    @Test
    void logicalSequenceContinuesIncreasingAfterReopen() throws Exception {
        Path storeDir = tempDir.resolve("store");
        try (BitCask store = open(storeDir, 4096)) {
            store.put("a", "1");
        }
        List<Record> beforeReopen = readRecords(storeDir.resolve("0.data"));
        assertEquals(0L, beforeReopen.get(0).sequence());
        try (BitCask store = open(storeDir, 4096)) {
            store.put("b", "2");
        }
        List<Record> afterReopen = readRecords(storeDir.resolve("0.data"));
        assertEquals(2, afterReopen.size());
        assertEquals(0L, afterReopen.get(0).sequence());
        assertTrue(afterReopen.get(1).sequence() > afterReopen.get(0).sequence());
    }

    @Test
    void recordLargerThanSegmentLimitGetsItsOwnSegment() throws Exception {
        long limit = 64;
        String bigValue = "x".repeat(200);
        int bigRecordSize = RecordCodec.encode(
                new Record("big", bigValue, 0L, Record.FLAG_NONE)).length;
        assertTrue(bigRecordSize > limit);

        Path storeDir = tempDir.resolve("store");
        try (BitCask store = open(storeDir, limit)) {
            store.put(KEY_A, VALUE_A);
            store.put("big", bigValue);
            assertEquals(Set.of("0.data", "1.data"), dataFileNames(storeDir));
            List<Record> ownSegment = readRecords(storeDir.resolve("1.data"));
            assertEquals(1, ownSegment.size());
            assertEquals("big", ownSegment.get(0).key());
            assertEquals(bigValue, ownSegment.get(0).value());

            store.put("key-b", "value-b");
            assertEquals(Set.of("0.data", "1.data", "2.data"), dataFileNames(storeDir));
            List<Record> nextSegment = readRecords(storeDir.resolve("2.data"));
            assertEquals(1, nextSegment.size());
            assertEquals("key-b", nextSegment.get(0).key());
        }

        Path freshStoreDir = tempDir.resolve("fresh-store");
        try (BitCask store = open(freshStoreDir, limit)) {
            store.put("big", bigValue);
            assertEquals(Set.of("0.data"), dataFileNames(freshStoreDir));
            assertEquals(1, readRecords(freshStoreDir.resolve("0.data")).size());
            store.put("a", "b");
            assertEquals(Set.of("0.data", "1.data"), dataFileNames(freshStoreDir));
        }
    }

    @Test
    void closeIsIdempotent() throws Exception {
        Path storeDir = tempDir.resolve("store");
        BitCask store = open(storeDir, 1024);
        store.put("a", "1");
        store.close();
        store.close();
        assertThrows(IllegalStateException.class, () -> store.get("a"));
    }

    private BitCask open(Path directory, long maxSegmentBytes) throws IOException {
        return BitCask.open(directory, new BitCaskOptions(
                false, false, maxSegmentBytes, Duration.ZERO, 0.5));
    }

    private static Set<String> dataFileNames(Path directory) throws IOException {
        try (Stream<Path> files = Files.list(directory)) {
            return files.map(path -> path.getFileName().toString())
                    .filter(name -> name.endsWith(SegmentFile.DATA_EXTENSION))
                    .collect(Collectors.toSet());
        }
    }

    private static void assertValidHeader(Path dataFile) throws IOException {
        SegmentHeader.validate(Files.readAllBytes(dataFile));
    }

    private static List<Record> readRecords(Path dataFile) throws IOException {
        byte[] bytes = Files.readAllBytes(dataFile);
        SegmentHeader.validate(bytes);
        List<Record> records = new ArrayList<>();
        ByteBuffer buffer = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN);
        int position = SegmentHeader.HEADER_BYTES;
        while (bytes.length - position >= RecordCodec.RECORD_HEADER_BYTES) {
            int keySize = buffer.getInt(position + RecordCodec.KEY_SIZE_OFFSET);
            int valueSize = buffer.getInt(position + RecordCodec.VALUE_SIZE_OFFSET);
            int totalLength = RecordCodec.RECORD_HEADER_BYTES + keySize + valueSize;
            byte[] encoded = Arrays.copyOfRange(bytes, position, position + totalLength);
            records.add(RecordCodec.decode(encoded));
            position += totalLength;
        }
        return records;
    }
}
