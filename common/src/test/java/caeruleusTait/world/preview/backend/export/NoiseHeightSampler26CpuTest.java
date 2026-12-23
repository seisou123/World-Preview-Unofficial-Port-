// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.export;

import caeruleusTait.world.preview.backend.stubs.EmptyAquifer;
import caeruleusTait.world.preview.backend.worker.SampleUtils;
import com.mojang.serialization.MapCodec;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.TagKey;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import net.minecraft.util.Interval;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityBufferPool;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.DfRewriteRule;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunctions;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.IntPredicate;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** CPU-only export regression tests; no graphics device or server is created. */
class NoiseHeightSampler26CpuTest {
    private static HolderLookup.Provider lookup;
    private static NoiseGeneratorSettings settings;
    private static Field tagField;
    private static final Map<Holder.Reference<Block>, Set<TagKey<Block>>> originalTags = new HashMap<>();

    @BeforeAll
    static void bootstrap() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        lookup = VanillaRegistries.createWorldLookup();
        settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
        // Headless bootstrap does not bind datapack tags used by OCEAN_FLOOR_WG.
        tagField = Holder.Reference.class.getDeclaredField("tags");
        tagField.setAccessible(true);
        for (Block block : List.of(Blocks.STONE, Blocks.NETHERRACK, Blocks.END_STONE)) {
            final Holder.Reference<Block> holder = block.builtInRegistryHolder();
            @SuppressWarnings("unchecked") final Set<TagKey<Block>> tags =
                    (Set<TagKey<Block>>) tagField.get(holder);
            originalTags.put(holder, tags);
            final ReferenceOpenHashSet<TagKey<Block>> heightmapTags = new ReferenceOpenHashSet<>(tags);
            heightmapTags.add(BlockTags.BLOCKS_MOTION_IN_HEIGHTMAP);
            tagField.set(holder, heightmapTags);
        }
    }

    @AfterAll
    static void restoreTags() throws Exception {
        for (var entry : originalTags.entrySet()) tagField.set(entry.getKey(), entry.getValue());
    }

    @Test
    void higherIslandWinsOverStoneInsideEstimatedSurfaceBand() throws Exception {
        final SyntheticUtils utils = synthetic(y -> y == 80 || y == 180);
        final int[] out = {-777};
        new NoiseHeightSampler26(utils, -64, 319).fillGrid(0, 0, 1, 1, 1, out, () -> false);
        assertEquals(181, out[0], "the y80 hit must not hide the higher y180 island");
        assertEquals(0, utils.surfaceRequests, "surface estimates cannot safely bound the density scan");
    }

    @Test
    void rectangularSlabsDescendFromEffectiveTopIncludingPartialBottom() throws Exception {
        final SyntheticUtils utils = synthetic(y -> y == -61);
        final int[] out = {-777, -777, -777, -777, -777, -777, 12345};
        new NoiseHeightSampler26(utils, -61, 251).fillGrid(7, -8, 3, 3, 2, out, () -> false);
        assertArrayEquals(new int[]{-60, -60, -60, -60, -60, -60, 12345}, out);
        assertEquals(10, utils.volumes.size(), "one bulk volume per 32-block slab, not per column");
        for (int slab = 0; slab < utils.volumes.size(); slab++) {
            final DensityVolume volume = utils.volumes.get(slab);
            final int top = 251 - 32 * slab;
            final int bottom = Math.max(-61, top - 31);
            assertEquals(new DensityVolume(3, top - bottom + 1, 2, 7, bottom, -8, 3, 1, 3), volume);
        }
        assertEquals(0, utils.surfaceRequests);
    }

    @Test
    void aquiferSeesEveryLayerInStrictlyDescendingOrderUntilTopHit() throws Exception {
        final SyntheticUtils utils = synthetic(y -> y == 21 || y == -10);
        final List<Integer> layers = new ArrayList<>();
        utils.aquifer = new EmptyAquifer() {
            @Override
            public net.minecraft.world.level.block.state.BlockState computeSubstance(int x, int y, int z, double density) {
                layers.add(y);
                return super.computeSubstance(x, y, z, density);
            }
        };
        final int[] out = {-777};
        new NoiseHeightSampler26(utils, -61, 251).fillGrid(-5, 13, 1, 1, 1, out, () -> false);
        assertEquals(22, out[0]);
        assertEquals(251 - 21 + 1, layers.size());
        for (int i = 0; i < layers.size(); i++) assertEquals(251 - i, layers.get(i));
        assertEquals(8, utils.volumes.size(), "slabs below the hit must not be evaluated");
    }

    @Test
    void requestedRangeIsInclusiveClippedAndEmptyColumnsKeepExistingEstimate() throws Exception {
        for (int[] range : new int[][]{{-1000, 1000, 320}, {-61, 251, 181}, {80, 80, 81},
                {81, 179, -777}, {400, 500, -777}, {100, 99, -777}}) {
            final SyntheticUtils utils = synthetic(y -> y == -64 || y == 80 || y == 180 || y == 319);
            final int[] out = {-777, 9876};
            new NoiseHeightSampler26(utils, range[0], range[1]).fillGrid(0, 0, 1, 1, 1, out, () -> false);
            assertArrayEquals(new int[]{range[2], 9876}, out, "range=" + Arrays.toString(range));
            final int minY = Math.max(range[0], -64);
            final int maxY = Math.min(range[1], 319);
            if (minY > maxY) {
                assertTrue(utils.volumes.isEmpty());
                assertEquals(0, utils.regionRequests);
            } else {
                for (DensityVolume volume : utils.volumes) {
                    assertTrue(volume.minBlockY() >= minY && volume.maxBlockY() <= maxY);
                }
            }
        }
    }

    @Test
    void nanZeroAndNegativeDensityNeverPublishAHeight() throws Exception {
        final float[] air = {Float.NaN, Float.NEGATIVE_INFINITY, -0.0f, 0.0f, -1.0f};
        final SyntheticUtils utils = synthetic((x, y, z) -> x < air.length ? air[x]
                : y == 5 ? Float.POSITIVE_INFINITY : 0.0f);
        final int[] out = {-777, -777, -777, -777, -777, -777};
        new NoiseHeightSampler26(utils, -7, 21).fillGrid(0, 0, 1, 6, 1, out, () -> false);
        assertArrayEquals(new int[]{-777, -777, -777, -777, -777, 6}, out);
    }

    @Test
    void cancellationAfterVolumeEvaluationCannotPublishItsHeights() throws Exception {
        final SyntheticUtils utils = synthetic(y -> y == 180);
        final AtomicBoolean cancelled = new AtomicBoolean();
        utils.afterVolume = () -> cancelled.set(true);
        final NoiseHeightSampler26 probe = new NoiseHeightSampler26(utils, -64, 319);
        final int[] out = {-777, -777, -777, -777};
        assertThrows(CancellationException.class,
                () -> probe.fillGrid(0, 0, 1, 2, 2, out, cancelled::get));
        assertArrayEquals(new int[]{-777, -777, -777, -777}, out);
        utils.afterVolume = () -> {};
        probe.fillGrid(0, 0, 1, 2, 2, out, () -> false);
        assertArrayEquals(new int[]{181, 181, 181, 181}, out, "thread scratch must reset after cancellation");
    }

    @Test
    void cancellationBetweenSlabsDoesNotAcceptLowerStone() throws Exception {
        final SyntheticUtils utils = synthetic(y -> y == 80);
        final AtomicBoolean cancelled = new AtomicBoolean();
        utils.aquifer = new EmptyAquifer() {
            @Override
            public net.minecraft.world.level.block.state.BlockState computeSubstance(int x, int y, int z, double density) {
                if (y == 288) cancelled.set(true);
                return super.computeSubstance(x, y, z, density);
            }
        };
        final int[] out = {-777};
        assertThrows(CancellationException.class,
                () -> new NoiseHeightSampler26(utils, -64, 319).fillGrid(0, 0, 1, 1, 1, out, cancelled::get));
        assertEquals(-777, out[0]);
        assertEquals(1, utils.volumes.size());
    }

    @Test
    void failedUpperSlabReturnsItsBufferAndKeepsUnresolvedEstimate() throws Exception {
        final SyntheticUtils utils = synthetic((x, y, z) -> y == (x == 126 ? 231 : x == 127 ? 180 : 220)
                ? 1.0f : -1.0f);
        final TrackingPool pool = new TrackingPool();
        utils.pool = pool;
        utils.rejectVolume = volume -> volume.minBlockX() == 126 && volume.minBlockY() == 188;
        final int[] out = {-777, -777, -777};
        new NoiseHeightSampler26(utils, -61, 251).fillGrid(126, 0, 1, 3, 1, out, () -> false);
        assertArrayEquals(new int[]{232, -777, 221}, out);
        assertEquals(List.of(220, 188, 220), utils.volumes.stream().map(DensityVolume::minBlockY).toList(),
                "do not descend past the failed slab; do continue with the next region");
        assertEquals(3, pool.loans);
        assertEquals(pool.loans, pool.returns);
        assertTrue(pool.active.isEmpty(), "even the buffer passed to the failed bulk sampler is returned");
    }

    @Test
    void sparseNegativeAndIntegerBoundaryGridsRetainRowMajorOutput() throws Exception {
        for (int[] grid : new int[][]{{127, -129, 3, 2, 200}, {-137, -129, 17, 9, 5},
                {Integer.MAX_VALUE - 2, Integer.MIN_VALUE, 3, 2, 1},
                {Integer.MAX_VALUE, Integer.MAX_VALUE, 1, 1, 1},
                {-1000, 1000, 2, 2, 1000}}) {
            final SyntheticUtils utils = synthetic((x, y, z) -> y == syntheticHeight(x, z) - 1 ? 1.0f : -1.0f);
            final int[] out = new int[grid[2] * grid[3] + 1];
            Arrays.fill(out, -777);
            final int[] expected = out.clone();
            for (int iz = 0; iz < grid[3]; iz++) {
                for (int ix = 0; ix < grid[2]; ix++) {
                    expected[iz * grid[2] + ix] = syntheticHeight(grid[0] + ix * grid[4], grid[1] + iz * grid[4]);
                }
            }
            new NoiseHeightSampler26(utils, -7, 21).fillGrid(grid[0], grid[1], grid[4], grid[2], grid[3], out, () -> false);
            assertArrayEquals(expected, out, "grid=" + Arrays.toString(grid));
            assertTrue(utils.volumes.stream().allMatch(v -> v.sizeX() > 1 || v.stepBlockX() == 1));
            assertTrue(utils.volumes.stream().allMatch(v -> v.sizeZ() > 1 || v.stepBlockZ() == 1));
        }
    }

    @Test
    void sparseExtremeGridsVisitOnlyRequestedGroupsInOriginalOrder() throws Exception {
        for (int[] grid : new int[][]{
                {Integer.MIN_VALUE, Integer.MIN_VALUE, 2, 2, Integer.MAX_VALUE},
                {0, 0, 2, 2, Integer.MAX_VALUE},
                {-1, -129, 2, 3, 1_000_000_000},
                {Integer.MAX_VALUE - 600_000_000, Integer.MIN_VALUE, 2, 3, 300_000_000},
                {-257, -385, 4, 3, 129},
                {Integer.MAX_VALUE - 1000, Integer.MAX_VALUE - 1000, 3, 3, 499}}) {
            final SyntheticUtils utils = synthetic((x, y, z) -> y == syntheticHeight(x, z) - 1 ? 1.0f : -1.0f);
            final int count = grid[2] * grid[3];
            final int[] actual = new int[count + 1];
            Arrays.fill(actual, -777);
            final int[] expected = actual.clone();
            final List<ChunkPos> expectedGroups = new ArrayList<>();
            // Independent point-space oracle: no scanGroup/fromX arithmetic.
            for (int ix = 0; ix < grid[2]; ix++) {
                final int x = Math.toIntExact(grid[0] + (long) ix * grid[4]);
                for (int iz = 0; iz < grid[3]; iz++) {
                    final int z = Math.toIntExact(grid[1] + (long) iz * grid[4]);
                    expected[iz * grid[2] + ix] = syntheticHeight(x, z);
                    expectedGroups.add(new ChunkPos(Math.floorDiv(x, NoiseHeightSampler26.REGION_BLOCKS) * 8,
                            Math.floorDiv(z, NoiseHeightSampler26.REGION_BLOCKS) * 8));
                }
            }
            final AtomicInteger cancellationProbes = new AtomicInteger();
            final int budget = 32 * count;
            new NoiseHeightSampler26(utils, -7, 21).fillGrid(grid[0], grid[1], grid[4],
                    grid[2], grid[3], actual, () -> cancellationProbes.incrementAndGet() > budget);
            assertArrayEquals(expected, actual, "sparse grid=" + Arrays.toString(grid));
            assertEquals(expectedGroups, utils.regions, "same nonempty X-outer/Z-inner group order");
            assertEquals(count, utils.regionRequests);
            assertEquals(count, utils.volumes.size(), "one 29-layer slab per requested point");
            assertTrue(cancellationProbes.get() <= budget, "work must not grow with empty coordinate span");
        }
    }

    @Test
    void denseAndBoundaryStepsKeepContiguousGroupGeometryAndOrder() throws Exception {
        for (int step : new int[]{1, 3, 64, 127, 128}) {
            final int originX = -129, originZ = 127, width = 4, height = 3;
            final SyntheticUtils utils = synthetic(y -> y == 5);
            final int[] actual = new int[width * height];
            Arrays.fill(actual, -777);
            new NoiseHeightSampler26(utils, -7, 21).fillGrid(originX, originZ, step,
                    width, height, actual, () -> false);
            final List<ChunkPos> expectedGroups = new ArrayList<>();
            final List<DensityVolume> expectedVolumes = new ArrayList<>();
            // Enumerate requested points per group independently of the production
            // floorMod alignment calculation, retaining the old contiguous walk.
            final int groupBlocks = NoiseHeightSampler26.REGION_BLOCKS;
            for (int gx = Math.floorDiv(originX, groupBlocks);
                 gx <= Math.floorDiv(originX + (width - 1) * step, groupBlocks); gx++) {
                for (int gz = Math.floorDiv(originZ, groupBlocks);
                     gz <= Math.floorDiv(originZ + (height - 1) * step, groupBlocks); gz++) {
                    final List<Integer> xs = new ArrayList<>(), zs = new ArrayList<>();
                    for (int ix = 0; ix < width; ix++) {
                        int x = originX + ix * step;
                        if (Math.floorDiv(x, groupBlocks) == gx) xs.add(x);
                    }
                    for (int iz = 0; iz < height; iz++) {
                        int z = originZ + iz * step;
                        if (Math.floorDiv(z, groupBlocks) == gz) zs.add(z);
                    }
                    assertTrue(!xs.isEmpty() && !zs.isEmpty());
                    expectedGroups.add(new ChunkPos(gx * 8, gz * 8));
                    expectedVolumes.add(new DensityVolume(xs.size(), 29, zs.size(), xs.getFirst(), -7,
                            zs.getFirst(), xs.size() == 1 ? 1 : step, 1, zs.size() == 1 ? 1 : step));
                }
            }
            for (int value : actual) assertEquals(6, value);
            assertEquals(expectedGroups, utils.regions, "dense group order step=" + step);
            assertEquals(expectedVolumes, utils.volumes, "dense slab geometry step=" + step);
        }
    }

    @Test
    void sparseCancellationStopsBeforeLaterGroupsAndScratchCanBeReused() throws Exception {
        final SyntheticUtils utils = synthetic(y -> y == 5);
        final AtomicBoolean cancelled = new AtomicBoolean();
        utils.afterVolume = () -> cancelled.set(true);
        final NoiseHeightSampler26 probe = new NoiseHeightSampler26(utils, -7, 21);
        final int[] out = {-777, -777, -777, -777};
        assertThrows(CancellationException.class,
                () -> probe.fillGrid(-1, -129, Integer.MAX_VALUE, 2, 2, out, cancelled::get));
        assertArrayEquals(new int[]{-777, -777, -777, -777}, out);
        assertEquals(List.of(new ChunkPos(-8, -16)), utils.regions);
        utils.afterVolume = () -> {};
        utils.regions.clear();
        probe.fillGrid(-1, -129, Integer.MAX_VALUE, 2, 2, out, () -> false);
        assertArrayEquals(new int[]{6, 6, 6, 6}, out);
        assertEquals(4, utils.regions.size());
    }

    @Test
    void failedSparseGroupKeepsOnlyItsEstimateAndContinuesInOrder() throws Exception {
        final SyntheticUtils utils = synthetic(y -> y == 5);
        utils.rejectVolume = volume -> volume.minBlockX() == -1 && volume.minBlockZ() == -129;
        final int[] out = {-777, -777, -777, -777};
        new NoiseHeightSampler26(utils, -7, 21).fillGrid(-1, -129, Integer.MAX_VALUE,
                2, 2, out, () -> false);
        assertArrayEquals(new int[]{-777, 6, 6, 6}, out);
        assertEquals(4, utils.regionRequests);
        assertEquals(4, utils.volumes.size());
    }

    @Test
    void sparseRealWorldgenMatchesIndependentPerColumnSlabOracle() throws Exception {
        for (var preset : List.of(NoiseGeneratorSettings.OVERWORLD, NoiseGeneratorSettings.NETHER,
                NoiseGeneratorSettings.END, NoiseGeneratorSettings.FLOATING_ISLANDS)) {
            final NoiseGeneratorSettings presetSettings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(preset).value();
            for (long seed : new long[]{10292992L, -1L}) {
                final SampleUtils utils = worldState(seed, presetSettings);
                for (int[] grid : new int[][]{{-257, -385, 3, 2, 129}, {127, -129, 2, 3, 257},
                        {-32769, 16383, 2, 2, 65537}}) {
                    final int[] range = {-61, 251};
                    final int[] expected = vanillaSlabReference(utils, grid, range);
                    final int[] actual = new int[expected.length];
                    Arrays.fill(actual, -777);
                    new NoiseHeightSampler26(utils, range[0], range[1]).fillGrid(
                            grid[0], grid[1], grid[4], grid[2], grid[3], actual, () -> false);
                    assertArrayEquals(expected, actual, preset + " seed=" + seed + " sparse=" + Arrays.toString(grid));
                }
            }
        }
    }

    @Test
    void benchmarkSparseGroupWalkCountsAndTime() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(Boolean.getBoolean("worldpreview.sparseHeightGroupBench"),
                "opt-in: set -Dworldpreview.sparseHeightGroupBench=true");
        final int step = 131072, width = 2, height = 2;
        final int originX = -1, originZ = -129;
        final int repeats = Math.max(15, Integer.getInteger("worldpreview.sparseHeightGroupBenchRepeats", 20));
        final long[] legacyNs = new long[repeats], sparseNs = new long[repeats];
        final SyntheticUtils utils = synthetic(y -> y == 5);
        final NoiseHeightSampler26 probe = new NoiseHeightSampler26(utils, -7, 21);
        final int[] out = new int[width * height];
        final CountingCancellation polls = new CountingCancellation();
        long legacyVisits = 0, sparsePolls = 0;
        int sparseGroups = 0;
        for (int round = -5; round < repeats; round++) {
            // Alternate the two timed scopes. The legacy scope measures ONLY
            // its old group enumeration/cancellation overhead, not sampling;
            // it is a lower bound, never a full legacy/new speedup claim.
            for (int slot = 0; slot < 2; slot++) {
                final boolean legacy = ((round & 1) == 0) == (slot == 0);
                polls.calls = 0;
                utils.regions.clear();
                utils.volumes.clear();
                utils.regionRequests = 0;
                Arrays.fill(out, -777);
                final long start = System.nanoTime();
                if (legacy) {
                    final int blocks = NoiseHeightSampler26.REGION_BLOCKS;
                    for (int gx = Math.floorDiv(originX, blocks);
                         gx <= Math.floorDiv(originX + (width - 1) * step, blocks); gx++) {
                        for (int gz = Math.floorDiv(originZ, blocks);
                             gz <= Math.floorDiv(originZ + (height - 1) * step, blocks); gz++) {
                            if (polls.getAsBoolean()) throw new CancellationException();
                        }
                    }
                } else {
                    probe.fillGrid(originX, originZ, step, width, height, out, polls);
                }
                final long elapsed = System.nanoTime() - start;
                if (legacy) {
                    legacyVisits = polls.calls;
                    assertEquals(1025L * 1025L, legacyVisits);
                    if (round >= 0) legacyNs[round] = elapsed;
                } else {
                    sparsePolls = polls.calls;
                    sparseGroups = utils.regionRequests;
                    for (int value : out) assertEquals(6, value);
                    assertEquals(width * height, sparseGroups);
                    assertTrue(sparsePolls <= 32L * width * height);
                    if (round >= 0) sparseNs[round] = elapsed;
                }
            }
        }
        Arrays.sort(legacyNs);
        Arrays.sort(sparseNs);
        System.out.printf(java.util.Locale.ROOT,
                "SPARSE-HEIGHT-GROUP-BENCH points=%d step=%d repeats=%d legacy_group_visits=%d sparse_groups=%d"
                        + " sparse_cancel_polls=%d legacy_enumeration_only_median_ns=%d sparse_fill_median_ns=%d"
                        + " legacy_enumeration_only_min_ns=%d sparse_fill_min_ns=%d note=different_timing_scopes_no_speedup_ratio%n",
                width * height, step, repeats, legacyVisits, sparseGroups, sparsePolls,
                legacyNs[repeats / 2], sparseNs[repeats / 2], legacyNs[0], sparseNs[0]);
    }

    private static final class CountingCancellation implements BooleanSupplier {
        volatile long calls;
        @Override public boolean getAsBoolean() { calls++; return false; }
    }

    @Test
    void sharedProbeKeepsResolutionFlagsLocalToEachWorker() throws Exception {
        final SyntheticUtils utils = synthetic((x, y, z) -> y == syntheticHeight(x, z) - 1 ? 1.0f : -1.0f);
        final NoiseHeightSampler26 probe = new NoiseHeightSampler26(utils, -7, 21);
        try (var executor = Executors.newFixedThreadPool(4)) {
            final List<java.util.concurrent.Callable<int[]>> work = new ArrayList<>();
            for (int task = 0; task < 12; task++) {
                final int originX = -137 + task * 7;
                work.add(() -> {
                    final int[] out = new int[21];
                    probe.fillGrid(originX, -3, 3, 7, 3, out, () -> false);
                    for (int iz = 0; iz < 3; iz++) {
                        for (int ix = 0; ix < 7; ix++) {
                            assertEquals(syntheticHeight(originX + ix * 3, -3 + iz * 3), out[iz * 7 + ix]);
                        }
                    }
                    return out;
                });
            }
            for (var result : executor.invokeAll(work)) assertEquals(21, result.get().length);
        }
        assertEquals(0, utils.surfaceRequests);
    }

    @Test
    void bulkSamplingPreservesVanillaRectangularSlabBits() throws Exception {
        final int originX = -27, originZ = 5, width = 4, height = 3, step = 7, minY = -61, maxY = 251;
        final DensitySampler corners = sampler((x, y, z) -> {
            final long hash = (long) x * 73856093L ^ (long) y * 19349663L ^ (long) z * 83492791L;
            return ((int) (hash ^ (hash >>> 32)) & 0xffff) / 32768.0f - 1.0f;
        });
        final var state = RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), 0L, settings);
        final DensitySampler interpolated = state.getSampler(DensityFunctions.linearUpscale(new FixedFunction(corners), 4, 8));
        final int layers = maxY - minY + 1;
        final int[] expectedBits = new int[width * height * layers];
        final DensitySampler.Bound bound = interpolated.bind(SamplerContext.builder().build());
        for (int top = maxY; top >= minY; top -= 32) {
            final int bottom = Math.max(minY, top - 31);
            final DensityVolume volume = new DensityVolume(width, top - bottom + 1, height,
                    originX, bottom, originZ, step, 1, step);
            try (ScopedDensityBuffer buffer = bound.sampleVolume(volume)) {
                for (int iz = 0; iz < height; iz++) {
                    for (int ix = 0; ix < width; ix++) {
                        for (int y = bottom; y <= top; y++) {
                            expectedBits[(iz * width + ix) * layers + y - minY] =
                                    Float.floatToRawIntBits(buffer.get(volume.indexUnchecked(ix, y - bottom, iz)));
                        }
                    }
                }
            }
        }
        final int[] actualBits = new int[expectedBits.length];
        final int[] seen = new int[expectedBits.length];
        final SyntheticUtils utils = synthetic(y -> false);
        utils.sampler = interpolated;
        utils.aquifer = new EmptyAquifer() {
            @Override
            public net.minecraft.world.level.block.state.BlockState computeSubstance(int x, int y, int z, double density) {
                final int column = ((z - originZ) / step) * width + (x - originX) / step;
                final int index = column * layers + y - minY;
                actualBits[index] = Float.floatToRawIntBits((float) density);
                seen[index]++;
                return Blocks.AIR.defaultBlockState();
            }
        };
        final int[] out = new int[width * height];
        Arrays.fill(out, -777);
        new NoiseHeightSampler26(utils, minY, maxY).fillGrid(originX, originZ, step, width, height, out, () -> false);
        assertArrayEquals(expectedBits, actualBits, "export must preserve the vanilla volume's density bits");
        for (int count : seen) assertEquals(1, count);
        for (int value : out) assertEquals(-777, value);
    }

    @Test
    void realWorldgenMatchesPerColumnSlabReferenceAcrossPresetsAndRanges() throws Exception {
        for (var preset : List.of(NoiseGeneratorSettings.OVERWORLD, NoiseGeneratorSettings.NETHER,
                NoiseGeneratorSettings.END, NoiseGeneratorSettings.FLOATING_ISLANDS)) {
            final NoiseGeneratorSettings presetSettings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(preset).value();
            final SampleUtils utils = worldState(10292992L, presetSettings);
            for (int[] range : new int[][]{{-64, 319}, {-61, 251}, {64, 64}, {200, 207}}) {
                for (int[] grid : new int[][]{{-31, 17, 4, 3, 1}, {1233, -567, 3, 2, 7}, {-137, -129, 2, 5, 5}}) {
                    final int[] expected = vanillaSlabReference(utils, grid, range);
                    final int[] actual = new int[expected.length];
                    Arrays.fill(actual, -777);
                    new NoiseHeightSampler26(utils, range[0], range[1]).fillGrid(
                            grid[0], grid[1], grid[4], grid[2], grid[3], actual, () -> false);
                    assertArrayEquals(expected, actual, preset + " grid=" + Arrays.toString(grid)
                            + " range=" + Arrays.toString(range));
                }
            }
        }
    }

    private static int[] vanillaSlabReference(SampleUtils utils, int[] grid, int[] range) {
        final var noise = utils.noiseGeneratorSettings().noiseSettings();
        final int minY = Math.max(range[0], noise.minY());
        final int maxY = Math.min(range[1], noise.minY() + noise.height() - 1);
        final int[] heights = new int[grid[2] * grid[3]];
        Arrays.fill(heights, -777);
        if (minY > maxY) return heights;
        final DensitySampler.Bound bound = utils.getNoiseRegion(new ChunkPos(0, 0), 8, false).finalDensity();
        for (int iz = 0; iz < grid[3]; iz++) {
            for (int ix = 0; ix < grid[2]; ix++) {
                final int column = iz * grid[2] + ix;
                for (int top = maxY; top >= minY && heights[column] == -777; top -= 32) {
                    final int bottom = Math.max(minY, top - 31);
                    final DensityVolume volume = new DensityVolume(1, top - bottom + 1, 1,
                            grid[0] + ix * grid[4], bottom, grid[1] + iz * grid[4]);
                    try (ScopedDensityBuffer buffer = bound.sampleVolume(volume)) {
                        for (int y = top; y >= bottom; y--) {
                            if (buffer.get(y - bottom) > 0.0f) {
                                heights[column] = y + 1;
                                break;
                            }
                        }
                    }
                }
            }
        }
        return heights;
    }

    private static int syntheticHeight(int x, int z) {
        return (int) Math.floorMod((long) x * 13 + (long) z * 7, 20L) - 5;
    }

    private static SyntheticUtils synthetic(IntPredicate solidY) throws Exception {
        return synthetic((x, y, z) -> solidY.test(y) ? 1.0f : -1.0f);
    }

    private static SyntheticUtils synthetic(DensityAt density) throws Exception {
        final SyntheticUtils utils = allocate(SyntheticUtils.class);
        utils.volumes = Collections.synchronizedList(new ArrayList<>());
        utils.regions = Collections.synchronizedList(new ArrayList<>());
        utils.aquifer = new EmptyAquifer();
        utils.afterVolume = () -> {};
        utils.rejectVolume = volume -> false;
        final DensitySampler values = sampler(density);
        utils.sampler = new DensitySampler() {
            @Override
            public void sampleVolume(SamplerContext context, DensityBuffer output, DensityVolume volume) {
                utils.volumes.add(volume);
                if (utils.rejectVolume.test(volume)) throw new IllegalStateException("synthetic slab failure");
                values.sampleVolume(context, output, volume);
                utils.afterVolume.run();
            }

            @Override
            public float sampleValue(SamplerContext context, int x, int y, int z) {
                throw new AssertionError("export must use the bulk volume path");
            }
        };
        return utils;
    }

    private static DensitySampler sampler(DensityAt density) {
        return new DensitySampler() {
            @Override
            public void sampleVolume(SamplerContext context, DensityBuffer output, DensityVolume volume) {
                for (int iz = 0; iz < volume.sizeZ(); iz++) {
                    for (int ix = 0; ix < volume.sizeX(); ix++) {
                        for (int iy = 0; iy < volume.sizeY(); iy++) {
                            output.set(volume.indexUnchecked(ix, iy, iz), density.sample(volume.blockX(ix), volume.blockY(iy), volume.blockZ(iz)));
                        }
                    }
                }
            }

            @Override
            public float sampleValue(SamplerContext context, int x, int y, int z) {
                return density.sample(x, y, z);
            }
        };
    }

    private static SampleUtils worldState(long seed, NoiseGeneratorSettings presetSettings) throws Exception {
        final SampleUtils utils = allocate(SampleUtils.class);
        final Field settingsField = SampleUtils.class.getDeclaredField("noiseGeneratorSettings");
        settingsField.setAccessible(true);
        settingsField.set(utils, presetSettings);
        final Field stateField = SampleUtils.class.getDeclaredField("randomState");
        stateField.setAccessible(true);
        stateField.set(utils, RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), seed, presetSettings));
        return utils;
    }

    private static <T> T allocate(Class<T> type) throws Exception {
        final Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        final Field singleton = unsafeClass.getDeclaredField("theUnsafe");
        singleton.setAccessible(true);
        return type.cast(unsafeClass.getMethod("allocateInstance", Class.class)
                .invoke(singleton.get(null), type));
    }

    @FunctionalInterface
    private interface DensityAt {
        float sample(int x, int y, int z);
    }

    private record FixedFunction(DensitySampler sampler) implements DensityFunction {
        @Override public DensitySampler compileSampler(CompileContext context) { return sampler; }
        @Override public DensityFunction rewriteChildren(DfRewriteRule rule) { return this; }
        @Override public Interval range() { return Interval.of(-1.0f, 1.0f); }
        @Override public int domainAxes() { return ALL_AXES; }
        @Override public MapCodec<? extends DensityFunction> codec() { throw new UnsupportedOperationException(); }
    }

    private static final class TrackingPool extends DensityBufferPool {
        private final Set<ScopedDensityBuffer> active = Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        private int loans;
        private int returns;

        TrackingPool() { super(0); }

        @Override public ScopedDensityBuffer acquire(int size) {
            var buffer = super.acquire(size);
            assertTrue(active.add(buffer), "an active buffer cannot be borrowed twice");
            loans++;
            return buffer;
        }

        @Override public void release(ScopedDensityBuffer buffer) {
            assertTrue(active.remove(buffer), "release must match an active loan");
            returns++;
            super.release(buffer);
        }
    }

    /** Bypasses SampleUtils' server constructor while exercising the public probe. */
    private static final class SyntheticUtils extends SampleUtils {
        private DensitySampler sampler;
        private TrackingPool pool;
        private Aquifer aquifer;
        private List<DensityVolume> volumes;
        private List<ChunkPos> regions;
        private Runnable afterVolume;
        private java.util.function.Predicate<DensityVolume> rejectVolume;
        private int surfaceRequests;
        private int regionRequests;

        private SyntheticUtils() throws java.io.IOException {
            super(null, null, null, null, null, null, null);
        }

        @Override
        public NoiseGeneratorSettings noiseGeneratorSettings() {
            return settings;
        }

        @Override
        public DensitySampler.Bound preliminarySurfaceLevel() {
            surfaceRequests++;
            return sampler((x, y, z) -> 64.0f).bind(SamplerContext.builder().build());
        }

        @Override
        public NoiseRegion getNoiseRegion(ChunkPos startChunk, int numChunks, boolean keepAquifer) {
            regionRequests++;
            regions.add(startChunk);
            var context = SamplerContext.builder();
            if (pool != null) context = context.useBufferArena(pool);
            return new NoiseRegion(aquifer, sampler.bind(context.build()));
        }
    }
}
