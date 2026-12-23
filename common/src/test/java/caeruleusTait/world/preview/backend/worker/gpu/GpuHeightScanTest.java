// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker.gpu;

import net.minecraft.SharedConstants;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Compares the GPU streaming scan against the {@code NoiseChunk} path. */
class GpuHeightScanTest {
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

    private static NoiseGeneratorSettings settings(ResourceKey<NoiseGeneratorSettings> key) {
        return lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(key).value();
    }

    @Test
    void gpuHeightsMatchNoiseChunk() throws Exception {
        for (var key : List.of(NoiseGeneratorSettings.OVERWORLD, NoiseGeneratorSettings.AMPLIFIED)) {
            final var settings = settings(key);
            for (long seed : new long[]{10292992L, 42L}) {
                final var state = RandomState.create(settings, lookup.lookupOrThrow(Registries.NOISE), seed);
                final var scanner = GpuHeightScan.create(state, settings);
                Assumptions.assumeTrue(scanner != null, "compute device unavailable or graph unsupported");
                try (scanner) {
                    assertNotNull(scanner);
                    assertTrue(scanner.hasStreamingScan());
                    for (int[] origin : new int[][]{{0, 0}, {-512, 256}}) {
                        for (int[] range : new int[][]{{-64, 319}, {-61, 251}, {200, 319}, {-8, 20}}) {
                            for (int pts : new int[]{8, 16, 32}) {
                                final int stride = 4;
                                final int numChunks = (pts * stride) / 16;
                                final int[] expected = DensityGraphTest.noiseChunkHeights(
                                        settings, state, origin[0], origin[1], numChunks, pts, stride,
                                        range[0], range[1]);
                                final int[] actual = scanner.tryTopSolidHeights(origin[0], origin[1],
                                        pts, stride, range[0], range[1]);
                                assertNotNull(actual);
                                assertEquals(GpuHeightScan.selectStreamingLanes(pts * pts),
                                        scanner.lastStreamingLanes, "fallback must not hide a lane failure");
                                assertArrayEquals(expected, actual,
                                        "settings=" + key + " seed=" + seed
                                                + " origin=" + Arrays.toString(origin)
                                                + " range=" + Arrays.toString(range)
                                                + " pts=" + pts);
                            }
                        }
                    }
                }
            }
        }
    }

    /** Wider preview strides preserve the same world-aligned interpolation lattice. */
    @Test
    void widerStridesMatchGraph() {
        final var settings = settings(NoiseGeneratorSettings.OVERWORLD);
        final var state = RandomState.create(settings, lookup.lookupOrThrow(Registries.NOISE), 42L);
        final var graph = DensityGraph.build(state.router().finalDensity(), settings.noiseSettings());
        final var scanner = GpuHeightScan.create(state, settings);
        Assumptions.assumeTrue(scanner != null, "compute device unavailable or graph unsupported");
        try (scanner) {
            for (int stride : new int[]{8, 16}) {
                for (int pts : new int[]{4, 8, 16}) {
                    final int[] expected = DensityGraphTest.graphHeights(
                            graph, 0, 0, pts, stride, -64, 255);
                    final int[] actual = scanner.tryTopSolidHeights(0, 0, pts, stride, -64, 255);
                    assertNotNull(actual);
                    assertArrayEquals(expected, actual, "stride=" + stride + " pts=" + pts);
                }
            }
        }
    }

    @Test
    void nearZeroColumnsAreRecheckedInDouble() throws Exception {
        final var settings = settings(NoiseGeneratorSettings.OVERWORLD);
        final var state = RandomState.create(settings, lookup.lookupOrThrow(Registries.NOISE), 10292992L);
        final var scanner = GpuHeightScan.create(state, settings);
        Assumptions.assumeTrue(scanner != null, "compute device unavailable");
        try (scanner) {
            final int[] expected = DensityGraphTest.noiseChunkHeights(settings, state,
                    -360, 384, 1, 4, 4, -64, 319);
            assertArrayEquals(expected, scanner.tryTopSolidHeights(-360, 384, 4, 4, -64, 319));
            assertTrue(scanner.lastCorrectedColumns > 0);
        }
    }

    @Test
    void rectangularAndOffsetGridsMatchGraph() {
        final var settings = settings(NoiseGeneratorSettings.OVERWORLD);
        final var state = RandomState.create(settings, lookup.lookupOrThrow(Registries.NOISE), 42L);
        final var graph = DensityGraph.build(state.router().finalDensity(), settings.noiseSettings());
        final var scanner = GpuHeightScan.create(state, settings);
        Assumptions.assumeTrue(scanner != null, "compute device unavailable");
        try (scanner) {
            final var evaluator = new DensityGraph.Evaluator();
            for (int[] shape : new int[][]{{1, 1}, {3, 5}, {7, 9}}) {
                for (int[] origin : new int[][]{{0, 0}, {-19, 11}, {1231, -567}}) {
                    for (int stride : new int[]{1, 2, 3, 4, 8}) {
                        int width = shape[0];
                        int height = shape[1];
                        int[] actual = scanner.tryTopSolidHeightGrid(origin[0], origin[1],
                                width, height, stride, -64, 255, () -> false);
                        assertNotNull(actual);
                        int[] expected = new int[width * height];
                        Arrays.fill(expected, Integer.MIN_VALUE);
                        for (int z = 0; z < height; z++) {
                            for (int x = 0; x < width; x++) {
                                for (int y = 255; y >= -64; y--) {
                                    if (evaluator.eval(graph.root(), origin[0] + x * stride,
                                            y, origin[1] + z * stride) > 0.0) {
                                        expected[z * width + x] = y + 1;
                                        break;
                                    }
                                }
                            }
                        }
                        assertArrayEquals(expected, actual, "shape=" + Arrays.toString(shape)
                                + " origin=" + Arrays.toString(origin) + " stride=" + stride);
                    }
                }
            }
        }
    }

    /** Partial workgroups and Y spans shorter than the lane count must still reduce correctly. */
    @Test
    void lane32RectangularAndShortRangesMatchGraph() {
        final var settings = settings(NoiseGeneratorSettings.OVERWORLD);
        final var state = RandomState.create(settings, lookup.lookupOrThrow(Registries.NOISE), 42L);
        final var graph = DensityGraph.build(state.router().finalDensity(), settings.noiseSettings());
        final var scanner = GpuHeightScan.create(state, settings);
        Assumptions.assumeTrue(scanner != null, "compute device unavailable");
        try (scanner) {
            final var evaluator = new DensityGraph.Evaluator();
            for (int[] shape : new int[][]{{1, 1}, {3, 5}, {7, 9}, {8, 8}}) {
                for (int[] origin : new int[][]{{0, 0}, {-508, -260}}) {
                    for (int[] range : new int[][]{{-64, 319}, {-61, 251}, {-7, 1}, {63, 63}}) {
                        int width = shape[0];
                        int height = shape[1];
                        int stride = 4;
                        int[] actual = scanner.tryTopSolidHeightGrid(origin[0], origin[1],
                                width, height, stride, range[0], range[1], () -> false);
                        String context = "shape=" + Arrays.toString(shape)
                                + " origin=" + Arrays.toString(origin) + " range=" + Arrays.toString(range);
                        assertNotNull(actual, context);
                        assertEquals(32, scanner.lastStreamingLanes, "fallback must not hide lane32 failure: " + context);
                        int[] expected = new int[width * height];
                        Arrays.fill(expected, Integer.MIN_VALUE);
                        for (int z = 0; z < height; z++) {
                            for (int x = 0; x < width; x++) {
                                for (int y = range[1]; y >= range[0]; y--) {
                                    if (evaluator.eval(graph.root(), origin[0] + x * stride,
                                            y, origin[1] + z * stride) > 0.0) {
                                        expected[z * width + x] = y + 1;
                                        break;
                                    }
                                }
                            }
                        }
                        assertArrayEquals(expected, actual, context);
                    }
                }
            }
        }
    }

    /** 26.1.2-only WeirdScaledSampler nodes must survive the float GLSL path too. */
    @Test
    void weirdScaledPresetMatchesGraph() {
        final var settings = settings(NoiseGeneratorSettings.CAVES);
        final var state = RandomState.create(settings, lookup.lookupOrThrow(Registries.NOISE), 42L);
        final var graph = DensityGraph.build(state.router().finalDensity(), settings.noiseSettings());
        final var scanner = GpuHeightScan.create(state, settings);
        Assumptions.assumeTrue(scanner != null, "compute device unavailable or graph unsupported");
        try (scanner) {
            final int[] expected = DensityGraphTest.graphHeights(graph, 0, 0, 16, 4, -64, 250);
            assertArrayEquals(expected, scanner.tryTopSolidHeights(0, 0, 16, 4, -64, 250));
        }
    }

    @Test
    void canceledRequestsDoNotDisableTheScanner() {
        final var settings = settings(NoiseGeneratorSettings.OVERWORLD);
        final var state = RandomState.create(settings, lookup.lookupOrThrow(Registries.NOISE), 42L);
        final var scanner = GpuHeightScan.create(state, settings);
        Assumptions.assumeTrue(scanner != null, "compute device unavailable");
        try (scanner) {
            org.junit.jupiter.api.Assertions.assertNull(scanner.tryTopSolidHeightGrid(
                    0, 0, 3, 5, 4, -64, 255, () -> true));
            assertNotNull(scanner.tryTopSolidHeightGrid(0, 0, 3, 5, 4, -64, 255, () -> false));
        }
    }

    @Test
    void benchmarkDefaultUnit() throws Exception {
        final var settings = settings(NoiseGeneratorSettings.OVERWORLD);
        final var state = RandomState.create(settings, lookup.lookupOrThrow(Registries.NOISE), 42L);
        final var scanner = GpuHeightScan.create(state, settings);
        Assumptions.assumeTrue(scanner != null, "compute device unavailable");
        try (scanner) {
            final int pts = 64;
            final int stride = 4;
            final int numChunks = (pts * stride) / 16;
            final int minY = -64;
            final int maxY = 255;
            // Warm-up and reference output.
            final int[] expected = DensityGraphTest.noiseChunkHeights(
                    settings, state, 0, 0, numChunks, pts, stride, minY, maxY);
            assertArrayEquals(expected, scanner.tryTopSolidHeights(0, 0, pts, stride, minY, maxY));
            final double[] gpuMillis = new double[3];
            final double[] cpuMillis = new double[3];
            for (int run = 0; run < gpuMillis.length; run++) {
                long start = System.nanoTime();
                scanner.tryTopSolidHeights(0, 0, pts, stride, minY, maxY);
                gpuMillis[run] = (System.nanoTime() - start) / 1e6;
                start = System.nanoTime();
                DensityGraphTest.noiseChunkHeights(settings, state, 0, 0,
                        numChunks, pts, stride, minY, maxY);
                cpuMillis[run] = (System.nanoTime() - start) / 1e6;
            }
            Arrays.sort(gpuMillis);
            Arrays.sort(cpuMillis);
            System.out.printf("GPU261-BENCH %dx%d columns: gpu min=%.3f median=%.3f ms,"
                            + " noiseChunk min=%.3f median=%.3f ms, corrected=%d%n",
                    pts, pts, gpuMillis[0], gpuMillis[1], cpuMillis[0], cpuMillis[1],
                    scanner.lastCorrectedColumns);
        }
    }

    @Test
    void noiseLeavesMatchGraph() {
        final var settings = settings(NoiseGeneratorSettings.OVERWORLD);
        final var state = RandomState.create(settings, lookup.lookupOrThrow(Registries.NOISE), 42L);
        final var graph = DensityGraph.build(state.router().finalDensity(),
                settings.noiseSettings());
        final var candidates = new LinkedHashMap<String, DensityGraph.Node>();
        for (DensityGraph.Node node : graph.nodes()) {
            switch (node.kind) {
                case NOISE -> {
                    if (!node.shifted) {
                        candidates.putIfAbsent("NOISE", node);
                    }
                }
                case SHIFTED_NOISE -> candidates.putIfAbsent("SHIFTED_NOISE", node);
                case SHIFT_A -> candidates.putIfAbsent("SHIFT_A", node);
                case SHIFT_B -> candidates.putIfAbsent("SHIFT_B", node);
                case WEIRD_SCALED -> candidates.putIfAbsent("WEIRD", node);
                case BLENDED_NOISE -> candidates.putIfAbsent("BLENDED", node);
                default -> {
                }
            }
        }
        final GpuCompute gpu = GlCompute.createOrNull();
        Assumptions.assumeTrue(gpu != null, "compute device unavailable");
        try (gpu) {
            Assumptions.assumeTrue(gpu.supportsFloat64(), "no float64");
            final int count = 512;
            final double[] packed = new double[count * 3];
            final Random random = new Random(7);
            for (int i = 0; i < count; i++) {
                packed[i * 3] = random.nextInt(64) * 4 - 128;
                packed[i * 3 + 1] = -64 + random.nextInt(48) * 8;
                packed[i * 3 + 2] = random.nextInt(64) * 4 - 128;
            }
            for (var entry : candidates.entrySet()) {
                final var kernel = GlslGenerator.generateMultiLazyUnbounded(
                        List.of(entry.getValue()));
                final float[] values = gpu.dispatchF64WithLayers(kernel.glsl(), packed,
                        count, kernel.layerBytes(), () -> false);
                double maxAbsolute = 0;
                for (int i = 0; i < count; i++) {
                    final double cpu = DensityGraph.evalNode(entry.getValue(),
                            (int) packed[i * 3], (int) packed[i * 3 + 1], (int) packed[i * 3 + 2]);
                    maxAbsolute = Math.max(maxAbsolute, Math.abs(cpu - values[i]));
                }
                // Float noise arithmetic differs from the double reference by
                // a few ULPs; noise values are bounded by ~2.
                assertTrue(maxAbsolute < 1.0e-3,
                        entry.getKey() + " maxAbsolute=" + maxAbsolute);
            }
        }
    }
}
