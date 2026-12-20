package org.example.bitcask;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CrashRecoveryTest {

    @TempDir
    Path tempDir;

    @Test
    void syncOnPutTrueSurvivesCrash() throws Exception {
        Path storeDir = tempDir.resolve("store");
        CrashWriter.run(storeDir, "halt-after-puts", 4096, true, 6);
        try (BitCask store = TestSupport.open(storeDir, 4096)) {
            for (int i = 0; i < 6; i++) {
                assertEquals(Optional.of("value-" + i), store.get("key-" + i));
            }
            store.put("after-crash", "ok");
        }
        try (BitCask store = TestSupport.open(storeDir, 4096)) {
            assertEquals(Optional.of("ok"), store.get("after-crash"));
        }
    }

    @Test
    void syncOnPutFalseKeepsRecoverablePrefix() throws Exception {
        Path storeDir = tempDir.resolve("store");
        CrashWriter.run(storeDir, "halt-after-puts", 4096, false, 12);
        Path active = storeDir.resolve("0.data");
        List<TestSupport.RecordSpan> spans = TestSupport.recordSpans(active);
        assertEquals(12, spans.size());
        long lastRecordOffset = spans.get(spans.size() - 1).offset();
        try (FileChannel channel = FileChannel.open(active, StandardOpenOption.WRITE)) {
            channel.truncate(Files.size(active) - 3);
        }
        try (BitCask store = TestSupport.open(storeDir, 4096)) {
            for (int i = 0; i < 11; i++) {
                assertEquals(Optional.of("value-" + i), store.get("key-" + i));
            }
            assertEquals(Optional.empty(), store.get("key-11"));
            assertEquals(lastRecordOffset, Files.size(active));
            store.put("after-crash", "ok");
        }
        try (BitCask store = TestSupport.open(storeDir, 4096)) {
            assertEquals(Optional.of("ok"), store.get("after-crash"));
        }
    }

    @Test
    void crashDuringRotationRecovers() throws Exception {
        Path storeDir = tempDir.resolve("store");
        int puts = 40;
        CrashWriter.run(storeDir, "halt-after-puts", 128, false, puts);
        Set<String> files = TestSupport.dataFileNames(storeDir);
        assertTrue(files.size() > 2);
        try (BitCask store = TestSupport.open(storeDir, 128)) {
            for (int i = 0; i < puts; i++) {
                assertEquals(Optional.of("value-" + i), store.get("key-" + i));
            }
            store.put("post-crash", "ok");
        }
        try (BitCask store = TestSupport.open(storeDir, 128)) {
            assertEquals(Optional.of("ok"), store.get("post-crash"));
        }
    }
}
