package org.example.bitcask;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Set;

final class SegmentFile implements Closeable {

    static final String DATA_EXTENSION = ".data";
    private static final long HEADER_POSITION = 0L;

    private final long id;
    private final Path path;
    private final FileChannel channel;
    private final boolean writable;

    private SegmentFile(long id, Path path, FileChannel channel, boolean writable) {
        this.id = id;
        this.path = path;
        this.channel = channel;
        this.writable = writable;
    }

    static SegmentFile create(Path directory, long id) throws IOException {
        Path path = dataPath(directory, id);
        FileChannel channel = FileChannel.open(path,
                StandardOpenOption.CREATE_NEW, StandardOpenOption.READ, StandardOpenOption.WRITE);
        try {
            writeHeader(channel);
            return new SegmentFile(id, path, channel, true);
        } catch (IOException | RuntimeException e) {
            closeAfterFailure(channel, e);
            try {
                Files.deleteIfExists(path);
            } catch (IOException deleteFailure) {
                e.addSuppressed(deleteFailure);
            }
            throw e;
        }
    }

    static SegmentFile openSealed(Path directory, long id) throws IOException {
        return open(directory, id, Set.of(StandardOpenOption.READ), SegmentFile::validateHeader);
    }

    static SegmentFile openActive(Path directory, long id) throws IOException {
        return open(directory, id,
                Set.of(StandardOpenOption.READ, StandardOpenOption.WRITE),
                SegmentFile::prepareActiveHeader);
    }

    private static SegmentFile open(Path directory, long id, Set<StandardOpenOption> options,
                                    HeaderPreparer headerPreparer) throws IOException {
        Path path = dataPath(directory, id);
        FileChannel channel = FileChannel.open(path, options);
        try {
            headerPreparer.prepare(channel, path);
            return new SegmentFile(id, path, channel, options.contains(StandardOpenOption.WRITE));
        } catch (IOException | RuntimeException e) {
            closeAfterFailure(channel, e);
            throw e;
        }
    }

    private static void prepareActiveHeader(FileChannel channel, Path path) throws IOException {
        if (channel.size() < SegmentHeader.HEADER_BYTES) {
            writeHeader(channel);
        } else {
            validateHeader(channel, path);
        }
    }

    private static void writeHeader(FileChannel channel) throws IOException {
        channel.truncate(0L);
        writeFully(channel, ByteBuffer.wrap(SegmentHeader.encode()), HEADER_POSITION);
        channel.force(true);
    }

    private static void closeAfterFailure(FileChannel channel, Throwable failure) {
        try {
            channel.close();
        } catch (IOException closeFailure) {
            failure.addSuppressed(closeFailure);
        }
    }

    static void forceDirectory(Path directory) throws IOException {
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }

    static Path dataPath(Path directory, long id) {
        return directory.resolve(id + DATA_EXTENSION);
    }

    long id() {
        return id;
    }

    Path path() {
        return path;
    }

    long size() throws IOException {
        return channel.size();
    }

    long append(byte[] bytes) throws IOException {
        if (!writable) {
            throw new IOException("segment is not writable: " + path.getFileName());
        }
        long offset = channel.size();
        writeFully(channel, ByteBuffer.wrap(bytes), offset);
        return offset;
    }

    byte[] readBytes(long offset, int length) throws IOException {
        if (length < 0) {
            throw new IllegalArgumentException("length must be non-negative");
        }
        byte[] bytes = new byte[length];
        if (length == 0) {
            return bytes;
        }
        readFully(channel, ByteBuffer.wrap(bytes), offset);
        return bytes;
    }

    void truncate(long size) throws IOException {
        if (!writable) {
            throw new IOException("segment is not writable: " + path.getFileName());
        }
        channel.truncate(size);
    }

    void force() throws IOException {
        channel.force(true);
    }

    @Override
    public void close() throws IOException {
        channel.close();
    }

    private static void validateHeader(FileChannel channel, Path path) throws IOException {
        if (channel.size() < SegmentHeader.HEADER_BYTES) {
            throw new IOException("segment header is incomplete: " + path.getFileName());
        }
        byte[] header = new byte[SegmentHeader.HEADER_BYTES];
        readFully(channel, ByteBuffer.wrap(header), HEADER_POSITION);
        SegmentHeader.validate(header);
    }

    private static void writeFully(FileChannel channel, ByteBuffer buffer, long position) throws IOException {
        long offset = position;
        while (buffer.hasRemaining()) {
            int written = channel.write(buffer, offset);
            if (written <= 0) {
                throw new IOException("unable to write to segment");
            }
            offset += written;
        }
    }

    private static void readFully(FileChannel channel, ByteBuffer buffer, long position) throws IOException {
        long offset = position;
        while (buffer.hasRemaining()) {
            int read = channel.read(buffer, offset);
            if (read < 0) {
                throw new IOException("unexpected end of segment");
            }
            if (read == 0) {
                throw new IOException("unable to read from segment");
            }
            offset += read;
        }
    }

    @FunctionalInterface
    private interface HeaderPreparer {
        void prepare(FileChannel channel, Path path) throws IOException;
    }
}
