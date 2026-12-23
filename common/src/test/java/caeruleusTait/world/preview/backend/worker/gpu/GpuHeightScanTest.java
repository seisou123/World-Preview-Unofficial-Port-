// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker.gpu;

import net.minecraft.SharedConstants;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Compares the GPU streaming scan against the {@code NoiseChunk} path. */
class GpuHeightScanTest {
    private static HolderLookup.Provider lookup;

    @BeforeAll
    static void bootstrap() throws Exception {
        try {
            SharedConstants.tryDetectVersion();
            Bootstrap.bootStrap();
            if (!net.minecraft.world.level.levelgen.Heightmap.Types.OCEAN_FLOOR_WG
                    .isOpaque().test(Blocks.STONE.defaultBlockState())) {
                // Forge normally initializes these caches during loader startup;
                // plain headless bootstrap leaves blocksMotion false without them.
                for (var block : BuiltInRegistries.BLOCK) {
                    block.getStateDefinition().getPossibleStates().forEach(BlockState::initCache);
                }
            }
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

    /** 1.20.1 WeirdScaledSampler nodes (NOODLE term) must survive the float GLSL path too. */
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
            System.out.printf("GPU1201-BENCH %dx%d columns: gpu min=%.3f median=%.3f ms,"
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

    /**
     * With background builds the first units must take the CPU path (null) instead of blocking on
     * the driver; once the kernels are built every result must match the NoiseChunk reference.
     */
    @Test
    void backgroundShaderBuildsKeepTheCpuPathUntilReady() throws Exception {
        final var settings = settings(NoiseGeneratorSettings.OVERWORLD);
        final var state = RandomState.create(settings, lookup.lookupOrThrow(Registries.NOISE), 42L);
        final int pts = 16;
        final int stride = 4;
        final int[] expected = DensityGraphTest.noiseChunkHeights(settings, state, 0, 0,
                (pts * stride) / 16, pts, stride, -64, 255);
        final GlCompute gpu = GlCompute.createOrNull();
        Assumptions.assumeTrue(gpu != null, "compute device unavailable");
        try {
            gpu.buildInBackground(true);
            final var scanner = GpuHeightScan.create(state, settings, gpu, true);
            Assumptions.assumeTrue(scanner != null, "compute device unavailable or graph unsupported");
            final long deadline = System.nanoTime() + 240_000_000_000L;
            int[] actual = null;
            int attempts = 0;
            while (System.nanoTime() < deadline) {
                actual = scanner.tryTopSolidHeights(0, 0, pts, stride, -64, 255);
                if (actual != null) {
                    assertArrayEquals(expected, actual, "attempt " + attempts);
                    break;
                }
                attempts++;
                Thread.sleep(50L);
            }
            assertNotNull(actual, "the GPU path never became ready within four minutes");
            assertArrayEquals(expected, scanner.tryTopSolidHeights(0, 0, pts, stride, -64, 255));
        } finally {
            // Static state: the other tests of this class rely on the synchronous default.
            gpu.buildInBackground(false);
            gpu.close();
        }
    }

    private static final String TRIVIAL_KERNEL = """
            #version 450
            layout(local_size_x = 64) in;
            layout(std430, binding = 0) buffer In { double pos[]; } inBuf;
            layout(std430, binding = 1) buffer Out { float vals[]; } outBuf;
            void main() {
              uint i = gl_GlobalInvocationID.x;
              if (i * 3u + 2u >= uint(inBuf.pos.length())) return;
              outBuf.vals[i] = float(inBuf.pos[i * 3u] + inBuf.pos[i * 3u + 1] * inBuf.pos[i * 3u + 2] + 7.0);
            }
            """;

    /** A dispatch must never wait for a build; a kernel that cannot build still fails fast. */
    @Test
    void asyncDeviceReportsReadinessAndFailsBrokenKernels() {
        final GpuCompute gpu = GlCompute.createOrNull();
        Assumptions.assumeTrue(gpu != null, "compute device unavailable");
        final String broken = TRIVIAL_KERNEL + "\nvoid broken() { int value = ; }\n";
        final double[] packed = {1, 2, 3, 4, 5, 6, 7, 8, 9};
        try {
            gpu.buildInBackground(true);
            assertFalse(gpu.isReady(TRIVIAL_KERNEL), "a fresh kernel cannot be ready");
            final long start = System.nanoTime();
            float[] early = null;
            try {
                early = gpu.dispatchF64WithLayers(TRIVIAL_KERNEL, packed, 3, null, () -> false);
            } catch (GlCompute.BusyException expected) {
                // The build was still running: the caller keeps the CPU path, exactly like a cancellation.
            }
            final long elapsedMillis = (System.nanoTime() - start) / 1_000_000L;
            assertTrue(elapsedMillis < 3000L, "a dispatch must not wait for a shader build ("
                    + elapsedMillis + " ms)");
            if (early != null) {
                // A very fast driver build can win the race; then the result must already be exact.
                assertEquals(1 + 2 * 3 + 7.0, early[0], 0.0f);
                assertEquals(4 + 5 * 6 + 7.0, early[1], 0.0f);
                assertEquals(7 + 8 * 9 + 7.0, early[2], 0.0f);
            }
            assertTrue(awaitReady(gpu, TRIVIAL_KERNEL), "the background build never finished");
            final float[] values = gpu.dispatchF64WithLayers(TRIVIAL_KERNEL, packed, 3, null, () -> false);
            assertEquals(1 + 2 * 3 + 7.0, values[0], 0.0f);
            assertEquals(4 + 5 * 6 + 7.0, values[1], 0.0f);
            assertEquals(7 + 8 * 9 + 7.0, values[2], 0.0f);
            assertFalse(gpu.isReady(broken), "a fresh broken kernel cannot be ready");
            assertTrue(awaitReady(gpu, broken), "the failed build was never recorded");
            assertThrows(IllegalArgumentException.class,
                    () -> gpu.dispatchF64WithLayers(broken, packed, 3, null, () -> false),
                    "a kernel that failed to build must fail fast");
            assertTrue(gpu.isAvailable(), "a broken kernel must not retire the device");
        } finally {
            gpu.buildInBackground(false);
            gpu.close();
        }
    }

    private static boolean awaitReady(GpuCompute gpu, String kernel) {
        final long deadline = System.nanoTime() + 120_000_000_000L;
        while (System.nanoTime() < deadline) {
            if (gpu.isReady(kernel)) {
                return true;
            }
            try {
                Thread.sleep(20L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }
}
