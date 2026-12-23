// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker.gpu;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;

/** Device-free, disposable storage for driver binaries. No loader or GL initialization occurs here. */
final class ProgramBinaryCache {
    static final int SCHEMA = 1;
    static final int MAX_BINARY_BYTES = 32 * 1024 * 1024;
    static final int MAX_FILES = 128;
    static final long MAX_BYTES = 256L * 1024 * 1024;
    static final int HEADER_BYTES = 4 * Integer.BYTES + 2 * 32;
    private static final int MAGIC = 0x57504742; // WPGB
    private static final int MAX_DIRECTORY_ENTRIES = 1024;
    private static final Object IO_LOCK = new Object();

    private final Path directory;
    private final int maxBinaryBytes;
    private final int maxFiles;
    private final long maxBytes;

    record Binary(int format, byte[] bytes) {
    }

    private record Entry(Path path, long bytes, long modified) {
    }

    ProgramBinaryCache(Path directory) {
        this(directory, MAX_BINARY_BYTES, MAX_FILES, MAX_BYTES);
    }

    /** Smaller limits allow sparse-file/count/eviction tests without allocating production-sized buffers. */
    ProgramBinaryCache(Path directory, int maxBinaryBytes, int maxFiles, long maxBytes) {
        if (maxBinaryBytes <= 0 || maxBinaryBytes > MAX_BINARY_BYTES || maxFiles <= 0 || maxFiles > MAX_FILES
                || maxBytes <= HEADER_BYTES || maxBytes > MAX_BYTES) {
            throw new IllegalArgumentException("invalid program cache limits");
        }
        this.directory = directory;
        this.maxBinaryBytes = maxBinaryBytes;
        this.maxFiles = maxFiles;
        this.maxBytes = maxBytes;
    }

    /** Same opt-in directory as binaries, but an independent, bounded file and schema. */
    LinkHintCache linkHints() {
        try {
            return directory == null ? null : new LinkHintCache(directory);
        } catch (RuntimeException | OutOfMemoryError ignored) {
            return null;
        }
    }

    static String key(String source, String vendor, String renderer, String version, int format) {
        MessageDigest digest = digest();
        // Length-delimited fields avoid ambiguity even when source/device strings contain NULs.
        for (String field : new String[]{"world-preview-gl-binary", Integer.toString(SCHEMA), source,
                vendor, renderer, version, Integer.toString(format)}) {
            byte[] bytes = (field == null ? "" : field).getBytes(StandardCharsets.UTF_8);
            digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
            digest.update(bytes);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    Binary load(String key, int expectedFormat) {
        if (!validKey(key) || directory == null) {
            return null;
        }
        synchronized (IO_LOCK) {
            Path file = directory.resolve(key + ".bin");
            try {
                // Enforce total count/bytes and file size before any payload allocation.
                if (!trim(null, 0, false)) {
                    return null;
                }
                Binary result = read(file, key, expectedFormat);
                if (result == null) {
                    delete(file); // The channel is closed first, including on Windows.
                }
                return result;
            } catch (IOException | RuntimeException | OutOfMemoryError ignored) {
                delete(file);
                return null;
            }
        }
    }

    private Binary read(Path file, String key, int expectedFormat) throws IOException {
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            long fileBytes = channel.size();
            if (fileBytes <= HEADER_BYTES || fileBytes > HEADER_BYTES + (long) maxBinaryBytes) {
                return null;
            }
            ByteBuffer header = ByteBuffer.allocate(HEADER_BYTES);
            readFully(channel, header);
            header.flip();
            if (header.getInt() != MAGIC || header.getInt() != SCHEMA || header.getInt() != expectedFormat) {
                return null;
            }
            int length = header.getInt();
            byte[] storedKey = new byte[32];
            byte[] hash = new byte[32];
            header.get(storedKey).get(hash);
            if (length <= 0 || length > maxBinaryBytes || fileBytes != HEADER_BYTES + (long) length
                    || !MessageDigest.isEqual(storedKey, HexFormat.of().parseHex(key))) {
                return null;
            }
            byte[] bytes = new byte[length];
            readFully(channel, ByteBuffer.wrap(bytes));
            if (channel.size() != fileBytes || !MessageDigest.isEqual(hash, digest().digest(bytes))) {
                return null;
            }
            return new Binary(expectedFormat, bytes);
        }
    }

    /** Reserves space before the caller allocates a native driver-binary buffer. */
    boolean prepare(String key, int length) {
        if (directory == null || !validKey(key) || length <= 0 || length > maxBinaryBytes
                || HEADER_BYTES + (long) length > maxBytes) {
            return false;
        }
        synchronized (IO_LOCK) {
            try {
                return trim(directory.resolve(key + ".bin"), HEADER_BYTES + (long) length, true);
            } catch (IOException | RuntimeException ignored) {
                return false;
            }
        }
    }

    static FileChannel openForWriteNoFollow(Path path) throws IOException {
        return FileChannel.open(path, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
    }

    boolean store(String key, int format, byte[] bytes) {
        if (bytes == null || !prepare(key, bytes.length)) {
            return false;
        }
        synchronized (IO_LOCK) {
            Path tmp = null;
            try {
                Path target = directory.resolve(key + ".bin");
                if (!trim(target, HEADER_BYTES + (long) bytes.length, true)) {
                    return false;
                }
                tmp = Files.createTempFile(directory, key + "-", ".tmp");
                ByteBuffer header = ByteBuffer.allocate(HEADER_BYTES);
                header.putInt(MAGIC).putInt(SCHEMA).putInt(format).putInt(bytes.length)
                        .put(HexFormat.of().parseHex(key)).put(digest().digest(bytes)).flip();
                try (FileChannel out = openForWriteNoFollow(tmp)) {
                    writeFully(out, header);
                    writeFully(out, ByteBuffer.wrap(bytes));
                    out.force(true);
                }
                // No non-atomic fallback: an unsupported atomic replacement is just a cache miss next time.
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                tmp = null;
                return true;
            } catch (IOException | RuntimeException | OutOfMemoryError ignored) {
                return false;
            } finally {
                if (tmp != null) {
                    delete(tmp);
                }
            }
        }
    }

    void invalidate(String key) {
        if (directory != null && validKey(key)) {
            synchronized (IO_LOCK) {
                delete(directory.resolve(key + ".bin"));
            }
        }
    }

    /** Bounded metadata scan; never follows links or allocates in proportion to an unbounded directory. */
    private boolean trim(Path replacement, long incoming, boolean create) throws IOException {
        if (create) {
            Files.createDirectories(directory);
        }
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        List<Entry> files = new ArrayList<>();
        int scanned = 0;
        long bytes = 0;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory)) {
            for (Path path : stream) {
                if (++scanned > MAX_DIRECTORY_ENTRIES) {
                    return false;
                }
                String name = path.getFileName().toString();
                if (!name.endsWith(".bin") && !name.endsWith(".tmp")) {
                    continue;
                }
                BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class,
                        LinkOption.NOFOLLOW_LINKS);
                if (!attrs.isRegularFile()) {
                    return false;
                }
                if (name.endsWith(".bin") && (attrs.size() <= HEADER_BYTES
                        || attrs.size() > HEADER_BYTES + (long) maxBinaryBytes)) {
                    if (!delete(path)) {
                        return false;
                    }
                    continue;
                }
                if (attrs.size() > maxBytes || bytes > Long.MAX_VALUE - attrs.size()) {
                    if (!delete(path)) {
                        return false;
                    }
                    continue;
                }
                if (path.equals(replacement)) {
                    // Account for both the existing entry and the unique temporary file until replace completes.
                    if (bytes > maxBytes - attrs.size()) {
                        return false;
                    }
                    bytes += attrs.size();
                    files.add(new Entry(path, attrs.size(), attrs.lastModifiedTime().toMillis()));
                    continue;
                }
                bytes += attrs.size();
                files.add(new Entry(path, attrs.size(), attrs.lastModifiedTime().toMillis()));
            }
        }
        files.sort(Comparator.comparingLong(Entry::modified));
        int count = files.size();
        int reserve = incoming == 0 ? 0 : 1;
        for (Entry entry : files) {
            if (count + reserve <= maxFiles && bytes <= maxBytes - incoming) {
                break;
            }
            if (!delete(entry.path())) {
                return false;
            }
            bytes -= entry.bytes();
            count--;
        }
        return count + reserve <= maxFiles && bytes <= maxBytes - incoming;
    }

    private static boolean delete(Path path) {
        try {
            Files.deleteIfExists(path);
            return true;
        } catch (IOException | RuntimeException ignored) {
            return false;
        }
    }

    private static boolean validKey(String key) {
        return key != null && key.matches("[0-9a-f]{64}");
    }

    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by the JDK", e);
        }
    }

    private static void readFully(FileChannel channel, ByteBuffer bytes) throws IOException {
        while (bytes.hasRemaining()) {
            if (channel.read(bytes) < 0) {
                throw new IOException("truncated program binary");
            }
        }
    }

    private static void writeFully(FileChannel channel, ByteBuffer bytes) throws IOException {
        while (bytes.hasRemaining()) {
            channel.write(bytes);
        }
    }
}
