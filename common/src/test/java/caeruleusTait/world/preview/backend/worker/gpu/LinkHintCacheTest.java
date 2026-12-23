// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker.gpu;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/** Only bounded file I/O and an injected clock; no device, native libraries or worldgen bootstrap. */
class LinkHintCacheTest {
    @TempDir
    Path directory;

    private static String key(String source) {
        return ProgramBinaryCache.key(source, "vendor", "renderer", "driver", 7);
    }

    @Test
    void freshInstanceUsesExactSourceAndAllDriverFields() {
        LinkHintCache cache = new LinkHintCache(directory, () -> 1000L);
        String source = "#version 430\nvoid main(){}";
        cache.rememberRecovery(key(source));
        LinkHintCache fresh = new LinkHintCache(directory, () -> 1001L);
        assertTrue(fresh.prefersPlain(key(source)));
        assertFalse(fresh.prefersPlain(key("#version 450\nvoid main(){}")));
        assertFalse(fresh.prefersPlain(key(source + "\n// different source")));
        assertFalse(fresh.prefersPlain(ProgramBinaryCache.key(source, "other", "renderer", "driver", 7)));
        assertFalse(fresh.prefersPlain(ProgramBinaryCache.key(source, "vendor", "other", "driver", 7)));
        assertFalse(fresh.prefersPlain(ProgramBinaryCache.key(source, "vendor", "renderer", "other", 7)));
        assertFalse(fresh.prefersPlain(ProgramBinaryCache.key(source, "vendor", "renderer", "driver", 8)));
    }

    @Test
    void sevenDaysExpireExactlyAndReadsOrRepeatedEvidenceDoNotRenew() throws Exception {
        AtomicLong now = new AtomicLong(1000L);
        LinkHintCache cache = new LinkHintCache(directory, now::get);
        String key = key("surface");
        cache.rememberRecovery(key);
        byte[] original = Files.readAllBytes(directory.resolve(LinkHintCache.FILE_NAME));
        now.addAndGet(LinkHintCache.TTL_MILLIS - 1);
        assertTrue(cache.prefersPlain(key));
        cache.rememberRecovery(key);
        assertArrayEquals(original, Files.readAllBytes(directory.resolve(LinkHintCache.FILE_NAME)));
        now.incrementAndGet();
        assertFalse(cache.prefersPlain(key));
        cache.rememberRecovery(key); // New, actual recovery evidence may establish a new seven-day period.
        assertTrue(new LinkHintCache(directory, now::get).prefersPlain(key));
    }

    @Test
    void futureNegativeAndExtremeClocksAreSafeMisses() {
        LinkHintCache cache = new LinkHintCache(directory, () -> 1000L);
        cache.rememberRecovery(key("surface"));
        for (long now : new long[]{-1, Long.MIN_VALUE, 999, Long.MAX_VALUE}) {
            assertFalse(new LinkHintCache(directory, () -> now).prefersPlain(key("surface")));
        }
        new LinkHintCache(directory, () -> -1L).rememberRecovery(key("negative"));
        assertFalse(cache.prefersPlain(key("negative")));
    }

    @Test
    void fixedTableEvictsOldestAndNeverAccumulatesSourceFiles() throws Exception {
        AtomicLong now = new AtomicLong(1000L);
        LinkHintCache cache = new LinkHintCache(directory, now::get);
        for (int i = 0; i < LinkHintCache.MAX_ENTRIES + 10; i++) {
            cache.rememberRecovery(key("source" + i));
            now.incrementAndGet();
        }
        assertFalse(cache.prefersPlain(key("source9")));
        assertTrue(cache.prefersPlain(key("source10")));
        assertTrue(cache.prefersPlain(key("source73")));
        assertEquals(LinkHintCache.FILE_BYTES, Files.size(directory.resolve(LinkHintCache.FILE_NAME)));
        try (var files = Files.list(directory)) {
            assertEquals(1L, files.count());
        }
    }

    @Test
    void malformedAndOversizedFilesAreMissesWithoutPayloadAllocation() throws Exception {
        LinkHintCache cache = new LinkHintCache(directory, () -> 1000L);
        String key = key("surface");
        Path file = directory.resolve(LinkHintCache.FILE_NAME);
        cache.rememberRecovery(key);
        byte[] valid = Files.readAllBytes(file);
        // Magic/schema/count/key/timestamp/padding/hash must all fail closed on accidental corruption.
        for (int offset : new int[]{0, 4, 8, 12, 44, 60, valid.length - 1}) {
            byte[] bytes = valid.clone();
            bytes[offset] ^= 1;
            Files.write(file, bytes);
            assertFalse(cache.prefersPlain(key), "offset=" + offset);
        }
        // Correct checksum is not enough: validate schema/count/negative timestamps independently.
        for (int offset : new int[]{0, 4, 8, 44}) {
            byte[] bytes = valid.clone();
            if (offset == 44) ByteBuffer.wrap(bytes).putLong(offset, -1L);
            else ByteBuffer.wrap(bytes).putInt(offset, 999);
            rehash(bytes);
            Files.write(file, bytes);
            assertFalse(cache.prefersPlain(key), "structural offset=" + offset);
        }
        byte[] duplicate = valid.clone();
        ByteBuffer.wrap(duplicate).putInt(8, 2);
        System.arraycopy(duplicate, 12, duplicate, 52, 40);
        rehash(duplicate);
        Files.write(file, duplicate);
        assertFalse(cache.prefersPlain(key), "duplicate keys are malformed");
        Files.write(file, Arrays.copyOf(valid, valid.length - 1));
        assertFalse(cache.prefersPlain(key));
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
            channel.position(1L << 30);
            channel.write(ByteBuffer.wrap(new byte[]{1}));
        }
        assertFalse(cache.prefersPlain(key));
        cache.rememberRecovery(key);
        assertEquals(LinkHintCache.FILE_BYTES, Files.size(file));
        assertTrue(cache.prefersPlain(key));
    }

    @Test
    void disabledBlockedStaleAndInvalidInputsRemainOptional() throws Exception {
        String key = key("surface");
        LinkHintCache disabled = new LinkHintCache(null);
        disabled.rememberRecovery(key);
        assertFalse(disabled.prefersPlain(key));
        for (String invalid : new String[]{null, "", "../escape", "a".repeat(63), "A".repeat(64)}) {
            LinkHintCache cache = new LinkHintCache(directory);
            cache.rememberRecovery(invalid);
            assertFalse(cache.prefersPlain(invalid));
        }
        Path blocked = directory.resolve("blocked");
        Files.write(blocked, new byte[]{9});
        LinkHintCache blockedCache = new LinkHintCache(blocked);
        assertDoesNotThrow(() -> blockedCache.rememberRecovery(key));
        assertFalse(blockedCache.prefersPlain(key));
        assertArrayEquals(new byte[]{9}, Files.readAllBytes(blocked));
        Path staging = directory.resolve(LinkHintCache.TEMP_NAME);
        Files.write(staging, new byte[]{8});
        LinkHintCache cache = new LinkHintCache(directory);
        cache.rememberRecovery(key);
        assertFalse(cache.prefersPlain(key));
        assertArrayEquals(new byte[]{8}, Files.readAllBytes(staging));
        assertFalse(Files.exists(directory.resolve(LinkHintCache.FILE_NAME)));
    }

    @Test
    void clockRuntimeAndHeapFailuresAreSafeMissesAndOptionalWrites() {
        for (boolean heap : new boolean[]{false, true}) {
            LinkHintCache cache = new LinkHintCache(directory, () -> {
                if (heap) throw new OutOfMemoryError("optional cache allocation");
                throw new IllegalStateException("optional cache read");
            });
            assertFalse(cache.prefersPlain(key("surface")));
            assertDoesNotThrow(() -> cache.rememberRecovery(key("surface")));
        }
    }

    @Test
    void symbolicLinksNeverReadOrOverwriteTheirTargets() throws Exception {
        Path target = directory.resolve("target");
        Files.createDirectory(target);
        LinkHintCache original = new LinkHintCache(target, () -> 1000L);
        String key = key("surface");
        original.rememberRecovery(key);
        Path targetFile = target.resolve(LinkHintCache.FILE_NAME);
        byte[] sentinel = Files.readAllBytes(targetFile);
        Path link = directory.resolve(LinkHintCache.FILE_NAME);
        try {
            Files.createSymbolicLink(link, targetFile);
        } catch (FileSystemException | UnsupportedOperationException | SecurityException e) {
            Assumptions.abort("Symbolic links unavailable: " + e);
        }
        LinkHintCache cache = new LinkHintCache(directory, () -> 1001L);
        assertFalse(cache.prefersPlain(key));
        cache.rememberRecovery(key("other"));
        assertArrayEquals(sentinel, Files.readAllBytes(targetFile));
        Files.delete(link); // Atomic replacement may already have replaced the link, never its target.
        Files.createSymbolicLink(directory.resolve(LinkHintCache.TEMP_NAME), targetFile);
        cache.rememberRecovery(key("staging"));
        assertFalse(cache.prefersPlain(key("staging")));
        assertArrayEquals(sentinel, Files.readAllBytes(targetFile));
        Path linkedDirectory = directory.resolve("linked-directory");
        Files.createSymbolicLink(linkedDirectory, target);
        LinkHintCache viaDirectory = new LinkHintCache(linkedDirectory, () -> 1001L);
        assertFalse(viaDirectory.prefersPlain(key));
        viaDirectory.rememberRecovery(key("directory"));
        assertArrayEquals(sentinel, Files.readAllBytes(targetFile));
    }

    @Test
    void preferenceFileDoesNotChangeBinaryFormatOrBreakBinaryRoundTrip() throws Exception {
        ProgramBinaryCache binaries = new ProgramBinaryCache(directory);
        String key = key("surface");
        assertEquals(1, ProgramBinaryCache.SCHEMA);
        assertTrue(binaries.store(key, 7, new byte[]{1, 2, 3}));
        byte[] original = Files.readAllBytes(directory.resolve(key + ".bin"));
        LinkHintCache hints = binaries.linkHints();
        assertNotNull(hints);
        hints.rememberRecovery(key);
        assertTrue(hints.prefersPlain(key));
        assertArrayEquals(new byte[]{1, 2, 3}, binaries.load(key, 7).bytes());
        assertArrayEquals(original, Files.readAllBytes(directory.resolve(key + ".bin")));
        assertEquals(LinkHintCache.FILE_BYTES, Files.size(directory.resolve(LinkHintCache.FILE_NAME)));
    }

    private static void rehash(byte[] bytes) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        digest.update(bytes, 0, bytes.length - 32);
        System.arraycopy(digest.digest(), 0, bytes, bytes.length - 32, 32);
    }
}
