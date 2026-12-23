package caeruleusTait.world.preview.backend.storage;

import caeruleusTait.world.preview.WorldPreview;
import caeruleusTait.world.preview.testing.TestBootstrap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.SharedConstants;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

class PreviewStorageCacheIdentityTest {
    private static final long SEED = 42L;
    private static final String KNOWN_ID = "012345abcdef";

    @TempDir Path directory;

    @BeforeEach
    void installPreview() throws Exception {
        SharedConstants.tryDetectVersion();
        TestBootstrap.installWorldPreview();
    }

    @Test
    void missingContextHasNoCachePath() {
        assertNull(new TestProvider(() -> fail("cache directory must not be resolved"), null)
                .cacheFilePath(SEED));
    }

    @Test
    void missingIdentityNeverUsesTheLegacyFile() throws IOException {
        assertUnknownIdentitySkipsDisk(() -> null);
    }

    @Test
    void failedIdentityLookupNeverUsesTheLegacyFile() throws IOException {
        assertUnknownIdentitySkipsDisk(() -> { throw new IllegalStateException("identity unavailable"); });
    }

    @Test
    void knownIdentityKeepsTheExistingFilenameAndPayload() {
        PreviewStorageCacheManager provider = new TestProvider(() -> directory, () -> KNOWN_ID);
        String base = new TestProvider(() -> directory, () -> null).cacheFileCompatPart();
        Path file = provider.cacheFilePath(SEED);
        assertEquals(directory.resolve(SEED + "-" + base + "-" + KNOWN_ID + ".zip"), file);

        PreviewStorage original = storage((short) 7);
        provider.writeCacheFile(original, file);
        assertFalse(original.isDirtySinceSaved());
        assertEquals(7, value(provider.loadPreviewStorage(SEED, 0, 0)));
    }

    @Test
    void storageCanOnlyBeSavedAtItsBoundPathAndSamplingShape() {
        PreviewStorageCacheManager provider = new TestProvider(() -> directory, () -> KNOWN_ID);
        var target = provider.cacheTarget(SEED);
        var cache = new PreviewCacheIo(2, Runnable::run);
        var storage = cache.read(0, 0, target); // known path, ordinary miss
        var settings = WorldPreview.get().renderSettings();
        var config = WorldPreview.get().cfg();
        assertEquals(target.path(), storage.cacheWritePath(SEED, target.shape()));
        assertNull(storage.cacheWritePath(SEED + 1, target.shape()));
        assertNull(new PreviewStorage(0, 0).cacheWritePath(SEED, target.shape()));

        settings.setPixelsPerChunk(8); // render-only zoom, same stored lattice
        var renderOnly = provider.cacheTarget(SEED);
        assertNotEquals(target.path(), renderOnly.path());
        assertEquals(target.path(), storage.cacheWritePath(SEED, renderOnly.shape()));

        settings.setPixelsPerChunk(2);
        config.heightmapMinY++;
        config.enableCompression = true;
        var newTarget = provider.cacheTarget(SEED);
        assertNull(storage.cacheWritePath(SEED, newTarget.shape()));
        provider.storeBoundPreviewStorage(SEED, storage);
        assertFalse(Files.exists(newTarget.path()));

        var oldSection = storage.section4(64, 0, 0, PreviewStorage.FLAG_BIOME);
        var newSection = cache.read(0, 0, newTarget).section4(64, 0, 0, PreviewStorage.FLAG_BIOME);
        assertInstanceOf(PreviewSectionFull.class, oldSection);
        assertInstanceOf(PreviewSectionCompressed.Half.class, newSection);
    }

    @Test
    void wrongStrideFileIsAMissRatherThanAdoptingItsCompletionBits() throws IOException {
        PreviewStorageCacheManager provider = new TestProvider(() -> directory, () -> KNOWN_ID);
        var cache = new PreviewCacheIo(2, Runnable::run);
        net.minecraft.server.Bootstrap.bootStrap();
        var chunk = new ChunkPos(0, 0);
        var wrong = storage((short) 7);
        wrong.section4(chunk, 0, PreviewStorage.FLAG_BIOME).markCompleted(chunk);
        WorldPreview.get().renderSettings().setPixelsPerChunk(2);
        var target = provider.cacheTarget(SEED);
        cache.writeNow(wrong, target.path());
        assertEquals(7, value(cache.read(0, 0, target.path())), "the ZIP and binary payload are otherwise valid");

        var miss = cache.read(0, 0, target);
        assertEquals(Short.MIN_VALUE, value(miss));
        var section = miss.section4(chunk, 0, PreviewStorage.FLAG_BIOME);
        assertInstanceOf(PreviewSectionHalf.class, section);
        assertFalse(section.isCompleted(chunk));
        assertEquals(target.path(), miss.cacheWritePath(SEED, target.shape()));
        section.set(0, 0, (short) 12);
        section.markCompleted(chunk);
        miss.notifyWrite();
        cache.writeNow(miss, target.path());
        var restored = cache.read(0, 0, target);
        assertEquals(12, value(restored));
        assertTrue(restored.section4(chunk, 0, PreviewStorage.FLAG_BIOME).isCompletedFine(chunk));
    }

    private void assertUnknownIdentitySkipsDisk(Supplier<String> identity) throws IOException {
        PreviewStorageCacheManager provider = new TestProvider(
                () -> fail("unknown identity must not resolve the cache directory"), identity);
        Path legacy = directory.resolve(SEED + "-" + provider.cacheFileCompatPart() + ".zip");
        provider.writeCacheFile(storage((short) 7), legacy);
        assertEquals(7, value(provider.readCacheFile(0, 0, legacy)));
        byte[] before = Files.readAllBytes(legacy);

        assertNull(provider.cacheFilePath(SEED));
        assertEquals(Short.MIN_VALUE, value(provider.loadPreviewStorage(SEED, 0, 0)));
        PreviewStorage unsaved = storage((short) 9);
        provider.storePreviewStorage(SEED, unsaved);
        assertTrue(unsaved.isDirtySinceSaved());
        assertArrayEquals(before, Files.readAllBytes(legacy));
        try (var files = Files.list(directory)) {
            assertEquals(List.of(legacy), files.toList());
        }
    }

    /** Exercises the same key and I/O helpers as the built-in provider without creating a screen. */
    private record TestProvider(Supplier<Path> root, Supplier<String> identity)
            implements PreviewStorageCacheManager {
        @Override public String cacheIdentityKey() {
            return identity == null ? PreviewStorageCacheManager.super.cacheIdentityKey() : identity.get();
        }
        @Override public Path cacheDir() { return root.get(); }
        @Override public PreviewStorage loadPreviewStorage(long seed, int yMin, int yMax) {
            return readCacheFile(yMin, yMax, cacheFilePath(seed));
        }
        @Override public void storePreviewStorage(long seed, PreviewStorage storage) {
            PreviewStorageCacheManager.writeCacheAsync(this, storage, cacheFilePath(seed));
        }
    }

    private static PreviewStorage storage(short value) {
        PreviewStorage storage = new PreviewStorage(0, 0);
        storage.section4(0, 0, 0, PreviewStorage.FLAG_BIOME).set(0, 0, value);
        storage.notifyWrite();
        return storage;
    }

    private static short value(PreviewStorage storage) {
        return storage.getRawData4(0, 0, 0, PreviewStorage.FLAG_BIOME);
    }
}
