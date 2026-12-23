// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker.gpu;

import net.minecraft.SharedConstants;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunctions;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class GpuSurfaceSampler26Test {
    private static HolderLookup.Provider lookup;

    @BeforeAll
    static void bootstrap() {
        try {
            SharedConstants.tryDetectVersion();
            Bootstrap.bootStrap();
            lookup = VanillaRegistries.createWorldLookup();
        } catch (Throwable t) {
            Assumptions.abort("Worldgen bootstrap unavailable: " + t);
        }
    }

    @Test
    void pointGraphMatchesCompiledBoundAtCornersAndInteriors() {
        for (var key : List.of(NoiseGeneratorSettings.OVERWORLD, NoiseGeneratorSettings.AMPLIFIED,
                NoiseGeneratorSettings.LARGE_BIOMES)) {
            final var settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(key).value();
            final var state = RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), 10292992L, settings);
            final var reference = state.samplersWithContext(SamplerContext.builder().enableCaches().build())
                    .get(settings.noiseRouter().chunkSurfaceLevel());
            final var graph = DensityGraph26.buildPoint(state, settings.noiseRouter().chunkSurfaceLevel());
            final Random random = new Random(23);
            for (int i = 0; i < 256; i++) {
                final int x = random.nextInt(8192) - 4096;
                final int z = random.nextInt(8192) - 4096;
                final float expected = reference.sampleValue(x, 0, z);
                final float actual = graph.eval(x, 0, z);
                assertEquals(Float.floatToRawIntBits(expected), Float.floatToRawIntBits(actual),
                        "point graph " + key + " x=" + x + " z=" + z);
            }
        }
    }

    @Test
    void gpuGridsMatchEverySurfaceFloatBitAndCancellationRetries() {
        try (var gpu = VulkanGpu.createOrNull()) {
            Assumptions.assumeTrue(gpu != null && gpu.supportsFloat64(), "Vulkan float64 unavailable");
            for (var key : List.of(NoiseGeneratorSettings.OVERWORLD, NoiseGeneratorSettings.AMPLIFIED,
                    NoiseGeneratorSettings.LARGE_BIOMES, NoiseGeneratorSettings.NETHER)) {
                final var settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(key).value();
                final var state = RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), 42L, settings);
                final var bound = state.samplersWithContext(SamplerContext.builder().enableCaches().build())
                        .get(settings.noiseRouter().chunkSurfaceLevel());
                final var sampler = GpuSurfaceSampler26.create(gpu, state, settings);
                assertNotNull(sampler, "supported surface settings " + key);
                for (int stride : new int[]{1, 3, 4, 16, 32}) {
                    for (int[] origin : new int[][]{{0, 0}, {-513, 257}, {1233, -567}}) {
                        final int width = 17;
                        final int height = 9;
                        final float[] actual = sampler.tryGrid(origin[0], origin[1], width, height,
                                stride, () -> false);
                        assertNotNull(actual);
                        for (int i = 0; i < actual.length; i++) {
                            final int x = origin[0] + (i % width) * stride;
                            final int z = origin[1] + (i / width) * stride;
                            assertEquals(Float.floatToRawIntBits(bound.sampleValue(x, 0, z)),
                                    Float.floatToRawIntBits(actual[i]), key + " stride=" + stride + " x=" + x + " z=" + z);
                        }
                    }
                }
                assertNull(sampler.tryGrid(0, 0, 33, 33, 4, () -> true));
                assertNotNull(sampler.tryGrid(0, 0, 3, 3, 4, () -> false));
            }
        }
    }

    @Test
    void searchCorrectionsCoverStrictZeroQuantizationAndNonfiniteDensity() {
        final var settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
        final var state = RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), 42L, settings);
        try (var gpu = VulkanGpu.createOrNull()) {
            Assumptions.assumeTrue(gpu != null && gpu.supportsFloat64(), "Vulkan float64 unavailable");
            final DensityFunction ground = DensityFunctions.yClampedGradient(-64, 64, 1.0F, -1.0F);
            for (float upper : new float[]{Math.nextDown(16.0F), 16.0F, Math.nextUp(16.0F),
                    -7.99999F, -8.0F, -64.0F}) {
                for (DensityFunction density : List.of(ground, DensityFunctions.constant(0),
                        DensityFunctions.constant(-0.0005F), DensityFunctions.constant(0.0005F),
                        DensityFunctions.constant(Float.NaN), DensityFunctions.constant(Float.POSITIVE_INFINITY),
                        DensityFunctions.constant(Float.NEGATIVE_INFINITY))) {
                    final DensityFunction search = DensityFunctions.findTopSurface(density,
                            DensityFunctions.constant(upper), -64, 8);
                    final DensityFunction function = DensityFunctions.linearUpscale(search, 16, 1);
                    final var sampler = GpuSurfaceSampler26.create(gpu, state, function);
                    assertNotNull(sampler);
                    final float[] actual = sampler.tryGrid(-17, 15, 7, 3, 3, () -> false);
                    assertNotNull(actual);
                    final var bound = state.samplersWithContext(SamplerContext.builder().enableCaches().build()).get(function);
                    for (int i = 0; i < actual.length; i++) {
                        assertEquals(Float.floatToRawIntBits(bound.sampleValue(-17 + i % 7 * 3, 0, 15 + i / 7 * 3)),
                                Float.floatToRawIntBits(actual[i]), "upper=" + upper + " density=" + density);
                    }
                }
            }
        }
    }

    @Test
    void sharedScannerSurfaceGridAndHeightScanKeepSeparateResults() {
        final var settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
        final var state = RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), 42L, settings);
        final var scanner = GpuHeightScan26.create(state, settings);
        Assumptions.assumeTrue(scanner != null, "Vulkan unavailable");
        try (scanner) {
            final var reference = state.samplersWithContext(SamplerContext.builder().enableCaches().build())
                    .get(settings.noiseRouter().chunkSurfaceLevel());
            assertNull(scanner.trySurfaceEstimateGrid(0, 0, 9, 7, 4, () -> true));
            final int[] heights = scanner.tryTopSolidHeights(0, 0, 4, 4, -64, 319);
            assertNotNull(heights);
            final float[] surface = scanner.trySurfaceEstimateGrid(-17, 15, 9, 7, 4, () -> false);
            assertNotNull(surface);
            for (int i = 0; i < surface.length; i++) {
                assertEquals(Float.floatToRawIntBits(reference.sampleValue(-17 + i % 9 * 4, 0, 15 + i / 9 * 4)),
                        Float.floatToRawIntBits(surface[i]));
            }
            assertArrayEquals(heights, scanner.tryTopSolidHeights(0, 0, 4, 4, -64, 319));
            scanner.close();
            assertNull(scanner.trySurfaceEstimateGrid(0, 0, 9, 7, 4, () -> false));
        }
    }

    @Test
    void benchmarkUltraRegionAgainstCompiledPointSampler() {
        final var settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
        final var state = RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), 42L, settings);
        final var bound = state.samplersWithContext(SamplerContext.builder().enableCaches().build())
                .get(settings.noiseRouter().chunkSurfaceLevel());
        try (var gpu = VulkanGpu.createOrNull()) {
            Assumptions.assumeTrue(gpu != null && gpu.supportsFloat64(), "Vulkan float64 unavailable");
            final var sampler = GpuSurfaceSampler26.create(gpu, state, settings);
            assertNotNull(sampler);
            final int width = 129;
            final float[] expected = new float[width * width];
            for (int i = 0; i < expected.length; i++) {
                expected[i] = bound.sampleValue((i % width) * 4, 0, (i / width) * 4);
            }
            assertArrayEquals(expected, sampler.tryGrid(0, 0, width, width, 4, () -> false));
            final double[] gpuTimes = new double[5];
            final double[] cpuTimes = new double[5];
            for (int run = 0; run < 5; run++) {
                long start = System.nanoTime();
                assertArrayEquals(expected, sampler.tryGrid(0, 0, width, width, 4, () -> false));
                gpuTimes[run] = (System.nanoTime() - start) / 1e6;
                start = System.nanoTime();
                for (int i = 0; i < expected.length; i++) {
                    expected[i] = bound.sampleValue((i % width) * 4, 0, (i / width) * 4);
                }
                cpuTimes[run] = (System.nanoTime() - start) / 1e6;
            }
            Arrays.sort(gpuTimes);
            Arrays.sort(cpuTimes);
            System.out.printf("GPU263-SURFACE %dx%d gpu=%.3f/%.3fms cpu=%.3f/%.3fms rechecks=%d%n",
                    width, width, gpuTimes[0], gpuTimes[2], cpuTimes[0], cpuTimes[2], sampler.lastCorrections);
        }
    }
}
