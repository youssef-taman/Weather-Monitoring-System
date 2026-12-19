package org.example.bitcask;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Optional;
import java.util.Set;

/**
 * A BitCask key/value store.
 *
 * <p>A store is opened with {@link #open(Path, BitCaskOptions)}. A read-write
 * store takes an exclusive lock on its directory; read-only stores share it.
 * Implementations are thread-safe.
 */
public interface BitCask extends Closeable {

    /**
     * Opens an existing store or creates a new one.
     *
     * <p>Opening read-write creates the directory if necessary. Opening
     * read-only requires an existing store.
     *
     * @param directory store directory
     * @param options   open options
     * @return the store handle
     * @throws IOException if the directory cannot be read, written, or locked
     */
    static BitCask open(Path directory, BitCaskOptions options) throws IOException {
        return BitCaskStore.open(directory, options);
    }

    /**
     * Returns the live value for {@code key}, or empty when the key is absent
     * or deleted.
     *
     * @throws IllegalArgumentException if {@code key} is null
     * @throws IllegalStateException    if the store is closed
     * @throws IOException              if the value cannot be read or fails validation
     */
    Optional<String> get(String key) throws IOException;

    /**
     * Stores or replaces the value for {@code key}.
     *
     * @throws IllegalArgumentException if {@code key} or {@code value} is null
     * @throws IllegalStateException    if the store is closed or read-only
     * @throws IOException              if the record cannot be written
     */
    void put(String key, String value) throws IOException;

    /**
     * Deletes {@code key}. Deleting an absent key is a no-op.
     *
     * @throws IllegalArgumentException if {@code key} is null
     * @throws IllegalStateException    if the store is closed or read-only
     * @throws IOException              if the tombstone cannot be written
     */
    void delete(String key) throws IOException;

    /**
     * Returns a snapshot of the live keys. Deleted keys are excluded.
     *
     * @throws IllegalStateException if the store is closed
     */
    Set<String> keys();

    /**
     * Folds over all live key/value pairs in an unspecified order.
     *
     * @param fun         fold function
     * @param accumulator initial accumulator
     * @param <A>         accumulator type
     * @return the final accumulator
     * @throws IllegalArgumentException if {@code fun} is null
     * @throws IllegalStateException    if the store is closed
     * @throws IOException              if a value cannot be read or fails validation
     */
    <A> A fold(FoldFunction<A> fun, A accumulator) throws IOException;

    /**
     * Compacts sealed segments, reclaiming stale records and tombstones. The
     * engine also compacts automatically when a compaction interval is
     * configured. No-op when there is nothing to reclaim.
     *
     * @throws IllegalStateException if the store is closed or read-only
     * @throws IOException           if compaction fails
     */
    void compact() throws IOException;

    /**
     * Forces buffered writes to durable storage.
     *
     * @throws IllegalStateException if the store is closed
     * @throws IOException           if the sync fails
     */
    void sync() throws IOException;

    /**
     * Flushes pending writes and releases segments, the compaction scheduler,
     * and the directory lock. Calling close more than once is a no-op.
     *
     * @throws IOException if flushing or releasing a resource fails
     */
    @Override
    void close() throws IOException;

    /**
     * A fold function over one live key/value pair.
     *
     * @param <A> accumulator type
     */
    @FunctionalInterface
    interface FoldFunction<A> {
        A apply(String key, String value, A accumulator);
    }
}
