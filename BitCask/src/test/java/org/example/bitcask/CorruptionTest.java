package org.example.bitcask;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CorruptionTest {

    @TempDir
    Path tempDir;

    @Test
    void corruptRecordRaisesCorruptRecordExceptionOnRead() throws Exception {
        Path storeDir = tempDir.resolve("store");
        try (BitCask store = TestSupport.open(storeDir, 4096)) {
            store.put("a", "1");
            store.put("b", "2");
            Path dataFile = storeDir.resolve("0.data");
            List<TestSupport.RecordSpan> spans = TestSupport.recordSpans(dataFile);
            TestSupport.RecordSpan first = spans.get(0);
            TestSupport.flipByte(dataFile, first.offset() + first.length() - 1);
            CorruptRecordException failure = assertThrows(CorruptRecordException.class,
                    () -> store.get("a"));
            assertEquals(0L, failure.segmentId());
            assertEquals(first.offset(), failure.offset());
            assertEquals(Optional.of("2"), store.get("b"));
            assertThrows(CorruptRecordException.class,
                    () -> store.fold((key, value, accumulator) -> accumulator, ""));
        }
    }

    @Test
    void corruptActiveTailIsTruncatedOnOpen() throws Exception {
        Path storeDir = tempDir.resolve("store");
        try (BitCask store = TestSupport.open(storeDir, 4096)) {
            store.put("a", "1");
            store.put("b", "2");
        }
        Path dataFile = storeDir.resolve("0.data");
        List<TestSupport.RecordSpan> spans = TestSupport.recordSpans(dataFile);
        long validSize = spans.get(1).offset();
        TestSupport.flipByte(dataFile, Files.size(dataFile) - 1);
        try (BitCask store = TestSupport.open(storeDir, 4096)) {
            assertEquals(Optional.of("1"), store.get("a"));
            assertEquals(Optional.empty(), store.get("b"));
            assertEquals(validSize, Files.size(dataFile));
            store.put("c", "3");
        }
        try (BitCask store = TestSupport.open(storeDir, 4096)) {
            assertEquals(Optional.of("3"), store.get("c"));
        }
    }

    @Test
    void corruptSealedTailKeepsValidPrefix() throws Exception {
        Path storeDir = tempDir.resolve("store");
        long limit = SegmentHeader.HEADER_BYTES + 2L * recordLength("k1", "v1");
        try (BitCask store = TestSupport.open(storeDir, limit)) {
            for (int i = 1; i <= 5; i++) {
                store.put("k" + i, "v" + i);
            }
        }
        Path sealed = storeDir.resolve("0.data");
        long sealedSize = Files.size(sealed);
        List<TestSupport.RecordSpan> spans = TestSupport.recordSpans(sealed);
        assertEquals(2, spans.size());
        TestSupport.RecordSpan last = spans.get(spans.size() - 1);
        TestSupport.flipByte(sealed, last.offset() + last.length() - 1);
        try (BitCask store = TestSupport.open(storeDir, limit)) {
            assertEquals(Optional.of("v1"), store.get("k1"));
            assertEquals(Optional.empty(), store.get("k2"));
            assertEquals(Optional.of("v3"), store.get("k3"));
            assertEquals(Optional.of("v4"), store.get("k4"));
            assertEquals(Optional.of("v5"), store.get("k5"));
            assertEquals(sealedSize, Files.size(sealed));
            store.put("k6", "v6");
        }
        try (BitCask store = TestSupport.open(storeDir, limit)) {
            assertEquals(Optional.of("v1"), store.get("k1"));
            assertEquals(Optional.empty(), store.get("k2"));
            assertEquals(Optional.of("v6"), store.get("k6"));
            assertEquals(sealedSize, Files.size(sealed));
        }
    }

    @Test
    void interruptedRotationHeaderIsRepaired() throws Exception {
        Path storeDir = tempDir.resolve("store");
        long limit = SegmentHeader.HEADER_BYTES + 2L * recordLength("k1", "v1");
        try (BitCask store = TestSupport.open(storeDir, limit)) {
            for (int i = 1; i <= 5; i++) {
                store.put("k" + i, "v" + i);
            }
        }
        List<Long> ids = TestSupport.dataFileIds(storeDir);
        long partialId = ids.get(ids.size() - 1) + 1;
        Path partial = storeDir.resolve(partialId + SegmentFile.DATA_EXTENSION);
        Files.write(partial, new byte[]{'B', 'I', 'T'});
        try (BitCask store = TestSupport.open(storeDir, limit)) {
            SegmentHeader.validate(Files.readAllBytes(partial));
            for (int i = 1; i <= 5; i++) {
                assertEquals(Optional.of("v" + i), store.get("k" + i));
            }
            store.put("k6", "v6");
        }
        try (BitCask store = TestSupport.open(storeDir, limit)) {
            assertEquals(Optional.of("v6"), store.get("k6"));
        }
    }

    @Test
    void invalidHighestSegmentHeaderFailsOpen() throws Exception {
        Path storeDir = tempDir.resolve("store");
        try (BitCask store = TestSupport.open(storeDir, 4096)) {
            store.put("a", "1");
        }
        Files.write(storeDir.resolve("0.data"), new byte[SegmentHeader.HEADER_BYTES]);
        assertThrows(IOException.class, () -> TestSupport.open(storeDir, 4096));
    }

    @Test
    void invalidSealedSegmentHeaderFailsOpen() throws Exception {
        Path storeDir = tempDir.resolve("store");
        long limit = SegmentHeader.HEADER_BYTES + 2L * recordLength("k1", "v1");
        try (BitCask store = TestSupport.open(storeDir, limit)) {
            for (int i = 1; i <= 5; i++) {
                store.put("k" + i, "v" + i);
            }
        }
        Files.write(storeDir.resolve("0.data"), new byte[SegmentHeader.HEADER_BYTES]);
        assertThrows(IOException.class, () -> TestSupport.open(storeDir, limit));
    }

    private static long recordLength(String key, String value) {
        return RecordCodec.encode(new Record(key, value, 0L, Record.FLAG_NONE)).length;
    }
}
