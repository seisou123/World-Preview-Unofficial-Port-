package caeruleusTait.world.preview.client.gui.widgets;

import caeruleusTait.world.preview.backend.storage.MinimapSnapshot;
import caeruleusTait.world.preview.backend.storage.PreviewBlock;
import caeruleusTait.world.preview.backend.storage.PreviewSection;
import caeruleusTait.world.preview.backend.storage.PreviewSectionFull;
import caeruleusTait.world.preview.backend.storage.PreviewStorage;
import caeruleusTait.world.preview.backend.color.ColorMap;
import com.mojang.blaze3d.platform.NativeImage;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Exercises the real decision/commit path, faking only the graphics-device upload. */
class PreviewDataVisualizerMinimapUploadTest {
    @Test
    void unrelatedNotificationsDoNotRasterOrUploadAndChecksRemainAt250ms() throws Exception {
        Storage storage = fixture();
        Harness h = new Harness();
        assertTrue(h.tick(storage, 0, 1000));
        assertEquals(1, storage.snapshotCalls);
        for (long flag : new long[]{PreviewStorage.FLAG_HEIGHT, PreviewStorage.FLAG_NOISE_TEMPERATURE,
                PreviewStorage.FLAG_STRUCT_START}) {
            storage.publish(0, flag, 0, 0, (short) 3);
            assertFalse(h.tick(storage, 0, 1100));
        }
        assertEquals(1, storage.snapshotCalls, "suppressed checks must not consume changes");
        assertFalse(h.tick(storage, 0, 1250));
        assertEquals(2, storage.snapshotCalls);
        storage.publish(64, PreviewStorage.FLAG_BIOME, 0, 0, (short) 9);
        assertFalse(h.tick(storage, 0, 1260));
        assertFalse(h.tick(storage, 0, 1499));
        assertEquals(2, storage.snapshotCalls, "skip must advance lastCheck, independently of lastUpload");
        assertFalse(h.tick(storage, 0, 1500));
        assertEquals(3, storage.snapshotCalls);
        assertEquals(1, h.rasters);
        assertEquals(1, h.uploads);
    }

    @Test
    void cleanCheckAfterIdleDoesNotDelayTheNextBiomePublication() throws Exception {
        Storage storage = fixture();
        Harness h = new Harness();
        assertTrue(h.tick(storage, 0, 1000));
        assertFalse(h.tick(storage, 0, 5000));
        assertEquals(1, storage.snapshotCalls, "the idle check takes no snapshot");

        storage.publish(0, PreviewStorage.FLAG_BIOME, 4, 4, (short) 2);
        assertTrue(h.tick(storage, 0, 5001), "a clean check must not consume the cooldown window");
        assertEquals(2, storage.snapshotCalls);
        assertEquals(2, h.rasters);
        assertEquals(2, h.uploads);
    }

    @Test
    void changedSectionVersionRetriesEvenBeforeItsGlobalWriteNotification() throws Exception {
        Storage storage = fixture();
        Harness h = new Harness();
        var section = storage.getSectionIfExists(4, 0, 4, PreviewStorage.FLAG_BIOME);
        assertNotNull(section);
        long counter = storage.writeCounter();
        h.onUpload = () -> {
            section.set(4, 4, (short) 7);
            section.bumpWriteVersion();
        };
        assertTrue(h.tick(storage, 0, 1000));
        h.onUpload = null;

        assertFalse(h.tick(storage, 0, 1249));
        assertEquals(1, storage.snapshotCalls);
        assertEquals(counter, storage.writeCounter());
        assertTrue(h.tick(storage, 0, 1250), "retry needs no change in the global counter");
        assertEquals(2, storage.snapshotCalls);
        assertEquals(2, h.uploads);

        storage.notifyWrite();
        assertFalse(h.tick(storage, 0, 1500), "the late notification finds the uploaded content unchanged");
        assertEquals(3, storage.snapshotCalls);
        assertEquals(2, h.uploads);
    }

    @Test
    void sameBoundsBiomeChangesAreComparedAgainstTheLastSuccessfulUpload() throws Exception {
        Storage storage = fixture();
        Harness h = new Harness();
        h.tick(storage, 0, 1000);
        int[] bounds = storage.minimapBounds(0);
        storage.publish(0, PreviewStorage.FLAG_BIOME, 4, 4, (short) 2);
        assertArrayEquals(bounds, storage.minimapBounds(0));
        assertFalse(h.tick(storage, 0, 1249));
        assertTrue(h.tick(storage, 0, 1250));
        assertEquals(2, h.rasters);
        assertEquals(2, h.uploads);
        storage.notifyWrite();
        assertFalse(h.tick(storage, 0, 1500));
        assertEquals(2, h.uploads);
    }

    @Test
    void paletteTextureStorageAndYChangesStillPopulateTheImage() throws Exception {
        Storage first = fixture(), second = fixture();
        first.publish(64, PreviewStorage.FLAG_BIOME, 4, 4, (short) 1);
        second.notifyWrite(); // equal global counters, different storage identity
        assertEquals(first.writeCounter(), second.writeCounter());
        Harness h = new Harness();
        h.tick(first, 0, 1000);
        h.visualizer.updateRenderContext(new int[]{0xFF123456}, 400, 300, 1);
        assertTrue(h.tick(first, 0, 1001), "palette/context invalidation stays immediate");
        h.visualizer.minimapTextureRecreated();
        assertTrue(h.tick(first, 0, 1002), "a recreated/resized texture must not stay blank");
        assertTrue(h.tick(second, 0, 1252));
        assertTrue(h.tick(first, 64, 1502));
        assertTrue(h.tick(first, 0, 1752));
        assertEquals(6, h.uploads);
    }

    @Test
    void failedRasterOrUploadCannotCommitAndRetriesWithoutAnotherNotification() throws Exception {
        Storage storage = fixture();
        Harness h = new Harness();
        h.tick(storage, 0, 1000);
        storage.publish(0, PreviewStorage.FLAG_BIOME, 4, 4, (short) 2);
        h.failRaster = true;
        assertThrows(IllegalStateException.class, () -> h.tick(storage, 0, 1250));
        assertEquals(1, h.uploads);
        h.failRaster = false;
        h.failUpload = true;
        assertThrows(IllegalStateException.class, () -> h.tick(storage, 0, 1251));
        h.failUpload = false;
        assertTrue(h.tick(storage, 0, 1252));
        storage.notifyWrite();
        assertFalse(h.tick(storage, 0, 1502), "only the successful retry may be used for skipping");
        assertEquals(4, h.rasters);
        assertEquals(3, h.uploads, "one initial, one failed, one successful upload attempt");
    }

    @Test
    void publicationDuringRasterOrUploadAlwaysLeavesANextRefreshPending() throws Exception {
        for (boolean duringUpload : new boolean[]{false, true}) {
            Storage storage = fixture();
            Harness h = new Harness();
            Runnable publish = () -> {
                try {
                    storage.publish(0, PreviewStorage.FLAG_BIOME, 4, 4, (short) 7);
                } catch (Exception error) {
                    throw new AssertionError(error);
                }
            };
            if (duringUpload) h.onUpload = publish;
            else h.onRaster = publish;
            assertTrue(h.tick(storage, 0, 1000));
            h.onRaster = h.onUpload = null;
            assertFalse(h.tick(storage, 0, 1249));
            assertTrue(h.tick(storage, 0, 1250), "pre-raster version cannot claim a concurrent publication");
            storage.notifyWrite();
            assertFalse(h.tick(storage, 0, 1500));
            assertEquals(2, h.uploads);
        }
    }

    @Test
    void updatedPixelsMatchUnconditionalRasterIncludingTransparentAndMissingSamples() throws Exception {
        Storage storage = fixture();
        storage.publish(0, PreviewStorage.FLAG_BIOME, 0, 0, (short) 0);
        storage.publish(0, PreviewStorage.FLAG_BIOME, 63, 63, (short) 2);
        int[] palette = {0x00000000, 0xFF112233, 0xFF778899};
        PreviewDataVisualizer v = new PreviewDataVisualizer(null, null, null);
        int[] counts = new int[2];
        try (NativeImage actual = new NativeImage(64, 64, true);
             NativeImage expected = new NativeImage(64, 64, true)) {
            for (int round = 0; round < 5; round++) {
                long now = (1000L + round * 250) * 1_000_000;
                if (round == 1) storage.notifyWrite(); // no content change
                if (round == 2) storage.publish(0, PreviewStorage.FLAG_BIOME, 4, 4, (short) 2);
                if (round == 3) storage.publish(0, PreviewStorage.FLAG_BIOME, 0, 0, Short.MIN_VALUE);
                if (round == 4) storage.publish(0, PreviewStorage.FLAG_BIOME, 0, 0, (short) 0);
                int[] bounds = v.checkMinimapBounds(storage, 0, now);
                v.regenerateMinimap(now, () -> {
                    counts[0]++;
                    actual.fillRect(0, 0, 64, 64, ColorMap.argbToAbgr(0xFF0B0B12));
                    storage.fillMinimapImage(0, bounds[0], bounds[1], bounds[2] - bounds[0], bounds[3] - bounds[1],
                            palette, actual, 64, 64);
                }, () -> counts[1]++);
                // Independent decision oracle: always repaint from current storage.
                int[] current = storage.minimapBounds(0);
                expected.fillRect(0, 0, 64, 64, ColorMap.argbToAbgr(0xFF0B0B12));
                storage.fillMinimapImage(0, current[0], current[1], current[2] - current[0], current[3] - current[1],
                        palette, expected, 64, 64);
                for (int y = 0; y < 64; y++) for (int x = 0; x < 64; x++) {
                    assertEquals(expected.getPixelRGBA(x, y), actual.getPixelRGBA(x, y), "round=" + round + ", " + x + "," + y);
                }
            }
        }
        assertArrayEquals(new int[]{4, 4}, counts, "the unrelated notification skips both operations");
    }

    @Test
    void emptyBiomePreallocationWithHeightNotificationDoesNotRasterButItsFirstSampleDoes() throws Exception {
        Storage storage = fixture();
        Harness h = new Harness();
        assertTrue(h.tick(storage, 0, 1000));
        storage.install(0, new PreviewSectionFull(64, 0)); // preview render preallocation, no biome samples
        storage.publish(0, PreviewStorage.FLAG_HEIGHT, 0, 0, (short) 80);
        assertFalse(h.tick(storage, 0, 1250));
        assertEquals(1, h.rasters);
        assertEquals(1, h.uploads);
        storage.publish(0, PreviewStorage.FLAG_BIOME, 64, 0, (short) 2);
        assertTrue(h.tick(storage, 0, 1500), "a published first sample cannot remain invisible");
        assertEquals(2, h.rasters);
        assertEquals(2, h.uploads);
    }

    @Test
    void loadedNonemptyVersionZeroReplacementStillRastersWithUnchangedBounds() throws Exception {
        Storage storage = fixture();
        Harness h = new Harness();
        assertTrue(h.tick(storage, 0, 1000));
        int[] bounds = storage.minimapBounds(0);
        PreviewSectionFull loaded = new PreviewSectionFull(0, 0);
        loaded.set(0, 0, (short) 1);
        loaded.set(4, 4, (short) 2);
        loaded.set(63, 63, (short) 1);
        assertEquals(0, loaded.writeVersion());
        storage.install(0, loaded);
        storage.notifyWrite();
        assertArrayEquals(bounds, storage.minimapBounds(0));
        assertTrue(h.tick(storage, 0, 1250));
        assertEquals(2, h.rasters);
        assertEquals(2, h.uploads);
    }

    @Test
    void publicationIntoCapturedEmptySectionDuringUploadRemainsPending() throws Exception {
        Storage storage = fixture();
        storage.install(0, new PreviewSectionFull(64, 0));
        Harness h = new Harness();
        h.onUpload = () -> {
            try { storage.publish(0, PreviewStorage.FLAG_BIOME, 64, 0, (short) 2); }
            catch (Exception error) { throw new AssertionError(error); }
        };
        assertTrue(h.tick(storage, 0, 1000));
        h.onUpload = null;
        assertTrue(h.tick(storage, 0, 1250), "read/race dependencies must include the empty section");
        assertEquals(2, h.uploads);
    }

    private static Storage fixture() throws Exception {
        Storage storage = new Storage();
        storage.publish(0, PreviewStorage.FLAG_BIOME, 0, 0, (short) 1);
        storage.publish(0, PreviewStorage.FLAG_BIOME, 4, 4, (short) 1);
        storage.publish(0, PreviewStorage.FLAG_BIOME, 63, 63, (short) 1);
        return storage;
    }

    private static final class Harness {
        final PreviewDataVisualizer visualizer = new PreviewDataVisualizer(null, null, null);
        int rasters, uploads;
        boolean failRaster, failUpload;
        Runnable onRaster, onUpload;

        boolean tick(Storage storage, int y, long millis) {
            long now = millis * 1_000_000;
            visualizer.checkMinimapBounds(storage, y, now);
            return visualizer.regenerateMinimap(now, () -> {
                rasters++;
                if (failRaster) throw new IllegalStateException("raster failure");
                if (onRaster != null) onRaster.run();
            }, () -> {
                uploads++;
                if (failUpload) throw new IllegalStateException("upload failure");
                if (onUpload != null) onUpload.run();
            });
        }
    }

    private static final class Storage extends PreviewStorage {
        int snapshotCalls;

        Storage() { super(-64, 320); }

        @Override
        public MinimapSnapshot minimapSnapshot(int y) {
            snapshotCalls++;
            return super.minimapSnapshot(y);
        }

        @SuppressWarnings("unchecked")
        void install(int y, PreviewSection section) throws Exception {
            var field = PreviewStorage.class.getDeclaredField("blocks");
            field.setAccessible(true);
            var layers = (Long2ObjectMap<PreviewBlock>[]) field.get(this);
            var layer = layers[(y + 64) >> 3];
            synchronized (layer) {
                long key = quartPosToSectionLong(section.quartX(), section.quartZ(), FLAG_BIOME);
                PreviewBlock block = layer.computeIfAbsent(key, ignored -> new PreviewBlock(FLAG_BIOME));
                synchronized (block) {
                    int slot = ((section.quartX() >> 6) & 31) * 32 + ((section.quartZ() >> 6) & 31);
                    block.sectionsRaw()[slot] = section;
                }
            }
        }

        @SuppressWarnings("unchecked")
        void publish(int y, long flags, int qx, int qz, short value) throws Exception {
            var field = PreviewStorage.class.getDeclaredField("blocks");
            field.setAccessible(true);
            var layers = (Long2ObjectMap<PreviewBlock>[]) field.get(this);
            var layer = layers[(y + 64) >> 3];
            synchronized (layer) {
                long key = quartPosToSectionLong(qx, qz, flags);
                PreviewBlock block = layer.computeIfAbsent(key, ignored -> new PreviewBlock(flags));
                synchronized (block) {
                    int slot = ((qx >> 6) & 31) * 32 + ((qz >> 6) & 31);
                    PreviewSection section = block.sectionsRaw()[slot];
                    if (section == null) block.sectionsRaw()[slot] = section = new PreviewSectionFull(qx, qz);
                    section.set(qx - section.quartX(), qz - section.quartZ(), value);
                    section.bumpWriteVersion();
                }
            }
            notifyWrite();
        }
    }
}
