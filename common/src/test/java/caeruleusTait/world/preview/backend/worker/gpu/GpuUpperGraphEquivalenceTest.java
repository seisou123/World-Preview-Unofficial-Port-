// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker.gpu;

import caeruleusTait.world.preview.backend.worker.BulkDensityScan;
import net.minecraft.SharedConstants;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunctions;
import net.minecraft.world.level.levelgen.densityfunction.DensitySamplerSet;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Compares the fused GPU upper-graph scan against the CPU upper graph and
 * {@link BulkDensityScan} across seeds, origins and sampler strides.
 */
class GpuUpperGraphEquivalenceTest {

    private static final long[] SEEDS = {10292992L, 42L};
    private static final int[][] ORIGINS = {{0, 0}, {-32, 16}, {1232, -568}};
    private static final int[] STRIDES = {4, 8, 16};
    private static final int PTS = 16;

    private static HolderLookup.Provider lookup;
    private static NoiseGeneratorSettings overworld;

    @BeforeAll
    static void bootstrap() {
        try {
            SharedConstants.tryDetectVersion();
            Bootstrap.bootStrap();
            lookup = VanillaRegistries.createWorldLookup();
            overworld = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                    .getOrThrow(NoiseGeneratorSettings.OVERWORLD)
                    .value();
        } catch (Throwable t) {
            Assumptions.abort("Worldgen bootstrap unavailable in this headless test env: " + t);
        }
    }

    @Test
    void gpuUpperMatchesCpuUpperAndBulkScan() {
        final int minY = overworld.noiseSettings().minY();
        final int maxY = minY + overworld.noiseSettings().height() - 1;
        int total = 0;
        int mismatches = 0;

        for (long seed : SEEDS) {
            final RandomState state = RandomState.createForTesting(
                    lookup.lookupOrThrow(Registries.NOISE), seed, overworld);
            final DensityFunction root = overworld.noiseRouter().finalDensity();
            final GpuHeightScan26 gpuUpper = GpuHeightScan26.create(state, overworld, true);
            Assumptions.assumeTrue(gpuUpper != null, "Vulkan GPU scanner unavailable");
            final GpuHeightScan26 cpuUpper = GpuHeightScan26.create(state, overworld, false);
            try {
                assertTrue(gpuUpper.usesGpuUpperGraph(), "seed " + seed + " must use the GPU upper graph");
                assertNotNull(cpuUpper, "CPU-upper scanner must be created");
                assertFalse(cpuUpper.usesGpuUpperGraph(), "CPU-upper scanner must not use the GPU upper graph");

                final DensitySamplerSet samplers = state.samplersWithContext(
                        SamplerContext.builder().enableCaches().build());
                final var density = samplers.get(root);

                // Warm up shader compilation and the JIT before the compared runs.
                gpuUpper.tryTopSolidHeights(0, 0, 4, 4, minY, maxY);
                cpuUpper.tryTopSolidHeights(0, 0, 4, 4, minY, maxY);

                for (int[] origin : ORIGINS) {
                    for (int stride : STRIDES) {
                        final int[] expected = BulkDensityScan.topSolidHeights(
                                density, origin[0], origin[1], PTS, stride, minY, maxY);
                        final int[] gpu = gpuUpper.tryTopSolidHeights(
                                origin[0], origin[1], PTS, stride, minY, maxY);
                        final int[] cpu = cpuUpper.tryTopSolidHeights(
                                origin[0], origin[1], PTS, stride, minY, maxY);
                        assertNotNull(gpu, "GPU upper scan returned null");
                        assertNotNull(cpu, "CPU upper scan returned null");
                        for (int i = 0; i < expected.length; i++) {
                            total++;
                            if (expected[i] != gpu[i] || expected[i] != cpu[i]) {
                                mismatches++;
                                if (mismatches <= 12) {
                                    System.out.println("UPPER-GPU mismatch seed=" + seed
                                            + " origin=" + origin[0] + "," + origin[1]
                                            + " stride=" + stride
                                            + " column=" + (i / PTS) + "," + (i % PTS)
                                            + " bulk=" + expected[i]
                                            + " gpuUpper=" + gpu[i]
                                            + " cpuUpper=" + cpu[i]);
                                }
                            }
                        }
                    }
                }
            } finally {
                gpuUpper.close();
                if (cpuUpper != null) {
                    cpuUpper.close();
                }
            }
        }
        System.out.printf("UPPER-GPU: %d columns compared, %d mismatches%n", total, mismatches);
        assertEquals(0, mismatches, "GPU upper graph must match the CPU upper graph and BulkDensityScan");
    }

    @Test
    void bulkUpscaleDoesNotAccumulateRoundedSteps() {
        // Repeatedly adding the old per-block step never leaves 1.0 here.
        // The new bulk formula rounds to 1 + 2 ULPs at Y=5. Scale the
        // difference so CPU uncertainty correction cannot hide a wrong sign.
        final var gradient = DensityFunctions.yClampedGradient(0, 8, 1.0F,
                Float.intBitsToFloat(0x3f800003));
        final var root = DensityFunctions.linearUpscale(gradient, 4, 8)
                .sub(Math.nextUp(1.0F)).mul(0x1.0p20F);
        final var router = overworld.noiseRouter();
        final var settings = new NoiseGeneratorSettings(overworld.noiseSettings(), overworld.defaultFluid(),
                new NoiseRouter(router.temperature(), router.vegetation(), router.continents(), router.erosion(),
                        router.depth(), router.ridges(), router.chunkSurfaceLevel(), root),
                overworld.materialRule(), overworld.spawnTarget(), overworld.seaLevel(),
                overworld.disableMobGeneration(), overworld.aquifers(), overworld.useLegacyRandomSource(),
                overworld.debugFunctions());
        final var state = RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), 0L, settings);
        final var density = state.samplersWithContext(SamplerContext.EMPTY_UNCACHED).get(root);
        final int expected = BulkDensityScan.topSolidHeights(density, 0, 0, 1, 4, 0, 5)[0];
        assertEquals(6, expected, "the last block in this partial cell is solid in vanilla");
        for (boolean gpuUpper : new boolean[]{true, false}) {
            try (var scanner = GpuHeightScan26.create(state, settings, gpuUpper)) {
                Assumptions.assumeTrue(scanner != null, "Vulkan GPU scanner unavailable");
                assertEquals(gpuUpper, scanner.usesGpuUpperGraph());
                final int[] heights = scanner.tryTopSolidHeights(0, 0, 1, 4, 0, 5);
                assertNotNull(heights);
                assertEquals(expected, heights[0]);
                assertEquals(0, scanner.lastRecheckedColumns);
            }
        }
    }

    @Test
    void unalignedLatticeFallsBackInsteadOfInterpolatingWrongCorners() {
        final RandomState state = RandomState.createForTesting(
                lookup.lookupOrThrow(Registries.NOISE), SEEDS[0], overworld);
        final GpuHeightScan26 scanner = GpuHeightScan26.create(state, overworld, true);
        Assumptions.assumeTrue(scanner != null, "Vulkan GPU scanner unavailable");
        try {
            final int minY = overworld.noiseSettings().minY();
            final int maxY = minY + overworld.noiseSettings().height() - 1;
            scanner.tryTopSolidHeights(0, 0, 4, 4, minY, maxY);

            // Cell size is 4: an origin or stride that is not a multiple of 4
            // would sample interpolation interiors. The scanner must tell the
            // caller to use the CPU scan rather than return guessed heights.
            assertNull(scanner.tryTopSolidHeights(2, 0, 4, 4, minY, maxY),
                    "unaligned origin must fall back");
            assertNull(scanner.tryTopSolidHeights(0, 0, 4, 2, minY, maxY),
                    "unaligned stride must fall back");
            assertNotNull(scanner.tryTopSolidHeights(0, 0, 4, 8, minY, maxY),
                    "aligned lattice must keep using the GPU");
        } finally {
            scanner.close();
        }
    }
}
