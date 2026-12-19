package org.example.bitcask;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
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
        store.recover();
        return store;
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
            activeSegment = initial;
            nextSequence = INITIAL_SEQUENCE;
            return;
        }

        long activeId = ids.get(ids.size() - 1);
        long maxSequence = NO_SEQUENCE;
        for (long id : ids) {
            boolean isActive = id == activeId;
            SegmentFile segment = SegmentFile.open(directory, id, isActive);
            segments.put(id, segment);
            maxSequence = Math.max(maxSequence, scanSegment(segment, isActive));
        }
        activeSegment = segments.get(activeId);
        nextSequence = maxSequence + 1L;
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
            if (size - offset < RecordCodec.RECORD_HEADER_BYTES) {
                handleInvalidTail(segment, active, offset, "incomplete record header");
                break;
            }
            byte[] header = segment.readBytes(offset, RecordCodec.RECORD_HEADER_BYTES);
            ByteBuffer headerBuffer = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN);
            int keySize = headerBuffer.getInt(RecordCodec.KEY_SIZE_OFFSET);
            int valueSize = headerBuffer.getInt(RecordCodec.VALUE_SIZE_OFFSET);
            if (keySize < 0 || valueSize < 0) {
                handleInvalidTail(segment, active, offset, "negative record field size");
                break;
            }
            long recordLength = (long) RecordCodec.RECORD_HEADER_BYTES + keySize + valueSize;
            if (recordLength > Integer.MAX_VALUE || recordLength > size - offset) {
                handleInvalidTail(segment, active, offset, "incomplete record");
                break;
            }
            try {
                byte[] encoded = segment.readBytes(offset, (int) recordLength);
                Record record = RecordCodec.decode(encoded);
                applyRecoveredRecord(segment.id(), offset, keySize, valueSize, record);
                maxSequence = Math.max(maxSequence, record.sequence());
                offset += recordLength;
            } catch (IOException e) {
                handleInvalidTail(segment, active, offset, e.getMessage());
                break;
            }
        }
        return maxSequence;
    }

    private static void handleInvalidTail(SegmentFile segment, boolean active, long offset, String reason)
            throws IOException {
        if (!active) {
            throw new IOException("invalid record in sealed segment " + segment.path().getFileName()
                    + " at offset " + offset + ": " + reason);
        }
        segment.truncate(offset);
    }

    private void applyRecoveredRecord(long segmentId, long recordOffset, int keySize,
                                      int valueSize, Record record) {
        long valueOffset = recordOffset + RecordCodec.RECORD_HEADER_BYTES + keySize;
        KeyDirectory.Entry candidate = new KeyDirectory.Entry(
                segmentId, valueOffset, valueSize, record.sequence(), record.tombstone());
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
        SegmentFile segment = segmentFor(entry);
        byte[] valueBytes = segment.readBytes(entry.valueOffset(), entry.valueSize());
        return Optional.of(new String(valueBytes, StandardCharsets.UTF_8));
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
        byte[] encoded = RecordCodec.encode(record);
        long currentSize = activeSegment.size();
        if (currentSize > SegmentHeader.HEADER_BYTES
                && currentSize + encoded.length > options.maxSegmentBytes()) {
            rotate();
        }
        long recordOffset = activeSegment.append(encoded);
        byte[] keyBytes = key.getBytes(StandardCharsets.UTF_8);
        byte[] valueBytes = value.getBytes(StandardCharsets.UTF_8);
        long valueOffset = recordOffset + RecordCodec.RECORD_HEADER_BYTES + keyBytes.length;
        keyDirectory.put(key, new KeyDirectory.Entry(
                activeSegment.id(), valueOffset, valueBytes.length, record.sequence(), false));
        nextSequence++;
        if (options.syncOnPut()) {
            activeSegment.force();
        }
    }

    private void rotate() throws IOException {
        long nextId = activeSegment.id() + 1L;
        SegmentFile next = SegmentFile.create(directory, nextId);
        segments.put(nextId, next);
        activeSegment = next;
    }

    @Override
    public void delete(String key) throws IOException {
        if (key == null) {
            throw new IllegalArgumentException("key must not be null");
        }
        throw new UnsupportedOperationException("delete is not supported yet");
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
            SegmentFile segment = segmentFor(valueEntry);
            byte[] valueBytes = segment.readBytes(valueEntry.valueOffset(), valueEntry.valueSize());
            String value = new String(valueBytes, StandardCharsets.UTF_8);
            result = fun.apply(entry.getKey(), value, result);
        }
        return result;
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
