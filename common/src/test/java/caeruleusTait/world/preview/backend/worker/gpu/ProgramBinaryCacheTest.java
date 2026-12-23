// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker.gpu;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

/** Runs with no GL context, Minecraft bootstrap, native libraries or loader singleton. */
class ProgramBinaryCacheTest {
    @TempDir
    Path directory;

    private static String key(String source) {
        return ProgramBinaryCache.key(source, "vendor", "renderer", "driver", 7);
    }

    @Test
    void everyCompatibilityFieldParticipatesInKey() {
        String original = key("#version 430\nvoid main(){}");
        assertNotEquals(original, key("#version 450\nvoid main(){}"));
        assertNotEquals(original, ProgramBinaryCache.key("#version 430\nvoid main(){}", "other", "renderer", "driver", 7));
        assertNotEquals(original, ProgramBinaryCache.key("#version 430\nvoid main(){}", "vendor", "other", "driver", 7));
        assertNotEquals(original, ProgramBinaryCache.key("#version 430\nvoid main(){}", "vendor", "renderer", "other", 7));
        assertNotEquals(original, ProgramBinaryCache.key("#version 430\nvoid main(){}", "vendor", "renderer", "driver", 8));
        assertNotEquals(ProgramBinaryCache.key("a\0b", "c", "", "", 7),
                ProgramBinaryCache.key("a", "b\0c", "", "", 7));
        assertEquals(64, original.length());
    }

    @Test
    void roundTripAndReplacementLeaveNoTemporaryFiles() throws Exception {
        ProgramBinaryCache cache = new ProgramBinaryCache(directory);
        assertTrue(cache.store(key("shader"), 7, new byte[]{1, 2, 3}));
        assertArrayEquals(new byte[]{1, 2, 3}, cache.load(key("shader"), 7).bytes());
        assertTrue(cache.store(key("shader"), 7, new byte[]{4, 5}));
        assertArrayEquals(new byte[]{4, 5}, cache.load(key("shader"), 7).bytes());
        try (var paths = Files.list(directory)) {
            assertEquals(1, paths.count());
        }
    }

    @Test
    void writeOpenRejectsSymbolicLinkWithoutTouchingTarget() throws Exception {
        Path target = directory.resolve("target.bin");
        Path link = directory.resolve("link.bin");
        byte[] sentinel = {11, 22, 33};
        Files.write(target, sentinel);
        try {
            Files.createSymbolicLink(link, target.getFileName());
        } catch (FileSystemException | UnsupportedOperationException | SecurityException e) {
            Assumptions.assumeTrue(false, "Symbolic links unavailable: " + e);
        }

        assertThrows(IOException.class, () -> ProgramBinaryCache.openForWriteNoFollow(link));
        assertArrayEquals(sentinel, Files.readAllBytes(target));
    }

    @Test
    void corruptionSchemaKeyFormatLengthAndHashAreRejected() throws Exception {
        ProgramBinaryCache cache = new ProgramBinaryCache(directory);
        String key = key("shader");
        Path file = directory.resolve(key + ".bin");
        assertTrue(cache.store(key, 7, new byte[]{1, 2, 3, 4}));
        byte[] valid = Files.readAllBytes(file);
        // Magic, schema, format, payload length, embedded cache key, payload hash and payload itself.
        for (int offset : new int[]{0, 4, 8, 12, 16, 48, ProgramBinaryCache.HEADER_BYTES}) {
            byte[] corrupt = valid.clone();
            corrupt[offset] ^= 1;
            Files.write(file, corrupt);
            assertNull(cache.load(key, 7), "offset " + offset);
            assertFalse(Files.exists(file), "invalid file must be discarded after closing its channel");
        }
        Files.write(file, new byte[ProgramBinaryCache.HEADER_BYTES + 1]);
        assertNull(cache.load(key, 7));
        assertFalse(Files.exists(file));
        Files.write(file, valid);
        assertNull(cache.load(key, 8));
    }

    @Test
    void sparseOversizedFileIsRejectedBeforePayloadAllocation() throws Exception {
        ProgramBinaryCache cache = new ProgramBinaryCache(directory, 16, 4, 512);
        Path file = directory.resolve(key("huge") + ".bin");
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            channel.position(1L << 30);
            channel.write(ByteBuffer.wrap(new byte[]{0}));
        }
        assertNull(cache.load(key("huge"), 7));
        assertFalse(Files.exists(file));
        assertFalse(cache.prepare(key("huge"), 17));
        assertFalse(cache.store(key("huge"), 7, new byte[17]));
    }

    @Test
    void oversizedReplacementIsDiscardedBeforeReservingSpace() throws Exception {
        String key = key("oversized-replacement");
        ProgramBinaryCache cache = new ProgramBinaryCache(directory, 16, 4, 512);
        Path file = directory.resolve(key + ".bin");
        Files.write(file, new byte[ProgramBinaryCache.HEADER_BYTES + 32]);

        assertTrue(cache.prepare(key, 4));
        assertFalse(Files.exists(file));
        assertTrue(cache.store(key, 7, new byte[]{1, 2, 3, 4}));
        assertArrayEquals(new byte[]{1, 2, 3, 4}, cache.load(key, 7).bytes());
    }

    @Test
    void countAndTotalBytesStayBoundedIncludingTemporaryReplacement() throws Exception {
        ProgramBinaryCache cache = new ProgramBinaryCache(directory, 64, 3, 240);
        for (int i = 0; i < 12; i++) {
            assertTrue(cache.store(key("shader" + i), 7, new byte[32]));
        }
        try (var paths = Files.list(directory)) {
            List<Path> files = paths.toList();
            assertTrue(files.size() <= 3);
            long total = 0;
            for (Path file : files) {
                total += Files.size(file);
            }
            assertTrue(total <= 240);
        }
        assertArrayEquals(new byte[32], cache.load(key("shader11"), 7).bytes());
    }

    @Test
    void blockedPathAndUnboundedDirectoryAreSafeMisses() throws Exception {
        Path blocked = directory.resolve("regular-file");
        Files.write(blocked, new byte[]{1});
        ProgramBinaryCache cache = new ProgramBinaryCache(blocked);
        assertFalse(cache.store(key("shader"), 7, new byte[]{1}));
        assertNull(cache.load(key("shader"), 7));
        Path crowded = Files.createDirectory(directory.resolve("crowded"));
        for (int i = 0; i < 1025; i++) {
            Files.createFile(crowded.resolve("unrelated-" + i));
        }
        assertFalse(new ProgramBinaryCache(crowded).prepare(key("shader"), 1));
        assertNull(new ProgramBinaryCache(crowded).load(key("shader"), 7));
    }

    @Test
    void concurrentWritersPublishOnlyWholeVerifiedBinaries() throws Exception {
        ProgramBinaryCache cache = new ProgramBinaryCache(directory);
        var executor = Executors.newFixedThreadPool(4);
        try {
            List<Future<Boolean>> results = new ArrayList<>();
            for (int i = 0; i < 16; i++) {
                final byte value = (byte) i;
                results.add(executor.submit(() -> cache.store(key("same"), 7, new byte[]{value, value})));
            }
            for (Future<Boolean> result : results) {
                assertTrue(result.get());
            }
            byte[] bytes = cache.load(key("same"), 7).bytes();
            assertEquals(bytes[0], bytes[1]);
            try (var files = Files.list(directory)) {
                assertEquals(1, files.count());
            }
        } finally {
            executor.shutdownNow();
        }
    }
}
