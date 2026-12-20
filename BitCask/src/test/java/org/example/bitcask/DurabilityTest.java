package org.example.bitcask;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Path;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DurabilityTest {

    @TempDir
    Path tempDir;

    @Test
    void syncForcesPendingWrites() throws Exception {
        Path storeDir = tempDir.resolve("store");
        CrashWriter.run(storeDir, "sync-then-halt", 4096, false, 5);
        try (BitCask store = TestSupport.open(storeDir, 4096)) {
            for (int i = 0; i < 5; i++) {
                assertEquals(Optional.of("value-" + i), store.get("key-" + i));
            }
        }
    }

    @Test
    void closeFlushesToDisk() throws Exception {
        Path storeDir = tempDir.resolve("store");
        CrashWriter.run(storeDir, "close-then-halt", 4096, false, 5);
        try (BitCask store = TestSupport.open(storeDir, 4096)) {
            for (int i = 0; i < 5; i++) {
                assertEquals(Optional.of("value-" + i), store.get("key-" + i));
            }
        }
    }

    @Test
    void syncOnClosedStoreFails() throws Exception {
        Path storeDir = tempDir.resolve("store");
        BitCask store = TestSupport.open(storeDir, 4096);
        store.close();
        assertThrows(IllegalStateException.class, store::sync);
    }
}
