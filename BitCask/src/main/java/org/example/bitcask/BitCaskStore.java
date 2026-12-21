package org.example.bitcask;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.IntPredicate;
import java.util.stream.Stream;

final class BitCaskStore implements BitCask {

    private static final long INITIAL_SEGMENT_ID = 0L;
    private static final long INITIAL_SEQUENCE = 0L;
    private static final long NO_SEQUENCE = -1L;
    private static final IntPredicate IS_ASCII_DIGIT = c -> c >= '0' && c <= '9';

    private final Path directory;
    private final BitCaskOptions options;
    private final KeyDirectory keyDirectory = new KeyDirectory();
    private final Map<Long, SegmentFile> segments = new TreeMap<>();
    private SegmentFile activeSegment;
    private long nextSequence;
    private long nextSegmentId;
    private boolean closed;

    private BitCaskStore(Path directory, BitCaskOptions options) {
        this.directory = directory;
        this.options = options;
    }

    static BitCaskStore open(Path directory, BitCaskOptions options) throws IOException {
        Objects.requireNonNull(directory, "directory");
        Objects.requireNonNull(options, "options");
        if (options.readOnly()) {
            throw new UnsupportedOperationException("read-only stores are not supported yet");
        }
        BitCaskStore store = new BitCaskStore(directory, options);
        try {
            store.recover();
            return store;
        } catch (IOException | RuntimeException e) {
            try {
                store.close();
            } catch (IOException closeFailure) {
                e.addSuppressed(closeFailure);
            }
            throw e;
        }
    }

    private void recover() throws IOException {
        if (Files.exists(directory)) {
            if (!Files.isDirectory(directory)) {
                throw new IOException("store path is not a directory: " + directory);
            }
        } else {
            Files.createDirectories(directory);
        }

        List<Long> ids = listSegmentIds();
        if (ids.isEmpty()) {
            SegmentFile initial = SegmentFile.create(directory, INITIAL_SEGMENT_ID);
            segments.put(INITIAL_SEGMENT_ID, initial);
            SegmentFile.forceDirectory(directory);
            activeSegment = initial;
            nextSequence = INITIAL_SEQUENCE;
            nextSegmentId = INITIAL_SEGMENT_ID + 1L;
            return;
        }

        long activeId = ids.get(ids.size() - 1);
        long maxSequence = NO_SEQUENCE;
        for (long id : ids) {
            boolean isActive = id == activeId;
            SegmentFile segment = isActive
                    ? SegmentFile.openActive(directory, id)
                    : SegmentFile.openSealed(directory, id);
            segments.put(id, segment);
            maxSequence = Math.max(maxSequence, scanSegment(segment, isActive));
        }
        activeSegment = segments.get(activeId);
        nextSequence = maxSequence + 1L;
        nextSegmentId = activeId + 1L;
    }

    private List<Long> listSegmentIds() throws IOException {
        List<Long> ids = new ArrayList<>();
        try (Stream<Path> files = Files.list(directory)) {
            for (Path path : (Iterable<Path>) files::iterator) {
                String name = path.getFileName().toString();
                if (!name.endsWith(SegmentFile.DATA_EXTENSION)) {
                    continue;
                }
                String stem = name.substring(0, name.length() - SegmentFile.DATA_EXTENSION.length());
                boolean numericStem = !stem.isEmpty() && stem.chars().allMatch(IS_ASCII_DIGIT);
                if (!numericStem) {
                    continue;
                }
                try {
                    long id = Long.parseLong(stem);
                    if (id >= 0) {
                        ids.add(id);
                    }
                } catch (NumberFormatException ignored) {
                }
            }
        }
        Collections.sort(ids);
        return ids;
    }

    private long scanSegment(SegmentFile segment, boolean active) throws IOException {
        long size = segment.size();
        long offset = SegmentHeader.HEADER_BYTES;
        long maxSequence = NO_SEQUENCE;
        while (offset < size) {
            long remaining = size - offset;
            if (remaining < RecordCodec.RECORD_HEADER_BYTES) {
                return endOfValidData(segment, active, offset, maxSequence);
            }
            byte[] header = segment.readBytes(offset, RecordCodec.RECORD_HEADER_BYTES);
            ByteBuffer headerBuffer = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN);
            int keySize = headerBuffer.getInt(RecordCodec.KEY_SIZE_OFFSET);
            int valueSize = headerBuffer.getInt(RecordCodec.VALUE_SIZE_OFFSET);
            if (keySize < 0 || valueSize < 0) {
                return endOfValidData(segment, active, offset, maxSequence);
            }
            long recordLength = (long) RecordCodec.RECORD_HEADER_BYTES + keySize + valueSize;
            if (recordLength > Integer.MAX_VALUE || recordLength > remaining) {
                return endOfValidData(segment, active, offset, maxSequence);
            }
            byte[] encoded = segment.readBytes(offset, (int) recordLength);
            Record record;
            try {
                record = RecordCodec.decode(encoded);
            } catch (RecordDecodeException e) {
                return endOfValidData(segment, active, offset, maxSequence);
            }
            applyRecoveredRecord(segment.id(), offset, (int) recordLength, record);
            maxSequence = Math.max(maxSequence, record.sequence());
            offset += recordLength;
        }
        return maxSequence;
    }

    private static long endOfValidData(SegmentFile segment, boolean active, long offset, long maxSequence)
            throws IOException {
        if (active) {
            segment.truncate(offset);
        }
        return maxSequence;
    }

    private void applyRecoveredRecord(long segmentId, long recordOffset, int recordLength, Record record) {
        KeyDirectory.Entry candidate = new KeyDirectory.Entry(
                segmentId, recordOffset, recordLength, record.sequence(), record.tombstone());
        KeyDirectory.Entry existing = keyDirectory.get(record.key());
        boolean candidateIsNewest = existing == null
                || candidate.sequence() > existing.sequence()
                || (candidate.sequence() == existing.sequence()
                && candidate.segmentId() >= existing.segmentId());
        if (candidateIsNewest) {
            keyDirectory.put(record.key(), candidate);
        }
    }

    @Override
    public Optional<String> get(String key) throws IOException {
        requireOpen();
        if (key == null) {
            throw new IllegalArgumentException("key must not be null");
        }
        KeyDirectory.Entry entry = keyDirectory.get(key);
        if (entry == null || entry.tombstone()) {
            return Optional.empty();
        }
        return Optional.of(readValue(entry));
    }

    @Override
    public void put(String key, String value) throws IOException {
        requireOpen();
        if (key == null) {
            throw new IllegalArgumentException("key must not be null");
        }
        if (value == null) {
            throw new IllegalArgumentException("value must not be null");
        }
        Record record = new Record(key, value, nextSequence, Record.FLAG_NONE);
        KeyDirectory.Entry newRecord = appendRecord(record);
        keyDirectory.put(key, newRecord);
        nextSequence++;
        if (options.syncOnPut()) {
            activeSegment.force();
        }
    }

    private KeyDirectory.Entry appendRecord(Record record) throws IOException {
        byte[] encoded = RecordCodec.encode(record);
        long currentSize = activeSegment.size();
        if (currentSize > SegmentHeader.HEADER_BYTES
                && currentSize + encoded.length > options.maxSegmentBytes()) {
            rotate();
        }
        long recordOffset = activeSegment.append(encoded);
        return new KeyDirectory.Entry(
                activeSegment.id(), recordOffset, encoded.length, record.sequence(), record.tombstone());
    }

    private void rotate() throws IOException {
        activeSegment.force();
        long nextId = nextSegmentId;
        SegmentFile next = SegmentFile.create(directory, nextId);
        nextSegmentId++;
        try {
            SegmentFile.forceDirectory(directory);
        } catch (IOException e) {
            try {
                next.close();
            } catch (IOException closeFailure) {
                e.addSuppressed(closeFailure);
            }
            try {
                Files.deleteIfExists(next.path());
            } catch (IOException deleteFailure) {
                e.addSuppressed(deleteFailure);
            }
            throw e;
        }
        segments.put(nextId, next);
        activeSegment = next;
    }

    @Override
    public void delete(String key) throws IOException {
        requireOpen();
        if (key == null) {
            throw new IllegalArgumentException("key must not be null");
        }
        KeyDirectory.Entry existing = keyDirectory.get(key);
        if (existing == null || existing.tombstone()) {
            return;
        }
        Record record = new Record(key, "", nextSequence, Record.FLAG_TOMBSTONE);
        KeyDirectory.Entry newEntry = appendRecord(record);
        keyDirectory.put(key, newEntry);
        nextSequence++;
        if (options.syncOnPut()) {
            activeSegment.force();
        }
    }

    @Override
    public Set<String> keys() {
        requireOpen();
        Set<String> result = new LinkedHashSet<>();
        for (Map.Entry<String, KeyDirectory.Entry> entry : keyDirectory.copyEntries().entrySet()) {
            if (!entry.getValue().tombstone()) {
                result.add(entry.getKey());
            }
        }
        return Collections.unmodifiableSet(result);
    }

    @Override
    public <A> A fold(FoldFunction<A> fun, A accumulator) throws IOException {
        requireOpen();
        if (fun == null) {
            throw new IllegalArgumentException("fold function must not be null");
        }
        A result = accumulator;
        for (Map.Entry<String, KeyDirectory.Entry> entry : keyDirectory.copyEntries().entrySet()) {
            KeyDirectory.Entry valueEntry = entry.getValue();
            if (valueEntry.tombstone()) {
                continue;
            }
            result = fun.apply(entry.getKey(), readValue(valueEntry), result);
        }
        return result;
    }

    private String readValue(KeyDirectory.Entry entry) throws IOException {
        SegmentFile segment = segmentFor(entry);
        byte[] encoded = segment.readBytes(entry.recordOffset(), entry.recordLength());
        try {
            return RecordCodec.decode(encoded).value();
        } catch (RecordDecodeException e) {
            throw new CorruptRecordException(entry.segmentId(), entry.recordOffset(), e.getMessage(), e);
        }
    }

    private SegmentFile segmentFor(KeyDirectory.Entry entry) throws IOException {
        SegmentFile segment = segments.get(entry.segmentId());
        if (segment == null) {
            throw new IOException("missing segment " + entry.segmentId());
        }
        return segment;
    }

    @Override
    public void compact() throws IOException {
        throw new UnsupportedOperationException("compaction is not supported yet");
    }

    @Override
    public void sync() throws IOException {
        requireOpen();
        activeSegment.force();
    }

    @Override
    public void close() throws IOException {
        if (closed) {
            return;
        }
        closed = true;
        IOException failure = null;
        if (activeSegment != null) {
            try {
                activeSegment.force();
            } catch (IOException e) {
                failure = e;
            }
        }
        for (SegmentFile segment : segments.values()) {
            try {
                segment.close();
            } catch (IOException e) {
                if (failure == null) {
                    failure = e;
                } else {
                    failure.addSuppressed(e);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    private void requireOpen() {
        if (closed) {
            throw new IllegalStateException("store is closed");
        }
    }
}
