package org.example.bitcask;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

final class TestSupport {

    record RecordSpan(long offset, int length) {
    }

    private TestSupport() {
    }

    static BitCask open(Path directory, long maxSegmentBytes) throws IOException {
        return open(directory, maxSegmentBytes, false);
    }

    static BitCask open(Path directory, long maxSegmentBytes, boolean syncOnPut) throws IOException {
        return BitCask.open(directory, new BitCaskOptions(
                false, syncOnPut, maxSegmentBytes, Duration.ZERO, 0.5));
    }

    static Set<String> dataFileNames(Path directory) throws IOException {
        try (Stream<Path> files = Files.list(directory)) {
            return files.map(path -> path.getFileName().toString())
                    .filter(name -> name.endsWith(SegmentFile.DATA_EXTENSION))
                    .collect(Collectors.toSet());
        }
    }

    static List<Long> dataFileIds(Path directory) throws IOException {
        List<Long> ids = new ArrayList<>();
        for (String name : dataFileNames(directory)) {
            String stem = name.substring(0, name.length() - SegmentFile.DATA_EXTENSION.length());
            boolean numeric = !stem.isEmpty()
                    && stem.chars().allMatch(c -> c >= '0' && c <= '9');
            if (numeric) {
                ids.add(Long.parseLong(stem));
            }
        }
        Collections.sort(ids);
        return ids;
    }

    static List<RecordSpan> recordSpans(Path dataFile) throws IOException {
        byte[] bytes = Files.readAllBytes(dataFile);
        SegmentHeader.validate(bytes);
        List<RecordSpan> spans = new ArrayList<>();
        ByteBuffer buffer = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN);
        int position = SegmentHeader.HEADER_BYTES;
        while (bytes.length - position >= RecordCodec.RECORD_HEADER_BYTES) {
            int keySize = buffer.getInt(position + RecordCodec.KEY_SIZE_OFFSET);
            int valueSize = buffer.getInt(position + RecordCodec.VALUE_SIZE_OFFSET);
            if (keySize < 0 || valueSize < 0) {
                break;
            }
            long length = (long) RecordCodec.RECORD_HEADER_BYTES + keySize + valueSize;
            if (length > bytes.length - position) {
                break;
            }
            spans.add(new RecordSpan(position, (int) length));
            position += (int) length;
        }
        return spans;
    }

    static void flipByte(Path file, long offset) throws IOException {
        byte[] bytes = Files.readAllBytes(file);
        bytes[Math.toIntExact(offset)] ^= 0x01;
        Files.write(file, bytes);
    }

    static List<Record> readRecords(Path dataFile) throws IOException {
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

    static void writeSegment(Path dataFile, List<Record> records) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(SegmentHeader.encode());
        for (Record record : records) {
            out.write(RecordCodec.encode(record));
        }
        Files.write(dataFile, out.toByteArray());
    }
}
