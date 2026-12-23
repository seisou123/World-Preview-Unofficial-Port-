// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker.gpu;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** Disposable, device-free evidence of successful recovery from a hinted resource failure. */
final class LinkHintCache {
    static final long TTL_MILLIS = TimeUnit.DAYS.toMillis(7);
    static final int MAX_ENTRIES = 64;
    static final String FILE_NAME = "link-hints-v1.dat";
    static final String TEMP_NAME = "link-hints-v1.pending";
    private static final int MAGIC = 0x57504c48; // WPLH; independent of the program-binary schema.
    private static final int SCHEMA = 1;
    private static final int HEADER_BYTES = 3 * Integer.BYTES;
    private static final int RECORD_BYTES = 32 + Long.BYTES;
    private static final int HASH_BYTES = 32;
    static final int FILE_BYTES = HEADER_BYTES + MAX_ENTRIES * RECORD_BYTES + HASH_BYTES;
    private static final Object IO_LOCK = new Object();

    private final Path directory;
    private final LongSupplier clock;

    LinkHintCache(Path directory) {
        this(directory, System::currentTimeMillis);
    }

    LinkHintCache(Path directory, LongSupplier clock) {
        this.directory = directory;
        this.clock = clock;
    }

    boolean prefersPlain(String key) {
        if (directory == null) return false;
        synchronized (IO_LOCK) {
            try {
                return validKey(key) && read(clock.getAsLong()).containsKey(key);
            } catch (IOException | RuntimeException | OutOfMemoryError ignored) {
                return false;
            }
        }
    }

    /** Call only after an actual hinted failure, plain recovery AND successful program publication. */
    void rememberRecovery(String key) {
        if (directory == null) return;
        synchronized (IO_LOCK) {
            try {
                if (!validKey(key)) return;
                long now = clock.getAsLong();
                if (now < 0) return;
                Map<String, Long> entries = read(now);
                if (entries.containsKey(key)) return; // Evidence expires; neither reads nor repeats renew it.
                if (entries.size() == MAX_ENTRIES) entries.remove(entries.keySet().iterator().next());
                entries.put(key, now);
                write(entries);
            } catch (IOException | RuntimeException | OutOfMemoryError ignored) {
                // A lost preference may cost another hinted attempt, never a usable GPU program.
            }
        }
    }

    private Map<String, Long> read(long now) throws IOException {
        Map<String, Long> entries = new LinkedHashMap<>();
        if (now < 0 || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) return entries;
        Path file = directory.resolve(FILE_NAME);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return entries;
        // Fixed-size input: reject sparse/oversized files before allocating or reading a payload.
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            if (channel.size() != FILE_BYTES) return entries;
            ByteBuffer data = ByteBuffer.allocate(FILE_BYTES);
            while (data.hasRemaining()) {
                if (channel.read(data) < 0) return new LinkedHashMap<>();
            }
            if (channel.size() != FILE_BYTES) return entries;
            byte[] bytes = data.array();
            MessageDigest digest = digest();
            digest.update(bytes, 0, FILE_BYTES - HASH_BYTES);
            byte[] storedHash = new byte[HASH_BYTES];
            System.arraycopy(bytes, FILE_BYTES - HASH_BYTES, storedHash, 0, HASH_BYTES);
            if (!MessageDigest.isEqual(digest.digest(), storedHash)) return entries;
            data.flip();
            if (data.getInt() != MAGIC || data.getInt() != SCHEMA) return entries;
            int count = data.getInt();
            if (count < 0 || count > MAX_ENTRIES) return entries;
            long previous = -1;
            for (int i = 0; i < count; i++) {
                byte[] key = new byte[32];
                data.get(key);
                long recorded = data.getLong();
                String hex = HexFormat.of().formatHex(key);
                if (recorded < 0 || recorded < previous || entries.containsKey(hex)) return new LinkedHashMap<>();
                previous = recorded;
                entries.put(hex, recorded);
            }
            entries.values().removeIf(recorded -> recorded > now || now - recorded >= TTL_MILLIS);
            return entries;
        }
    }

    private void write(Map<String, Long> entries) throws IOException {
        Files.createDirectories(directory);
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) return;
        Path temp = directory.resolve(TEMP_NAME);
        boolean created = false;
        try {
            ByteBuffer data = ByteBuffer.allocate(FILE_BYTES);
            data.putInt(MAGIC).putInt(SCHEMA).putInt(entries.size());
            for (Map.Entry<String, Long> entry : entries.entrySet()) {
                data.put(HexFormat.of().parseHex(entry.getKey())).putLong(entry.getValue());
            }
            MessageDigest digest = digest();
            digest.update(data.array(), 0, FILE_BYTES - HASH_BYTES);
            data.position(FILE_BYTES - HASH_BYTES);
            data.put(digest.digest()).flip();
            // One bounded staging name: no accumulating temp files after crashes, no link traversal.
            // A stale/busy staging file is a safe miss, not grounds to delete another process's file.
            try (FileChannel out = FileChannel.open(temp, StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                created = true;
                while (data.hasRemaining()) out.write(data);
                out.force(true);
            }
            Files.move(temp, directory.resolve(FILE_NAME), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
            created = false; // The staging name can now belong to another process.
        } finally {
            if (created) Files.deleteIfExists(temp);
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
}
