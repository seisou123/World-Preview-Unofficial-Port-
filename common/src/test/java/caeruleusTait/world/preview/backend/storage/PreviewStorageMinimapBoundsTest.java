package caeruleusTait.world.preview.backend.storage;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static caeruleusTait.world.preview.backend.WorkManager.Y_BLOCK_SHIFT;
import static org.junit.jupiter.api.Assertions.*;

/** Bounds-only tests: no graphics device, Minecraft bootstrap or NativeImage is required. */
class PreviewStorageMinimapBoundsTest {
    private static final int Y_MIN = -64;
    private static final int CELLS = PreviewSection.SIZE * PreviewSection.SIZE;

    @Test
    void compressedLatticesAndRandomMutationsMatchIndependentOldFullScanOracle() throws Exception {
        PreviewStorage storage = new PreviewStorage(Y_MIN, 320);
        Random random = new Random(0x424f554e4453L);
        List<PreviewSection> samples = new ArrayList<>();
        for (int y : new int[]{0, 64}) {
            for (int index = 0; index < 6; index++) {
                int qx = (index - 3) * PreviewSection.SIZE;
                int qz = (2 - index) * PreviewSection.SIZE;
                PreviewSection section = switch (index % 3) {
                    case 0 -> new PreviewSectionCompressed.Full(qx, qz);
                    case 1 -> new PreviewSectionCompressed.Half(qx, qz);
                    default -> new PreviewSectionCompressed.Quarter(qx, qz);
                };
                install(storage, y, PreviewStorage.FLAG_BIOME, section);
                samples.add(section);
            }
        }
        // Negative IDs and unwritten holes stay outside the bounds, including an empty cached section.
        for (int pass = 0; pass < 5; pass++) {
            for (PreviewSection section : samples) {
                int stride = PreviewSection.SIZE / section.size();
                for (int edit = 0; edit < 40; edit++) {
                    short value = switch (random.nextInt(5)) {
                        case 0 -> Short.MIN_VALUE;
                        case 1 -> (short) -1;
                        default -> (short) random.nextInt(8);
                    };
                    section.set(random.nextInt(section.size()) * stride,
                            random.nextInt(section.size()) * stride, value);
                }
                section.bumpWriteVersion();
            }
            for (int y : new int[]{0, 64, -64, -4096, 4096, 0}) {
                assertArrayEquals(oldFullScan(storage, y), storage.minimapBounds(y), "pass=" + pass + ", Y=" + y);
                assertArrayEquals(oldFullScan(storage, y), storage.minimapBounds(y), "cached Y=" + y);
            }
        }
    }

    @Test
    void compressedLastCellRetainsTheOldFourBlockSampleExtent() throws Exception {
        for (PreviewSection section : List.of(new PreviewSectionCompressed.Full(-64, -128),
                new PreviewSectionCompressed.Half(-64, -128), new PreviewSectionCompressed.Quarter(-64, -128))) {
            PreviewStorage storage = new PreviewStorage(Y_MIN, 320);
            install(storage, 0, PreviewStorage.FLAG_BIOME, section);
            assertNull(storage.minimapBounds(0));
            section.set(63, 63, (short) 0);
            section.bumpWriteVersion();
            int last = 64 - 64 / section.size();
            assertArrayEquals(new int[]{-256 + last * 4, -512 + last * 4,
                    -256 + last * 4 + 4, -512 + last * 4 + 4}, storage.minimapBounds(0));
            assertArrayEquals(oldFullScan(storage, 0), storage.minimapBounds(0));
        }
    }

    @Test
    void rowReductionMatchesFullScanAcrossDenseSparseAndEmptyRowsAtEveryStride() throws Exception {
        Random random = new Random(0x424f554e44534cL);
        for (PreviewSection section : List.of(new PreviewSectionFull(-128, -64),
                new PreviewSectionHalf(-128, -64), new PreviewSectionQuarter(-128, -64),
                new PreviewSectionCompressed.Full(-128, -64), new PreviewSectionCompressed.Half(-128, -64),
                new PreviewSectionCompressed.Quarter(-128, -64))) {
            PreviewStorage storage = new PreviewStorage(Y_MIN, 320);
            install(storage, 0, PreviewStorage.FLAG_BIOME, section);
            int stride = PreviewSection.SIZE / section.size();
            int last = PreviewSection.SIZE - stride;
            // The first and last occupied rows supply neither Z edge.
            section.set(stride, 2 * stride, (short) 0);
            section.set(3 * stride, 0, (short) 1);
            section.set(3 * stride, last, (short) 2);
            section.set(last, stride, (short) 3);
            section.set(0, 0, (short) -1);
            section.bumpWriteVersion();
            String type = section.getClass().getName();
            assertArrayEquals(oldFullScan(storage, 0), storage.minimapBounds(0), type);
            assertArrayEquals(new int[]{-512 + 4 * stride, -256, -512 + 4 * last + 4, -256 + 4 * last + 4},
                    storage.minimapBounds(0), type);

            // Force the backwards search to extend the prior maximum on a
            // later row, with holes above that row's final occupied cell.
            section.set(3 * stride, last, Short.MIN_VALUE);
            section.set(5 * stride, last - stride, (short) 4);
            section.bumpWriteVersion();
            assertArrayEquals(new int[]{-512 + 4 * stride, -256, -512 + 4 * last + 4,
                            -256 + 4 * (last - stride) + 4}, storage.minimapBounds(0), type);
            assertArrayEquals(oldFullScan(storage, 0), storage.minimapBounds(0), type);

            // Scope each oracle to one section so a bad row cannot be masked
            // by the extrema of another section. Sweep empty to fully dense.
            for (int populated : new int[]{0, 1, 8, 32, 64}) {
                for (int x = 0; x <= last; x += stride) {
                    for (int z = 0; z <= last; z += stride) {
                        short value = random.nextInt(64) < populated
                                ? (short) random.nextInt(8) : Short.MIN_VALUE;
                        section.set(x, z, value);
                    }
                }
                section.bumpWriteVersion();
                assertArrayEquals(oldFullScan(storage, 0), storage.minimapBounds(0), type + " density=" + populated);
            }
        }
    }

    @Test
    void exclusiveSampleEdgesKeepLegacySignedIntWrapping() throws Exception {
        int edgeQuart = Integer.MAX_VALUE >> 2;
        PreviewStorage storage = new PreviewStorage(Y_MIN, 320);
        PreviewSection section = new PreviewSectionFull(edgeQuart, edgeQuart);
        install(storage, 0, PreviewStorage.FLAG_BIOME, section);
        assertNull(storage.minimapBounds(0));
        section.set(63, 63, (short) 0);
        section.bumpWriteVersion();
        assertArrayEquals(new int[]{Integer.MAX_VALUE - 3, Integer.MAX_VALUE - 3,
                Integer.MIN_VALUE, Integer.MIN_VALUE}, storage.minimapBounds(0));
        section.set(61, 62, (short) 1);
        section.bumpWriteVersion();
        assertArrayEquals(new int[]{Integer.MAX_VALUE - 11, Integer.MAX_VALUE - 7,
                Integer.MAX_VALUE - 7, Integer.MAX_VALUE - 3}, storage.minimapBounds(0));
        assertArrayEquals(oldFullScan(storage, 0), storage.minimapBounds(0));

        PreviewStorage negative = new PreviewStorage(Y_MIN, 320);
        PreviewSection minimum = new PreviewSectionFull(Integer.MIN_VALUE >> 2, Integer.MIN_VALUE >> 2);
        minimum.set(0, 0, (short) 0);
        install(negative, 0, PreviewStorage.FLAG_BIOME, minimum);
        assertArrayEquals(new int[]{Integer.MIN_VALUE, Integer.MIN_VALUE,
                Integer.MIN_VALUE + 4, Integer.MIN_VALUE + 4}, negative.minimapBounds(0));
        assertArrayEquals(oldFullScan(negative, 0), negative.minimapBounds(0));

        PreviewStorage coarse = new PreviewStorage(Y_MIN, 320);
        PreviewSection quarter = new PreviewSectionCompressed.Quarter(-64, edgeQuart);
        quarter.set(63, 63, (short) 0);
        install(coarse, 0, PreviewStorage.FLAG_BIOME, quarter);
        assertArrayEquals(new int[]{-16, Integer.MAX_VALUE - 15, -12, Integer.MAX_VALUE - 11},
                coarse.minimapBounds(0), "quarter lattice never hits the wrapping full-resolution cell");
        assertArrayEquals(oldFullScan(coarse, 0), coarse.minimapBounds(0));
    }

    @Test
    void readCountsProveUnrelatedWritesNeverRescanAndOnlyChangedSectionsAreRead() throws Exception {
        PreviewStorage storage = new PreviewStorage(Y_MIN, 320);
        CountingSection first = counting(storage, 0, 0, 0);
        CountingSection changed = counting(storage, 0, 64, 0);
        CountingSection empty = counting(storage, 0, 128, 0);
        first.set(4, 8, (short) 0);
        changed.set(8, 12, (short) 1);
        int[] expected = {16, 32, 292, 52};
        assertArrayEquals(expected, storage.minimapBounds(0));
        assertOneBoundsScan(first);
        assertOneBoundsScan(changed);
        assertEquals(CELLS, empty.reads, "proving an empty section requires every cell");
        first.reads = changed.reads = empty.reads = 0;

        for (long flags : new long[]{PreviewStorage.FLAG_HEIGHT, PreviewStorage.FLAG_NOISE_TEMPERATURE,
                PreviewStorage.FLAG_STRUCT_START}) {
            PreviewSection unrelated = flags == PreviewStorage.FLAG_STRUCT_START
                    ? new PreviewSectionStructure(0, 0) : new PreviewSectionFull(0, 0);
            install(storage, 0, flags, unrelated);
            unrelated.bumpWriteVersion();
            storage.notifyWrite();
            assertArrayEquals(expected, storage.minimapBounds(0));
        }
        CountingSection otherLayer = counting(storage, 64, 0, 0);
        otherLayer.set(63, 63, (short) 7);
        otherLayer.bumpWriteVersion();
        storage.notifyWrite();
        assertArrayEquals(expected, storage.minimapBounds(0));
        assertEquals(0, first.reads + changed.reads + empty.reads + otherLayer.reads);

        changed.set(60, 60, (short) 2);
        changed.bumpWriteVersion();
        storage.notifyWrite();
        assertArrayEquals(new int[]{16, 32, 500, 244}, storage.minimapBounds(0));
        assertEquals(0, first.reads + empty.reads + otherLayer.reads);
        assertOneBoundsScan(changed);
        int changedReads = changed.reads;
        int[] returned = storage.minimapBounds(0);
        returned[0] = Integer.MAX_VALUE;
        assertArrayEquals(new int[]{16, 32, 500, 244}, storage.minimapBounds(0), "caller cannot mutate cached bounds");
        assertEquals(changedReads, changed.reads, "stable calls perform zero additional cell reads");
    }

    @Test
    void denseSectionReadsOnlyTheRowHeadsAndFirstRowTailEvenAfterPublication() throws Exception {
        PreviewStorage storage = new PreviewStorage(Y_MIN, 320);
        CountingSection section = counting(storage, 0, 0, 0);
        for (int x = 0; x < PreviewSection.SIZE; x++) {
            for (int z = 0; z < PreviewSection.SIZE; z++) section.set(x, z, (short) 0);
        }
        MinimapSnapshot before = storage.minimapSnapshot(0);
        assertArrayEquals(new int[]{0, 0, 256, 256}, before.bounds());
        assertEquals(PreviewSection.SIZE + 1, section.reads, "one front hit per row, first row alone needs its tail");

        section.reads = 0;
        section.set(23, 35, (short) 7); // This cell cannot alter any bound.
        section.bumpWriteVersion();
        storage.notifyWrite();
        MinimapSnapshot after = storage.minimapSnapshot(0);
        assertArrayEquals(before.bounds(), after.bounds());
        assertFalse(before.sameContent(after), "skipped interior reads must not hide a published color change");
        assertEquals(PreviewSection.SIZE + 1, section.reads, "a published version is scanned again");
        storage.minimapBounds(0);
        assertEquals(PreviewSection.SIZE + 1, section.reads, "same version must not trigger another scan");
    }

    @Test
    void additionsReplacementsRemovalsAndClearDiscardOldIdentityEvenAtEqualVersions() throws Exception {
        PreviewStorage storage = new PreviewStorage(Y_MIN, 320);
        CountingSection original = counting(storage, 0, 0, 0);
        original.set(0, 0, (short) 1);
        assertArrayEquals(new int[]{0, 0, 4, 4}, storage.minimapBounds(0));
        original.reads = 0;
        CountingSection added = counting(storage, 0, -64, 64);
        added.set(4, 8, (short) 2);
        assertArrayEquals(new int[]{-240, 0, 4, 292}, storage.minimapBounds(0));
        original.reads = added.reads = 0;

        CountingSection replacement = new CountingSection(0, 0);
        replacement.set(20, 30, (short) 3);
        assertEquals(original.writeVersion(), replacement.writeVersion());
        install(storage, 0, PreviewStorage.FLAG_BIOME, replacement);
        assertArrayEquals(new int[]{-240, 120, 84, 292}, storage.minimapBounds(0));
        assertEquals(0, original.reads + added.reads);
        assertOneBoundsScan(replacement);

        remove(storage, 0, added);
        assertArrayEquals(new int[]{80, 120, 84, 124}, storage.minimapBounds(0));
        Long2ObjectMap<PreviewBlock> layer = layer(storage, 0);
        synchronized (layer) { layer.clear(); }
        assertNull(storage.minimapBounds(0));
        // Reinsert the very same identity/version after clear: its prior bounds must have been pruned.
        replacement.set(20, 30, Short.MIN_VALUE);
        replacement.set(2, 3, (short) 4);
        replacement.reads = 0;
        install(storage, 0, PreviewStorage.FLAG_BIOME, replacement);
        assertArrayEquals(new int[]{8, 12, 12, 16}, storage.minimapBounds(0));
        assertOneBoundsScan(replacement);
    }

    @Test
    void clearingSampledCellsCanShrinkBoundsOrReturnToEmpty() throws Exception {
        PreviewStorage storage = new PreviewStorage(Y_MIN, 320);
        CountingSection section = counting(storage, 0, -64, -64);
        section.set(0, 0, (short) 0);
        section.set(63, 63, (short) 1);
        assertArrayEquals(new int[]{-256, -256, 0, 0}, storage.minimapBounds(0));
        section.set(0, 0, Short.MIN_VALUE);
        section.bumpWriteVersion();
        assertArrayEquals(new int[]{-4, -4, 0, 0}, storage.minimapBounds(0));
        section.set(63, 63, (short) -1);
        section.bumpWriteVersion();
        assertNull(storage.minimapBounds(0));
        section.reads = 0;
        assertNull(storage.minimapBounds(0));
        assertEquals(0, section.reads, "empty bounds are cached as well");
    }

    @Test
    void storageAndActualYLayerIdentitiesNeverShareCachedBounds() throws Exception {
        PreviewStorage first = new PreviewStorage(Y_MIN, 320), second = new PreviewStorage(Y_MIN, 320);
        CountingSection low = counting(first, 0, 0, 0);
        CountingSection high = counting(first, 64, 0, 0);
        CountingSection otherStorage = counting(second, 0, 0, 0);
        low.set(1, 2, (short) 0);
        high.set(10, 20, (short) 0);
        otherStorage.set(30, 40, (short) 0);
        assertEquals(first.writeCounter(), second.writeCounter());
        assertArrayEquals(new int[]{4, 8, 8, 12}, first.minimapBounds(0));
        low.reads = 0;
        assertArrayEquals(new int[]{4, 8, 8, 12}, first.minimapBounds(7));
        assertEquals(0, low.reads, "Y values in the same physical storage layer may reuse bounds");
        assertArrayEquals(new int[]{40, 80, 44, 84}, first.minimapBounds(64));
        assertArrayEquals(new int[]{120, 160, 124, 164}, second.minimapBounds(0));
        assertArrayEquals(new int[]{4, 8, 8, 12}, first.minimapBounds(0));
        assertOneBoundsScan(low); // Returning to the discarded layer must read again.
        assertNull(first.minimapBounds(-4096));
    }

    @Test
    void concurrentPublicationRetriesAnAlreadyVisitedCellOutsideLayerAndBlockLocks() throws Exception {
        PreviewStorage storage = new PreviewStorage(Y_MIN, 320);
        CountingSection section = counting(storage, 0, 0, 0);
        CountDownLatch readOldCell = new CountDownLatch(1), published = new CountDownLatch(1);
        section.afterNextRead = () -> { readOldCell.countDown(); await(published); };
        var executor = Executors.newSingleThreadExecutor();
        try {
            var writer = executor.submit(() -> {
                await(readOldCell);
                // This would deadlock until the test timeout if the per-cell scan held either lock.
                synchronized (section.layerMonitor) {
                    synchronized (section.blockMonitor) {
                        section.set(0, 0, (short) 7);
                        section.bumpWriteVersion();
                    }
                }
                storage.notifyWrite();
                published.countDown();
            });
            assertArrayEquals(new int[]{0, 0, 4, 4}, storage.minimapBounds(0),
                    "the retry must see the cell missed before publication");
            writer.get(5, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
        assertEquals(2, section.originReads, "the origin must be revisited after the concurrent write");
        int readsAfterRetry = section.reads;
        assertArrayEquals(new int[]{0, 0, 4, 4}, storage.minimapBounds(0));
        assertEquals(readsAfterRetry, section.reads, "the stable retry is cacheable");
    }

    @Test
    void repeatedConcurrentPublicationsHaveBoundedWorkAndNeverCacheAnUnstableScan() throws Exception {
        PreviewStorage storage = new PreviewStorage(Y_MIN, 320);
        CountingSection section = counting(storage, 0, 0, 0);
        section.afterEachOriginRead = () -> {
            section.set(0, 0, (short) 3);
            section.bumpWriteVersion();
            storage.notifyWrite();
        };
        assertFalse(storage.minimapSnapshot(0).stable());
        assertEquals(2, section.originReads, "repeated publications get exactly two attempts");
        assertTrue(section.reads <= 2 * CELLS, "neither attempt can read more than the full lattice");
        section.afterEachOriginRead = null;
        assertArrayEquals(new int[]{0, 0, 4, 4}, storage.minimapBounds(0));
        assertEquals(3, section.originReads, "an unstable result cannot claim the newest version");
        int readsAfterRetry = section.reads;
        storage.minimapBounds(0);
        assertEquals(readsAfterRetry, section.reads, "the new stable result is cached");
    }

    @Test
    void exactSnapshotsIgnoreIterationOrderButDetectEqualVersionReplacementRemovalAndClear() throws Exception {
        PreviewStorage storage = new PreviewStorage(Y_MIN, 320);
        CountingSection first = counting(storage, 0, 0, 0);
        CountingSection second = counting(storage, 0, 64, 0);
        first.set(0, 0, (short) 1);
        second.set(0, 0, (short) 2);
        MinimapSnapshot before = storage.minimapSnapshot(0);
        assertTrue(before.stable());
        assertTrue(before.versionsStillCurrent());
        Object layer = new Object();
        MinimapBoundsCache cache = new MinimapBoundsCache();
        MinimapSnapshot forward = cache.snapshot(storage, layer, List.of(first, second));
        MinimapSnapshot reverse = cache.snapshot(storage, layer, List.of(second, first));
        assertTrue(forward.sameContent(reverse), "membership order is not content");
        CountingSection replacement = new CountingSection(0, 0);
        replacement.set(0, 0, (short) 1);
        install(storage, 0, PreviewStorage.FLAG_BIOME, replacement);
        MinimapSnapshot replaced = storage.minimapSnapshot(0);
        assertArrayEquals(before.bounds(), replaced.bounds());
        assertFalse(before.sameContent(replaced), "same bounds and version do not establish identity");
        replacement.set(0, 0, (short) 7);
        replacement.bumpWriteVersion();
        assertFalse(replaced.versionsStillCurrent());
        MinimapSnapshot changed = storage.minimapSnapshot(0);
        assertFalse(changed.sameContent(replaced), "same bounds with a new biome ID must repaint");
        remove(storage, 0, second);
        assertFalse(changed.sameContent(storage.minimapSnapshot(0)));
        Long2ObjectMap<PreviewBlock> map = layer(storage, 0);
        synchronized (map) { map.clear(); }
        MinimapSnapshot empty = storage.minimapSnapshot(0);
        assertNull(empty.bounds());
        assertTrue(empty.sameContent(storage.minimapSnapshot(0)));
        assertFalse(empty.sameContent(before));
    }

    @Test
    void unstableBoundsCannotProduceASkippableSnapshotAndPublicBoundsAreDefensiveCopies() throws Exception {
        PreviewStorage storage = new PreviewStorage(Y_MIN, 320);
        CountingSection section = counting(storage, 0, 0, 0);
        section.afterEachOriginRead = () -> {
            section.set(0, 0, (short) 3);
            section.bumpWriteVersion();
        };
        MinimapSnapshot unstable = storage.minimapSnapshot(0);
        assertFalse(unstable.stable());
        assertFalse(unstable.versionsStillCurrent());
        assertFalse(unstable.sameContent(unstable));
        section.afterEachOriginRead = null;
        MinimapSnapshot stable = storage.minimapSnapshot(0);
        int[] bounds = stable.bounds();
        bounds[0] = 1000;
        assertArrayEquals(new int[]{0, 0, 4, 4}, stable.bounds());
        assertTrue(stable.sameContent(storage.minimapSnapshot(0)));
        assertFalse(stable.sameContent(unstable));
    }

    @Test
    void emptyPreallocationsAreInvisibleButRemainVersionRaceDependencies() throws Exception {
        PreviewStorage storage = new PreviewStorage(Y_MIN, 320);
        CountingSection painted = counting(storage, 0, 0, 0);
        painted.set(0, 0, (short) 1);
        painted.set(63, 63, (short) 2);
        MinimapSnapshot before = storage.minimapSnapshot(0);
        CountingSection empty = counting(storage, 0, 64, 0);
        MinimapSnapshot preallocated = storage.minimapSnapshot(0);
        assertTrue(preallocated.sameContent(before), "an empty preallocation paints no pixels");
        assertTrue(preallocated.versionsStillCurrent());
        empty.set(0, 0, (short) 3);
        empty.bumpWriteVersion();
        assertFalse(preallocated.versionsStillCurrent(), "empty reads still participate in race detection");
        assertFalse(preallocated.sameContent(storage.minimapSnapshot(0)), "empty-to-nonempty must change content");
    }

    @Test
    void loadedNonemptyVersionZeroSectionsAreNotFilteredAsPreallocations() throws Exception {
        PreviewStorage storage = new PreviewStorage(Y_MIN, 320);
        CountingSection old = counting(storage, 0, 0, 0);
        old.set(0, 0, (short) 1);
        old.set(63, 63, (short) 1);
        MinimapSnapshot before = storage.minimapSnapshot(0);
        PreviewSectionFull source = new PreviewSectionFull(0, 0);
        source.set(0, 0, (short) 1);
        source.set(4, 4, (short) 2);
        source.set(63, 63, (short) 1);
        source.bumpWriteVersion();
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        try (var out = new java.io.DataOutputStream(bytes)) { source.writeBinary(out); }
        PreviewSection loaded;
        try (var in = new java.io.DataInputStream(new java.io.ByteArrayInputStream(bytes.toByteArray()))) {
            loaded = PreviewSection.readBinary(in);
        }
        assertEquals(0, loaded.writeVersion(), "real binary loading does not copy live value versions");
        assertEquals(2, loaded.get(4, 4));
        install(storage, 0, PreviewStorage.FLAG_BIOME, loaded);
        MinimapSnapshot after = storage.minimapSnapshot(0);
        assertArrayEquals(before.bounds(), after.bounds());
        assertFalse(after.sameContent(before), "nonempty identity matters even when version is zero");
        assertTrue(after.sameContent(storage.minimapSnapshot(0)));
    }

    /** Literal old scan, independent of cache/selector/version logic. */
    private static int[] oldFullScan(PreviewStorage storage, int y) throws Exception {
        Long2ObjectMap<PreviewBlock> layer = layer(storage, y);
        if (layer == null) return null;
        int minX = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
        synchronized (layer) {
            for (var entry : layer.long2ObjectEntrySet()) {
                if (((entry.getLongKey() >> PreviewStorage.FLAG_SHIFT) & PreviewStorage.FLAG_MASK)
                        != PreviewStorage.FLAG_BIOME) continue;
                for (PreviewSection section : entry.getValue().sectionsRaw()) {
                    if (section == null) continue;
                    int originX = section.quartX() * 4, originZ = section.quartZ() * 4;
                    int stride = PreviewSection.SIZE / section.size();
                    for (int x = 0; x < PreviewSection.SIZE; x += stride) {
                        for (int z = 0; z < PreviewSection.SIZE; z += stride) {
                            if (section.get(x, z) < 0) continue;
                            int bx = originX + x * 4, bz = originZ + z * 4;
                            minX = Math.min(minX, bx);
                            minZ = Math.min(minZ, bz);
                            maxX = Math.max(maxX, bx + 4);
                            maxZ = Math.max(maxZ, bz + 4);
                        }
                    }
                }
            }
        }
        return minX == Integer.MAX_VALUE ? null : new int[]{minX, minZ, maxX, maxZ};
    }

    @SuppressWarnings("unchecked")
    private static Long2ObjectMap<PreviewBlock> layer(PreviewStorage storage, int y) throws Exception {
        Field field = PreviewStorage.class.getDeclaredField("blocks");
        field.setAccessible(true);
        var layers = (Long2ObjectMap<PreviewBlock>[]) field.get(storage);
        int index = (y - Y_MIN) >> Y_BLOCK_SHIFT;
        return index < 0 || index >= layers.length ? null : layers[index];
    }

    /** Test-only membership changes; production code never mutates sectionsRaw(). */
    private static void install(PreviewStorage storage, int y, long flags, PreviewSection section) throws Exception {
        Long2ObjectMap<PreviewBlock> layer = layer(storage, y);
        synchronized (layer) {
            long key = PreviewStorage.quartPosToSectionLong(section.quartX(), section.quartZ(), flags);
            PreviewBlock block = layer.computeIfAbsent(key, ignored -> new PreviewBlock(flags));
            synchronized (block) {
                block.sectionsRaw()[slot(section)] = section;
            }
            if (section instanceof CountingSection counting) {
                counting.layerMonitor = layer;
                counting.blockMonitor = block;
            }
        }
    }

    private static void remove(PreviewStorage storage, int y, PreviewSection section) throws Exception {
        Long2ObjectMap<PreviewBlock> layer = layer(storage, y);
        synchronized (layer) {
            PreviewBlock block = layer.get(PreviewStorage.quartPosToSectionLong(
                    section.quartX(), section.quartZ(), PreviewStorage.FLAG_BIOME));
            synchronized (block) { block.sectionsRaw()[slot(section)] = null; }
        }
    }

    private static int slot(PreviewSection section) {
        return ((section.quartX() >> PreviewSection.SHIFT) & PreviewBlock.PREVIEW_BLOCK_MASK)
                * PreviewBlock.PREVIEW_BLOCK_SIZE
                + ((section.quartZ() >> PreviewSection.SHIFT) & PreviewBlock.PREVIEW_BLOCK_MASK);
    }

    private static CountingSection counting(PreviewStorage storage, int y, int qx, int qz) throws Exception {
        CountingSection section = new CountingSection(qx, qz);
        install(storage, y, PreviewStorage.FLAG_BIOME, section);
        return section;
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS), "publication handshake timed out");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    private static void assertOneBoundsScan(CountingSection section) {
        assertTrue(section.reads >= PreviewSection.SIZE && section.reads <= CELLS,
                "expected between one read per row and a full lattice scan, got " + section.reads);
    }

    private static final class CountingSection extends PreviewSectionFull {
        int reads, originReads;
        Object layerMonitor, blockMonitor;
        Runnable afterNextRead, afterEachOriginRead;

        CountingSection(int qx, int qz) { super(qx, qz); }

        @Override
        public short get(int x, int z) {
            assertFalse(Thread.holdsLock(layerMonitor), "per-cell reads must not hold the layer lock");
            assertFalse(Thread.holdsLock(blockMonitor), "per-cell reads must not hold the membership lock");
            reads++;
            short value = super.get(x, z);
            Runnable once = afterNextRead;
            afterNextRead = null;
            if (once != null) once.run();
            if (x == 0 && z == 0) {
                originReads++;
                if (afterEachOriginRead != null) afterEachOriginRead.run();
            }
            return value;
        }
    }
}
