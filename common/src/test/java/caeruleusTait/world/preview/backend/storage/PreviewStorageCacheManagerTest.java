package caeruleusTait.world.preview.backend.storage;

import caeruleusTait.world.preview.testing.TestBootstrap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class PreviewStorageCacheManagerTest {
    private static final int Y_MIN = -64;
    private static final int Y_MAX = 320;

    @TempDir
    Path directory;

    private PreviewStorageCacheManager manager;

    @BeforeEach
    void initialize() throws Exception {
        TestBootstrap.installWorldPreview();
        manager = new PreviewStorageCacheManager() {
            @Override
            public PreviewStorage loadPreviewStorage(long seed, int yMin, int yMax) {
                throw new UnsupportedOperationException();
            }

            @Override
            public void storePreviewStorage(long seed, PreviewStorage storage) {
                throw new UnsupportedOperationException();
            }

            @Override
            public Path cacheDir() {
                return directory;
            }
        };
    }

    @Test
    void savedPayloadAndCrcMatchBinaryAcrossBufferBoundaries() throws IOException {
        PreviewStorage original = fixture();
        byte[] expected = binary(original);
        assertTrue(expected.length > 2 * 8192, "fixture must cross multiple payload buffers");
        Path file = directory.resolve("cache.zip");

        manager.writeCacheFile(original, file);

        assertFalse(original.isDirtySinceSaved());
        assertFalse(Files.exists(directory.resolve("cache.zip.tmp")));
        try (ZipFile zip = new ZipFile(file.toFile())) {
            assertEquals(1, zip.size());
            ZipEntry entry = zip.getEntry(PreviewStorageCacheManager.CACHE_ZIP_ENTRY);
            assertNotNull(entry);
            assertEquals(ZipEntry.DEFLATED, entry.getMethod());
            byte[] actual;
            try (var input = zip.getInputStream(entry)) {
                actual = input.readAllBytes();
            }
            assertArrayEquals(expected, actual);
            CRC32 crc = new CRC32();
            crc.update(expected);
            assertEquals(crc.getValue(), entry.getCrc());
            assertEquals(expected.length, entry.getSize());
        }
        PreviewStorage restored = manager.readCacheFile(Y_MIN, Y_MAX, file);
        assertArrayEquals(expected, binary(restored));
        assertFalse(restored.isDirtySinceSaved());
    }

    @Test
    void readsUnbufferedZipWrittenByPreviousImplementation() throws IOException {
        PreviewStorage original = fixture();
        Path file = directory.resolve("previous.zip");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(file));
             DataOutputStream output = new DataOutputStream(zip)) {
            zip.putNextEntry(new ZipEntry("metadata"));
            zip.write(new byte[] {1, 2, 3});
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry(PreviewStorageCacheManager.CACHE_ZIP_ENTRY));
            original.writeBinary(output);
            output.flush();
            zip.closeEntry();
        }

        PreviewStorage restored = manager.readCacheFile(Y_MIN, Y_MAX, file);

        assertArrayEquals(binary(original), binary(restored));
        assertFalse(restored.isDirtySinceSaved());
        assertTrue(Files.exists(file));
    }

    @Test
    void rejectsWrongEntryCrcEvenWhenBinaryPayloadIsComplete() throws IOException {
        Path file = directory.resolve("wrong-crc.zip");
        writeZip(file, binary(fixture()));
        byte[] bytes = Files.readAllBytes(file);
        int descriptor = -1;
        for (int i = bytes.length - 16; i >= 0; i--) {
            if ((bytes[i] & 255) == 0x50 && (bytes[i + 1] & 255) == 0x4b
                    && (bytes[i + 2] & 255) == 0x07 && (bytes[i + 3] & 255) == 0x08) {
                descriptor = i;
                break;
            }
        }
        assertTrue(descriptor >= 0, "ZIP writer must emit a data descriptor");
        bytes[descriptor + 4] ^= 1;
        Files.write(file, bytes);

        PreviewStorage restored = manager.readCacheFile(Y_MIN, Y_MAX, file);

        assertEquals(0, restored.sampledCount(0));
        assertFalse(Files.exists(file));
        assertTrue(Files.exists(directory.resolve("wrong-crc.zip.corrupt")));
    }

    @Test
    void rejectsTruncatedBinaryInsideOtherwiseValidZip() throws IOException {
        byte[] payload = binary(fixture());
        Path file = directory.resolve("truncated.zip");
        writeZip(file, Arrays.copyOf(payload, payload.length - 1));

        PreviewStorage restored = manager.readCacheFile(Y_MIN, Y_MAX, file);

        assertEquals(0, restored.sampledCount(0));
        assertFalse(Files.exists(file));
        assertTrue(Files.exists(directory.resolve("truncated.zip.corrupt")));
    }

    @Test
    void failedWritePreservesPreviousCacheAndDirtyState() throws IOException {
        Path file = directory.resolve("failure.zip");
        manager.writeCacheFile(fixture(), file);
        byte[] previousFile = Files.readAllBytes(file);
        PreviewStorage failing = new PreviewStorage(Y_MIN, Y_MAX) {
            @Override
            public void writeBinary(DataOutputStream output) throws IOException {
                output.writeInt(BINARY_CACHE_MAGIC);
                throw new IOException("simulated write failure");
            }
        };
        failing.notifyWrite();

        manager.writeCacheFile(failing, file);

        assertArrayEquals(previousFile, Files.readAllBytes(file));
        assertTrue(failing.isDirtySinceSaved());
        assertFalse(Files.exists(directory.resolve("failure.zip.tmp")));
    }

    @Test
    void writesDuringSerializationRemainDirty() throws IOException {
        PreviewStorage original = new PreviewStorage(Y_MIN, Y_MAX) {
            @Override
            public void writeBinary(DataOutputStream output) throws IOException {
                super.writeBinary(output);
                notifyWrite();
            }
        };
        original.notifyWrite();
        Path file = directory.resolve("concurrent.zip");

        manager.writeCacheFile(original, file);

        assertTrue(Files.exists(file));
        assertEquals(2, original.writeCounter());
        assertTrue(original.isDirtySinceSaved());
    }

    @Test
    void missingFileReturnsCleanEmptyStorage() {
        Path file = directory.resolve("missing.zip");

        PreviewStorage restored = manager.readCacheFile(Y_MIN, Y_MAX, file);

        assertEquals(0, restored.sampledCount(0));
        assertFalse(restored.isDirtySinceSaved());
        assertFalse(Files.exists(file));
    }

    private static PreviewStorage fixture() {
        PreviewStorage storage = new PreviewStorage(Y_MIN, Y_MAX);
        for (int sectionIndex = 0; sectionIndex < 4; sectionIndex++) {
            int quartX = (sectionIndex - 2) * PreviewSection.SIZE;
            int quartZ = (sectionIndex % 2 - 1) * PreviewSection.SIZE;
            PreviewSection section = storage.section4(quartX, 0, quartZ,
                    sectionIndex == 3 ? PreviewStorage.FLAG_HEIGHT : PreviewStorage.FLAG_BIOME);
            for (int x = 0; x < PreviewSection.SIZE; x++) {
                for (int z = 0; z < PreviewSection.SIZE; z++) {
                    short value = (short) ((sectionIndex * 37 + x * 13 + z * 19) % 251);
                    section.set(x, z, (x + z) % 31 == 0 ? Short.MIN_VALUE : value);
                }
            }
        }
        storage.notifyWrite();
        return storage;
    }

    private static byte[] binary(PreviewStorage storage) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(bytes)) {
            storage.writeBinary(output);
        }
        return bytes.toByteArray();
    }

    private static void writeZip(Path file, byte[] payload) throws IOException {
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(file))) {
            zip.putNextEntry(new ZipEntry(PreviewStorageCacheManager.CACHE_ZIP_ENTRY));
            zip.write(payload);
            zip.closeEntry();
        }
    }
}
