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
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Reusing Y-invariant subgraphs must preserve every corner bit. */
class GpuColumnCacheTest {
    private static HolderLookup.Provider lookup;

    @BeforeAll
    static void bootstrap() {
        try {
            SharedConstants.tryDetectVersion();
            Bootstrap.bootStrap();
            lookup = VanillaRegistries.createWorldLookup();
        } catch (Throwable t) {
            Assumptions.abort("Worldgen bootstrap unavailable in this headless test env: " + t);
        }
    }

    @Test
    void cachedColumnsMatchIndependentCornersAndMeasureFullUnit() {
        final var gpu = VulkanGpu.createOrNull();
        Assumptions.assumeTrue(gpu != null, "Vulkan unavailable");
        try (gpu) {
            Assumptions.assumeTrue(gpu.supportsFloat64(), "device has no shaderFloat64");
            for (var key : List.of(NoiseGeneratorSettings.OVERWORLD, NoiseGeneratorSettings.AMPLIFIED)) {
                final var settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(key).value();
                for (long seed : new long[]{10292992L, 42L}) {
                    final var state = RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), seed, settings);
                    final var graph = DensityGraph26.build(state, settings.noiseRouter().finalDensity());
                    final var roots = GpuHeightScan26.outermostInterpolations(graph).stream()
                            .map(n -> n.in.get(0)).toList();
                    final var independent = GlslGenerator26.generateMultiLazyUnbounded(roots);
                    final var cached = GlslGenerator26.generateColumnCached(roots,
                            GlslGenerator26.yInvariantNodes(independent.nodes()));
                    assertNotNull(cached);
                    System.out.printf("COLUMN-CACHE setting=%s seed=%d nodes=%d values/column=%d source=%d+%d%n",
                            key, seed, cached.nodeCount(), cached.valuesPerColumn(),
                            cached.columnGlsl().length(), cached.cornerGlsl().length());
                    for (int[] origin : new int[][]{{0, 0}, {-512, 256}, {1232, -568},
                            {29999952, -29999952}}) {
                        for (int levels : new int[]{1, 2, 13, 49}) {
                            final int pts = 8;
                            final double[] packed = corners(origin[0], origin[1], pts, 8, -64, levels);
                            final int count = packed.length / 3 * roots.size();
                            final float[] expected = gpu.dispatchF64WithLayers(independent.glsl(),
                                    packed, count, independent.layerBytes());
                            final float[] actual = gpu.dispatchColumnCached(cached.columnGlsl(),
                                    cached.cornerGlsl(), prefix(packed, pts * pts, levels), count,
                                    cached.valuesPerColumn(), cached.layerBytes());
                            assertBits(expected, actual);
                        }
                    }
                    if (key == NoiseGeneratorSettings.OVERWORLD && seed == 10292992L) {
                        for (int pts : new int[]{4, 16, 32, 64}) {
                            for (int levels : new int[]{13, 41, 49}) {
                                final double[] packed = corners(0, 0, pts, 4, -64, levels);
                                final double[] prefixed = prefix(packed, pts * pts, levels);
                                final int count = packed.length / 3 * roots.size();
                                final float[] expected = gpu.dispatchF64WithLayers(independent.glsl(),
                                        packed, count, independent.layerBytes());
                                assertBits(expected, gpu.dispatchColumnCached(cached.columnGlsl(),
                                        cached.cornerGlsl(), prefixed, count,
                                        cached.valuesPerColumn(), cached.layerBytes()));
                                final double[][] millis = new double[2][5];
                                for (int run = 0; run < 5; run++) {
                                    for (int turn = 0; turn < 2; turn++) {
                                        final int which = (run + turn) & 1;
                                        final long start = System.nanoTime();
                                        final float[] values = which == 0
                                                ? gpu.dispatchF64WithLayers(independent.glsl(), packed,
                                                        count, independent.layerBytes())
                                                : gpu.dispatchColumnCached(cached.columnGlsl(),
                                                        cached.cornerGlsl(), prefixed, count,
                                                        cached.valuesPerColumn(), cached.layerBytes());
                                        millis[which][run] = (System.nanoTime() - start) / 1e6;
                                        assertBits(expected, values);
                                    }
                                }
                                for (double[] times : millis) Arrays.sort(times);
                                System.out.printf("COLUMN-CACHE pts=%d levels=%d: independent median=%.3f min=%.3f ms, cached median=%.3f min=%.3f ms%n",
                                        pts, levels, millis[0][2], millis[0][0], millis[1][2], millis[1][0]);
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    void cachedHeightScansMatchIndependentAndBulk() {
        for (var key : List.of(NoiseGeneratorSettings.OVERWORLD, NoiseGeneratorSettings.AMPLIFIED)) {
            final var settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(key).value();
            for (long seed : new long[]{10292992L, 42L}) {
                final var state = RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), seed, settings);
                final var independent = GpuHeightScan26.create(state, settings, true, true, false, false);
                Assumptions.assumeTrue(independent != null, "Vulkan unavailable");
                final var cached = GpuHeightScan26.create(state, settings, true, true, true, false);
                try (independent; cached) {
                    assertNotNull(cached);
                    assertTrue(cached.hasColumnCache());
                    final var density = state.samplersWithContext(SamplerContext.builder().enableCaches().build())
                            .get(settings.noiseRouter().finalDensity());
                    final int[] bulk = BulkDensityScan.topSolidHeights(density, -512, 256, 32, 8, -61, 317);
                    assertArrayEquals(bulk, cached.tryTopSolidHeightsWithBands(-512, 256, 32, 8, -61, 317, 12));
                    assertTrue(cached.lastCachedBands > 0);
                    for (int[] origin : new int[][]{{0, 0}, {-512, 256}, {1232, -568}}) {
                        for (int maxY : new int[]{255, 319}) {
                            final int[] expected = independent.tryTopSolidHeights(
                                    origin[0], origin[1], 64, 4, -64, maxY);
                            assertNotNull(expected);
                            assertArrayEquals(expected, cached.tryTopSolidHeights(
                                    origin[0], origin[1], 64, 4, -64, maxY));
                            assertTrue(cached.lastCachedBands > 0);
                            if (key == NoiseGeneratorSettings.OVERWORLD) {
                                final double[][] millis = new double[2][5];
                                for (int run = 0; run < 5; run++) {
                                    for (int turn = 0; turn < 2; turn++) {
                                        final int which = (run + turn) & 1;
                                        final var scanner = which == 0 ? independent : cached;
                                        final long start = System.nanoTime();
                                        final int[] heights = scanner.tryTopSolidHeights(
                                                origin[0], origin[1], 64, 4, -64, maxY);
                                        millis[which][run] = (System.nanoTime() - start) / 1e6;
                                        assertArrayEquals(expected, heights);
                                        assertTrue(scanner.usesGpuUpperGraph());
                                    }
                                }
                                for (double[] times : millis) Arrays.sort(times);
                                System.out.printf("COLUMN-SCAN seed=%d origin=%d,%d maxY=%d: independent median=%.3f min=%.3f ms, cached median=%.3f min=%.3f ms bands=%d cachedBands=%d%n",
                                        seed, origin[0], origin[1], maxY,
                                        millis[0][2], millis[0][0], millis[1][2], millis[1][0],
                                        cached.lastBands, cached.lastCachedBands);
                            }
                            assertTrue(cached.hasColumnCache());
                            assertTrue(cached.usesGpuUpperGraph());
                        }
                    }
                }
            }
        }
    }

    @Test
    void sharedScannerSerializesLargeCachedSubmissions() throws Exception {
        final var settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
        final var state = RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), 42L, settings);
        final var reference = GpuHeightScan26.create(state, settings, true, true, false, false);
        Assumptions.assumeTrue(reference != null, "Vulkan unavailable");
        final var cached = GpuHeightScan26.create(state, settings, true, true, true, false);
        try (reference; cached) {
            assertNotNull(cached);
            final int[][] origins = {{0, 0}, {-512, 256}, {1232, -568}, {1024, -1024}};
            final int[][] expected = new int[origins.length][];
            for (int i = 0; i < origins.length; i++) {
                expected[i] = reference.tryTopSolidHeights(origins[i][0], origins[i][1], 32, 8, -64, 319);
                assertNotNull(expected[i]);
            }
            assertNotNull(cached.tryTopSolidHeights(0, 0, 32, 8, -64, 319));
            assertTrue(cached.lastCachedBands > 0);
            try (var pool = Executors.newFixedThreadPool(8)) {
                final var futures = new java.util.ArrayList<java.util.concurrent.Future<int[]>>();
                for (int task = 0; task < 8; task++) {
                    final int index = task % origins.length;
                    final int cells = task % 2 == 0 ? 0 : 12;
                    futures.add(pool.submit(() -> cached.tryTopSolidHeightsWithBands(
                            origins[index][0], origins[index][1], 32, 8, -64, 319, cells)));
                }
                for (int task = 0; task < futures.size(); task++) {
                    assertArrayEquals(expected[task % origins.length], futures.get(task).get(30, TimeUnit.SECONDS));
                }
            }
            assertTrue(cached.hasColumnCache());
            assertTrue(cached.usesGpuUpperGraph());
        }
    }

    @Test
    void failedCacheCompilationFallsBackAndCancellationLeavesScannerUsable() {
        final var settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
        final var state = RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), 42L, settings);
        final var graph = DensityGraph26.build(state, settings.noiseRouter().finalDensity());
        final var interpolations = GpuHeightScan26.outermostInterpolations(graph);
        for (int i = 0; i < interpolations.size(); i++) interpolations.get(i).gpuRootIndex = i;
        final var roots = interpolations.stream().map(n -> n.in.get(0)).toList();
        final var kernel = GlslGenerator26.generateCornerGrid(roots, true);
        final var upper = GlslGenerator26.generateUpperScan(interpolations, graph.root());
        final var validCache = GlslGenerator26.generateColumnCachedGrid(
                roots, GlslGenerator26.yInvariantNodes(kernel.nodes()));
        assertNotNull(validCache);
        final var invalid = new GlslGenerator26.ColumnKernel(
                "#version 450\n#error column cache test failure\nvoid main() {}\n", validCache.cornerGlsl(),
                validCache.layerBytes(), validCache.valuesPerColumn(), validCache.nodeCount(), validCache.layerCount());
        final var gpu = VulkanGpu.createOrNull();
        Assumptions.assumeTrue(gpu != null, "Vulkan unavailable");
        try (var scanner = new GpuHeightScan26(gpu, graph, interpolations, kernel, upper, invalid)) {
            assertNull(scanner.tryTopSolidHeights(0, 0, 32, 8, -64, 319, () -> true));
            assertTrue(scanner.hasColumnCache());
            final var density = state.samplersWithContext(SamplerContext.builder().enableCaches().build())
                    .get(settings.noiseRouter().finalDensity());
            final int[] expected = BulkDensityScan.topSolidHeights(density, 0, 0, 32, 8, -64, 319);
            assertArrayEquals(expected, scanner.tryTopSolidHeights(0, 0, 32, 8, -64, 319));
            assertFalse(scanner.hasColumnCache());
            assertTrue(scanner.usesGpuUpperGraph());
            assertTrue(gpu.isAvailable());
            assertArrayEquals(expected, scanner.tryTopSolidHeights(0, 0, 32, 8, -64, 319));
        }
    }

    @Test
    void columnDispatchValidatesMetadataAndCancellationBeforeNativeWork() {
        final var gpu = VulkanGpu.createOrNull();
        Assumptions.assumeTrue(gpu != null, "Vulkan unavailable");
        try (gpu) {
            final byte[] layer = new byte[1];
            assertThrows(IllegalArgumentException.class, () -> gpu.dispatchColumnCached(
                    "invalid", "invalid", new double[]{1.5, 1, 1}, 1, 1, layer));
            assertThrows(IllegalArgumentException.class, () -> gpu.dispatchColumnCached(
                    "invalid", "invalid", new double[]{1, 1, 1}, 1, 1, layer));
            final double[] input = {1, 1, 1, 0, 0, 0};
            final int[] params = {0, 0, 1, 4, 0, 0, 0, 8, 2, 1, 1};
            assertThrows(IllegalArgumentException.class, () -> gpu.dispatchHeightScanColumnCached(
                    "invalid", "invalid", "invalid", input, 1, 1, layer, params, () -> false));
            assertThrows(CancellationException.class, () -> gpu.dispatchHeightScanColumnCached(
                    "invalid", "invalid", "invalid", input, 1, 1, layer, params, () -> true));
            assertTrue(gpu.isAvailable());
        }
    }

    @Test
    void invarianceDoesNotDiscardSignedZeroOrInterpolationDependencies() {
        final var constant = new DensityGraph26.Node();
        constant.kind = DensityGraph26.Kind.CONSTANT;
        constant.f0 = -0.0F;
        final var y = new DensityGraph26.Node();
        y.kind = DensityGraph26.Kind.GRADIENT;
        y.i0 = 1;
        y.i1 = -8;
        y.i2 = 8;
        y.f1 = 0.125F;
        final var multiply = new DensityGraph26.Node();
        multiply.kind = DensityGraph26.Kind.MUL;
        multiply.in.addAll(List.of(constant, y));
        final var interpolation = new DensityGraph26.Node();
        interpolation.kind = DensityGraph26.Kind.INTERPOLATED;
        interpolation.in.add(constant);
        interpolation.i0 = 4;
        interpolation.i1 = 8;
        final var kernel = GlslGenerator26.generateMultiLazyUnbounded(List.of(multiply, interpolation));
        final var invariant = GlslGenerator26.yInvariantNodes(kernel.nodes());
        assertTrue(invariant.contains(constant));
        assertFalse(invariant.contains(y));
        assertFalse(invariant.contains(multiply));
        assertFalse(invariant.contains(interpolation));
    }

    static double[] corners(int x, int z, int pts, int stride, int minY, int levels) {
        final double[] packed = new double[pts * pts * levels * 3];
        int p = 0;
        for (int ix = 0; ix < pts; ix++) {
            for (int iz = 0; iz < pts; iz++) {
                for (int level = 0; level < levels; level++) {
                    packed[p++] = x + ix * stride;
                    packed[p++] = minY + level * 8;
                    packed[p++] = z + iz * stride;
                }
            }
        }
        return packed;
    }

    static double[] prefix(double[] packed, int columns, int levels) {
        final double[] result = new double[packed.length + 3];
        result[0] = levels;
        result[1] = packed.length / 3;
        result[2] = columns;
        System.arraycopy(packed, 0, result, 3, packed.length);
        return result;
    }

    private static void assertBits(float[] expected, float[] actual) {
        assertEquals(expected.length, actual.length);
        for (int i = 0; i < expected.length; i++) {
            if (Float.floatToRawIntBits(expected[i]) != Float.floatToRawIntBits(actual[i])) {
                assertEquals(Float.floatToRawIntBits(expected[i]), Float.floatToRawIntBits(actual[i]),
                        "corner " + i + ": " + expected[i] + " vs " + actual[i]);
            }
        }
    }
}
