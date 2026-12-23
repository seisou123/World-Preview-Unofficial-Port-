// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker;

import net.minecraft.SharedConstants;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensitySamplerSet;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Compares 26.3's per-block {@code sampleValue} height scan (the current
 * {@code HeightmapWorkUnit} loop) with a bulk {@code sampleVolume} scan.
 *
 * <p>The compiled {@code InterpolatedFunction} sampler recomputes its eight
 * cell corners and allocates a volume/buffer on <b>every</b> non-corner
 * {@code sampleValue} call. A bulk volume evaluates the corner lattice once
 * per cell and fills the block positions with a linear ramp, which is the path
 * worldgen itself uses. This test measures both the speed difference and
 * whether the two paths disagree anywhere (the interpolation association order
 * differs: {@code fillCell} is z-x-y, {@code Mth.lerp3} is x-y-z).</p>
 */
class BulkDensityScanTest {

    private static final long SEED = 10292992L;
    private static HolderLookup.Provider lookup;
    private static NoiseGeneratorSettings overworld;

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        lookup = VanillaRegistries.createWorldLookup();
        overworld = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(NoiseGeneratorSettings.OVERWORLD)
                .value();
    }

    @Test
    void bulkScanMatchesPerBlockAcrossSeeds() {
        final long[] seeds = {SEED, 1L, -12345L};
        final int[][] origins = {{0, 0}, {-32, 16}, {1234, -567}};
        final int minY = overworld.noiseSettings().minY();
        final int maxY = minY + overworld.noiseSettings().height() - 1;
        int total = 0;
        int mismatches = 0;
        for (long seed : seeds) {
            final RandomState randomState = RandomState.createForTesting(
                    lookup.lookupOrThrow(Registries.NOISE), seed, overworld);
            final DensitySamplerSet samplers = randomState.samplersWithContext(
                    SamplerContext.builder().enableCaches().build());
            final DensitySampler.Bound density =
                    samplers.get(overworld.noiseRouter().finalDensity());
            for (int[] origin : origins) {
                for (int stride : new int[]{4, 1}) {
                    final int pts = 16 / stride;
                    final int[] reference = blockHeights(density,
                            origin[0], origin[1], pts, stride, minY, maxY);
                    final int[] bulk = BulkDensityScan.topSolidHeights(density,
                            origin[0], origin[1], pts, stride, minY, maxY);
                    for (int i = 0; i < reference.length; i++) {
                        total++;
                        if (reference[i] != bulk[i]) {
                            mismatches++;
                            if (mismatches <= 12) {
                                final int x = origin[0] + (i / pts) * stride;
                                final int z = origin[1] + (i % pts) * stride;
                                System.out.println("BULK mismatch at seed=" + seed
                                        + " " + x + "," + z
                                        + ": block=" + reference[i] + " bulk=" + bulk[i]
                                        + " d(block-1)=" + density.sampleValue(x, reference[i] - 1, z));
                            }
                        }
                    }
                }
            }
        }
        System.out.println("BULK check: " + total + " columns, " + mismatches + " mismatches");
        assertEquals(0, mismatches, "bulk volume scan must reproduce the per-block scan");
    }

    @Test
    void printBulkScanTiming() {
        final int minY = overworld.noiseSettings().minY();
        final int maxY = minY + overworld.noiseSettings().height() - 1;
        final RandomState randomState = RandomState.createForTesting(
                lookup.lookupOrThrow(Registries.NOISE), SEED, overworld);
        final DensitySamplerSet samplers = randomState.samplersWithContext(
                SamplerContext.builder().enableCaches().build());
        final DensitySampler.Bound density =
                samplers.get(overworld.noiseRouter().finalDensity());
        final int pts = 4;
        final int stride = 4;

        // Warm up both paths on a different origin.
        blockHeights(density, 512, 512, pts, stride, minY, maxY);
        BulkDensityScan.topSolidHeights(density, 512, 512, pts, stride, minY, maxY);

        final long blockStart = System.nanoTime();
        final int[] reference = blockHeights(density, 0, 0, pts, stride, minY, maxY);
        final long blockEnd = System.nanoTime();
        final long bulkStart = System.nanoTime();
        final int[] bulk = BulkDensityScan.topSolidHeights(density, 0, 0, pts, stride, minY, maxY);
        final long bulkEnd = System.nanoTime();
        assertTrue(Arrays.equals(reference, bulk), "bulk and per-block heights must agree");
        System.out.printf("BULK timing: per-block %.3f ms, bulk %.3f ms (%d columns)%n",
                (blockEnd - blockStart) / 1e6, (bulkEnd - bulkStart) / 1e6, reference.length);
    }

    @Test
    void productionSlabSelectionMatchesPerBlockAcrossAlignedAndPartialRanges() {
        final RandomState randomState = RandomState.createForTesting(
                lookup.lookupOrThrow(Registries.NOISE), SEED, overworld);
        final DensitySamplerSet samplers = randomState.samplersWithContext(
                SamplerContext.builder().enableCaches().build());
        final DensitySampler.Bound density =
                samplers.get(overworld.noiseRouter().finalDensity());
        final int[][] ranges = {{-64, 319}, {-61, 251}, {-64, 127}};
        final int[][] origins = {{0, 0}, {-32, 16}};

        for (int[] range : ranges) {
            for (int[] origin : origins) {
                final int[] expected = blockHeights(density, origin[0], origin[1],
                        16, 4, range[0], range[1]);
                final int[] actual = BulkDensityScan.topSolidHeights(density,
                        origin[0], origin[1], 16, 4, range[0], range[1]);
                assertTrue(Arrays.equals(expected, actual),
                        "default slab selection must match per-block range "
                                + Arrays.toString(range) + " at " + Arrays.toString(origin));
            }
        }
    }

    @Test
    void benchmarkProductionSizedAlignedSlabs() {
        org.junit.jupiter.api.Assumptions.assumeTrue(Boolean.getBoolean("worldpreview.bulkScanBench"),
                "set -Dworldpreview.bulkScanBench=true to run the production-sized slab benchmark");
        final int minY = overworld.noiseSettings().minY();
        final int maxY = minY + overworld.noiseSettings().height() - 1;
        final RandomState randomState = RandomState.createForTesting(
                lookup.lookupOrThrow(Registries.NOISE), SEED, overworld);
        final DensitySamplerSet samplers = randomState.samplersWithContext(
                SamplerContext.builder().enableCaches().build());
        final DensitySampler.Bound density =
                samplers.get(overworld.noiseRouter().finalDensity());
        final int pts = 64;
        final int stride = 4;
        final int[] expected = blockHeights(density, 0, 0, pts, stride, minY, maxY);
        final int[] slabHeights = {32, 64, 128};
        final java.util.Map<Integer, java.util.List<Double>> samples = new java.util.LinkedHashMap<>();
        for (int slabHeight : slabHeights) {
            samples.put(slabHeight, new java.util.ArrayList<>());
        }

        final int warmups = 5;
        final int repeats = Math.max(15, Integer.getInteger("worldpreview.bulkScanBenchRepeats", 20));
        for (int round = 0; round < warmups + repeats; round++) {
            final int[] order = (round & 1) == 0
                    ? new int[]{32, 64, 128}
                    : new int[]{128, 64, 32};
            for (int slabHeight : order) {
                final long start = System.nanoTime();
                final int[] result = BulkDensityScan.topSolidHeights(
                        density, 0, 0, pts, stride, minY, maxY, slabHeight);
                final long elapsed = System.nanoTime() - start;
                assertTrue(Arrays.equals(expected, result),
                        "slab height " + slabHeight + " must match the per-block oracle");
                if (round >= warmups) {
                    samples.get(slabHeight).add(elapsed / 1_000_000.0);
                }
            }
        }

        for (int slabHeight : slabHeights) {
            final java.util.List<Double> values = samples.get(slabHeight);
            final java.util.List<Double> sorted = new java.util.ArrayList<>(values);
            sorted.sort(Double::compareTo);
            final double median = sorted.get(sorted.size() / 2);
            System.out.printf("BULK-SLAB-BENCH seed=%d pts=%d stride=%d minY=%d maxY=%d slab=%d"
                            + " repeats=%d medianMs=%.3f minMs=%.3f maxMs=%.3f%n",
                    SEED, pts, stride, minY, maxY, slabHeight, sorted.size(), median,
                    sorted.get(0), sorted.get(sorted.size() - 1));
        }
    }

    @Test
    void cancellationStopsBeforeConstructingTheNextSlab() throws Exception {
        final RandomState randomState = RandomState.createForTesting(
                lookup.lookupOrThrow(Registries.NOISE), SEED, overworld);
        final DensitySamplerSet samplers = randomState.samplersWithContext(
                SamplerContext.builder().enableCaches().build());
        final DensitySampler.Bound delegate = samplers.get(overworld.noiseRouter().finalDensity());
        final AtomicInteger slabs = new AtomicInteger();
        final DensitySampler countingSampler = new DensitySampler() {
            @Override
            public void sampleVolume(SamplerContext context,
                                     net.minecraft.world.level.levelgen.densityfunction.DensityBuffer output,
                                     DensityVolume volume) {
                if (slabs.incrementAndGet() == 2) {
                    throw new AssertionError("a canceled scan must not construct a second slab");
                }
                delegate.sampleVolume(output, volume);
            }

            @Override
            public float sampleValue(SamplerContext context, int x, int y, int z) {
                return delegate.sampleValue(x, y, z);
            }
        };
        final DensitySampler.Bound counting = countingSampler.bind(SamplerContext.builder().build());
        final AtomicInteger probes = new AtomicInteger();
        final int[] result = BulkDensityScan.topSolidHeights(
                counting, 0, 0, 32, 1, -64, 319,
                () -> probes.incrementAndGet() > 65);
        assertTrue(result == null, "a canceled scan must not publish partial heights");
        assertEquals(1, slabs.get(), "cancellation between slabs prevents another density volume");
    }

    private static int[] blockHeights(DensitySampler.Bound density,
                                      int minBlockX, int minBlockZ,
                                      int pts, int stride, int minY, int maxY) {
        final int[] heights = new int[pts * pts];
        for (int ix = 0; ix < pts; ix++) {
            for (int iz = 0; iz < pts; iz++) {
                final int x = minBlockX + ix * stride;
                final int z = minBlockZ + iz * stride;
                int height = Integer.MIN_VALUE;
                for (int y = maxY; y >= minY; y--) {
                    if (density.sampleValue(x, y, z) > 0.0F) {
                        height = y + 1;
                        break;
                    }
                }
                heights[ix * pts + iz] = height;
            }
        }
        return heights;
    }
}
