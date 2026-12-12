// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker.gpu;

import net.minecraft.SharedConstants;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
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

class GpuSurfaceSampler262Test {
    private static HolderLookup.Provider lookup;

    @BeforeAll
    static void bootstrap() {
        try {
            SharedConstants.tryDetectVersion();
            Bootstrap.bootStrap();
            lookup = VanillaRegistries.createLookup();
        } catch (Throwable t) {
            Assumptions.abort("Worldgen bootstrap unavailable: " + t);
        }
    }

    @Test
    void pointGraphMatchesVanillaSurfaceSearch() {
        for (var key : List.of(NoiseGeneratorSettings.OVERWORLD, NoiseGeneratorSettings.AMPLIFIED,
                NoiseGeneratorSettings.LARGE_BIOMES)) {
            var settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(key).value();
            var state = RandomState.create(settings, lookup.lookupOrThrow(Registries.NOISE), 10292992L);
            var reference = state.router().preliminarySurfaceLevel();
            var graph = DensityGraph262.buildPoint(reference, settings.noiseSettings());
            var random = new Random(23);
            for (int i = 0; i < 256; i++) {
                int x = random.nextInt(8192) - 4096;
                int z = random.nextInt(8192) - 4096;
                assertEquals(reference.compute(new DensityFunction.SinglePointContext(x, 0, z)),
                        DensityGraph262.evalNode(graph.root(), x, 0, z), 0.0,
                        "point graph " + key + " x=" + x + " z=" + z);
            }
        }
    }

    @Test
    void gpuGridsMatchTheRawSurfaceBound() {
        try (var gpu = VulkanGpu.createOrNull()) {
            Assumptions.assumeTrue(gpu != null && gpu.supportsFloat64(), "Vulkan float64 unavailable");
            for (var key : List.of(NoiseGeneratorSettings.OVERWORLD, NoiseGeneratorSettings.AMPLIFIED)) {
                var settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(key).value();
                var state = RandomState.create(settings, lookup.lookupOrThrow(Registries.NOISE), 42L);
                var reference = state.router().preliminarySurfaceLevel();
                var sampler = GpuSurfaceSampler262.create(gpu, reference, settings.noiseSettings());
                assertNotNull(sampler);
                for (int stride : new int[]{4, 16}) {
                    for (int[] origin : new int[][]{{0, 0}, {-513, 257}}) {
                        int width = 33;
                        int height = 17;
                        float[] actual = sampler.tryGrid(origin[0], origin[1], width, height,
                                stride, () -> false);
                        assertNotNull(actual);
                        float[] expected = new float[width * height];
                        for (int i = 0; i < expected.length; i++) {
                            expected[i] = (float) reference.compute(new DensityFunction.SinglePointContext(
                                    origin[0] + (i % width) * stride, 0,
                                    origin[1] + (i / width) * stride));
                        }
                        assertArrayEquals(expected, actual, key + " stride=" + stride);
                    }
                }
                assertNull(sampler.tryGrid(0, 0, 33, 33, 4, () -> true));
                assertNotNull(sampler.tryGrid(0, 0, 3, 3, 4, () -> false));
            }
        }
    }

    @Test
    void findTopSurfaceUsesFloorAndStrictPositiveDensity() {
        var settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
        var gradient = net.minecraft.world.level.levelgen.DensityFunctions.yClampedGradient(
                -32, 32, 1.0, -1.0);
        try (var gpu = VulkanGpu.createOrNull()) {
            Assumptions.assumeTrue(gpu != null && gpu.supportsFloat64(), "Vulkan float64 unavailable");
            for (double upper : new double[]{-72, -64, -63.9, -8.0000001, -8, -0.25, 0, 7.9999999, 32}) {
                for (var density : List.of(gradient,
                        net.minecraft.world.level.levelgen.DensityFunctions.constant(0.0),
                        net.minecraft.world.level.levelgen.DensityFunctions.constant(1.0),
                        net.minecraft.world.level.levelgen.DensityFunctions.constant(-1.0))) {
                    var reference = net.minecraft.world.level.levelgen.DensityFunctions.findTopSurface(
                            density, net.minecraft.world.level.levelgen.DensityFunctions.constant(upper), -64, 8);
                    var graph = DensityGraph262.buildPoint(reference, settings.noiseSettings());
                    double expected = reference.compute(new DensityFunction.SinglePointContext(-11, 0, 7));
                    assertEquals(expected, DensityGraph262.evalNode(graph.root(), -11, 0, 7), 0.0);
                    var sampler = GpuSurfaceSampler262.create(gpu, reference, settings.noiseSettings());
                    assertNotNull(sampler);
                    assertArrayEquals(new float[]{(float) expected},
                            sampler.tryGrid(-11, 7, 1, 1, 4, () -> false), "upper=" + upper);
                }
            }
        }
    }

    @Test
    void sharedDeviceAlternatesHeightsAndSurfaceRegions() {
        var settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
        var state = RandomState.create(settings, lookup.lookupOrThrow(Registries.NOISE), 42L);
        var scanner = GpuHeightScan262.create(state, settings);
        Assumptions.assumeTrue(scanner != null, "Vulkan float64 unavailable");
        try (scanner) {
            int[] heights = scanner.tryTopSolidHeights(0, 0, 8, 4, -64, 255);
            assertNotNull(heights);
            var field = new caeruleusTait.world.preview.backend.terrain.SurfaceEstimateField(
                    state, settings, 4, scanner::trySurfaceEstimateGrid);
            var cpu = new caeruleusTait.world.preview.backend.terrain.SurfaceEstimateField(state, settings, 4);
            for (int[] point : new int[][]{{0, 0}, {-129, 127}, {128, -128}, {7, 11}}) {
                assertEquals(cpu.sampleQuart(point[0], point[1]),
                        field.sampleQuart(point[0], point[1]), 0f);
                assertArrayEquals(heights, scanner.tryTopSolidHeights(0, 0, 8, 4, -64, 255));
            }
            assertNull(scanner.trySurfaceEstimateGrid(0, 0, 33, 33, 4, () -> true));
            assertNotNull(scanner.trySurfaceEstimateGrid(0, 0, 33, 33, 4, () -> false));
        }
        assertNull(scanner.trySurfaceEstimateGrid(0, 0, 3, 3, 4, () -> false));
    }

    @Test
    void benchmarkUltraRegion() {
        var settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
        var state = RandomState.create(settings, lookup.lookupOrThrow(Registries.NOISE), 42L);
        var reference = state.router().preliminarySurfaceLevel();
        try (var gpu = VulkanGpu.createOrNull()) {
            Assumptions.assumeTrue(gpu != null && gpu.supportsFloat64(), "Vulkan float64 unavailable");
            var sampler = GpuSurfaceSampler262.create(gpu, reference, settings.noiseSettings());
            assertNotNull(sampler);
            int width = 129;
            float[] expected = new float[width * width];
            for (int i = 0; i < expected.length; i++) {
                expected[i] = (float) reference.compute(new DensityFunction.SinglePointContext(
                        (i % width) * 4, 0, (i / width) * 4));
            }
            assertArrayEquals(expected, sampler.tryGrid(0, 0, width, width, 4, () -> false));
            double[] gpuTimes = new double[5];
            double[] cpuTimes = new double[5];
            for (int run = 0; run < 5; run++) {
                long start = System.nanoTime();
                assertArrayEquals(expected, sampler.tryGrid(0, 0, width, width, 4, () -> false));
                gpuTimes[run] = (System.nanoTime() - start) / 1e6;
                start = System.nanoTime();
                for (int i = 0; i < expected.length; i++) {
                    expected[i] = (float) reference.compute(new DensityFunction.SinglePointContext(
                            (i % width) * 4, 0, (i / width) * 4));
                }
                cpuTimes[run] = (System.nanoTime() - start) / 1e6;
            }
            Arrays.sort(gpuTimes);
            Arrays.sort(cpuTimes);
            System.out.printf("GPU262-SURFACE %dx%d gpu=%.3f/%.3fms cpu=%.3f/%.3fms%n",
                    width, width, gpuTimes[0], gpuTimes[2], cpuTimes[0], cpuTimes[2]);
        }
    }
}
