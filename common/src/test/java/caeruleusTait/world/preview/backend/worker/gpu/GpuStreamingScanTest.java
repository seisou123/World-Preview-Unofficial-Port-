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
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Keeps the staged scan as a reference for on-demand corner evaluation. */
class GpuStreamingScanTest {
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
    void streamingHeightsMatchBulkAcrossCellBounds() {
        final var gpu = VulkanGpu.createOrNull();
        Assumptions.assumeTrue(gpu != null, "Vulkan unavailable");
        try (gpu) {
            Assumptions.assumeTrue(gpu.supportsFloat64(), "device has no shaderFloat64");
            for (var key : List.of(NoiseGeneratorSettings.OVERWORLD, NoiseGeneratorSettings.AMPLIFIED)) {
                final var settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(key).value();
                for (long seed : new long[]{10292992L, 42L}) {
                    final var state = RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), seed, settings);
                    final var graph = DensityGraph26.build(state, settings.noiseRouter().finalDensity());
                    final var interpolations = GpuHeightScan26.outermostInterpolations(graph);
                    final var kernel = GlslGenerator26.generateStreamingScan(interpolations, graph.root());
                    System.out.printf("STREAMING settings=%s seed=%d source=%d nodes=%d layers=%d%n",
                            key, seed, kernel.glsl().length(), kernel.nodeCount(), kernel.layerCount());
                    final var density = state.samplersWithContext(SamplerContext.builder().enableCaches().build())
                            .get(settings.noiseRouter().finalDensity());
                    for (int[] origin : new int[][]{{0, 0}, {-512, 256}, {1232, -568}}) {
                        for (int[] range : new int[][]{{-64, 319}, {-61, 251}, {65, 145}, {-8, -1},
                                {64, 64}, {-64, -64}, {200, 207}, {8, 7}}) {
                            final int pts = 8;
                            final int[] expected = BulkDensityScan.topSolidHeights(density,
                                    origin[0], origin[1], pts, 8, range[0], range[1]);
                            final double[] params = {origin[0], origin[1], pts, 8, range[0], range[1], pts * pts};
                            final int[] actual = gpu.dispatchStreaming(kernel.glsl(), params,
                                    pts * pts, kernel.layerBytes(), () -> false);
                            assertArrayEquals(expected, actual,
                                    "seed=" + seed + " origin=" + Arrays.toString(origin)
                                            + " range=" + Arrays.toString(range));
                        }
                    }
                }
            }
        }
    }

    @Test
    void defaultStreamingMatchesStagedAcrossTerrainAndRanges() {
        for (var key : List.of(NoiseGeneratorSettings.OVERWORLD, NoiseGeneratorSettings.AMPLIFIED)) {
            final var settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(key).value();
            for (long seed : new long[]{10292992L, 42L}) {
                final var state = RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), seed, settings);
                final var staged = GpuHeightScan26.create(state, settings, true, true, true, false);
                Assumptions.assumeTrue(staged != null, "Vulkan unavailable");
                final var streaming = GpuHeightScan26.create(state, settings, true, true, true, true);
                try (staged; streaming) {
                    assertNotNull(streaming);
                    for (int[] origin : new int[][]{{0, 0}, {-512, 256}, {1232, -568}, {-14400, -52800}}) {
                        for (int[] range : new int[][]{{-64, 255}, {-64, 319}, {-61, 251}, {200, 319}}) {
                            final int[] expected = staged.tryTopSolidHeights(
                                    origin[0], origin[1], 64, 4, range[0], range[1]);
                            assertNotNull(expected);
                            assertArrayEquals(expected, streaming.tryTopSolidHeights(
                                    origin[0], origin[1], 64, 4, range[0], range[1]));
                            assertTrue(streaming.lastStreaming);
                            final double[][] millis = new double[2][5];
                            for (int run = 0; run < millis[0].length; run++) {
                                for (int turn = 0; turn < 2; turn++) {
                                    final int which = (run + turn) & 1;
                                    final var scanner = which == 0 ? staged : streaming;
                                    final long start = System.nanoTime();
                                    final int[] heights = scanner.tryTopSolidHeights(
                                            origin[0], origin[1], 64, 4, range[0], range[1]);
                                    millis[which][run] = (System.nanoTime() - start) / 1e6;
                                    assertArrayEquals(expected, heights);
                                    assertTrue(scanner.usesGpuUpperGraph());
                                }
                            }
                            for (double[] times : millis) Arrays.sort(times);
                            System.out.printf("STREAMING-DEFAULT settings=%s seed=%d origin=%d,%d range=%d..%d: staged median=%.3f min=%.3f ms, streaming median=%.3f min=%.3f ms%n",
                                    key, seed, origin[0], origin[1], range[0], range[1],
                                    millis[0][2], millis[0][0], millis[1][2], millis[1][0]);
                        }
                    }
                }
            }
        }
    }

    @Test
    void syntheticCellsMatchStagedForEveryYResidueAndRawCornerEdge() {
        final var gpu = VulkanGpu.createOrNull();
        Assumptions.assumeTrue(gpu != null, "Vulkan unavailable");
        try (gpu) {
            Assumptions.assumeTrue(gpu.supportsFloat64(), "device has no shaderFloat64");
            final var gradient = node(DensityGraph26.Kind.GRADIENT);
            gradient.i0 = 1;
            gradient.i1 = -64;
            gradient.i2 = 64;
            gradient.f0 = -0.137F;
            gradient.f1 = 0.03137F;
            final var varying = interpolation(gradient);
            final var square = node(DensityGraph26.Kind.SQUARE, varying);
            final var island = node(DensityGraph26.Kind.SUB, constant(0.04F), square);
            final var negativeZero = interpolation(constant(-0.0F));
            final var inverseZero = node(DensityGraph26.Kind.DIV, constant(1.0F), negativeZero);
            final var infinity = interpolation(constant(Float.POSITIVE_INFINITY));
            final var shared = interpolation(node(DensityGraph26.Kind.ADD, gradient, constant(0.1F)));
            final var mixed = node(DensityGraph26.Kind.SUB,
                    node(DensityGraph26.Kind.ADD, varying, shared), gradient);
            final List<List<DensityGraph26.Node>> groups = List.of(List.of(varying), List.of(varying),
                    List.of(negativeZero), List.of(infinity), List.of(shared, varying, shared),
                    List.of(interpolation(constant(1.0F))));
            final List<DensityGraph26.Node> outputs = List.of(varying, island, inverseZero,
                    infinity, mixed, groups.getLast().getFirst());
            for (int group = 0; group < groups.size(); group++) {
                final var interpolations = groups.get(group);
                final var roots = interpolations.stream().map(n -> n.in.get(0)).toList();
                final var corners = GlslGenerator26.generateMultiLazyUnbounded(roots);
                final var upper = GlslGenerator26.generateUpperScan(interpolations, outputs.get(group));
                final var streaming = GlslGenerator26.generateStreamingScan(interpolations, outputs.get(group));
                final byte[] layers = corners.layerBytes().length == 0 ? new byte[1080] : corners.layerBytes();
                for (int bottom = -17; bottom <= 8; bottom++) {
                    for (int top = bottom; top <= bottom + 9; top++) {
                        final int yStart = Math.floorDiv(bottom, 8) * 8;
                        final int levels = Math.floorDiv(top + 7, 8) - Math.floorDiv(yStart, 8) + 1;
                        final double[] packed = GpuColumnCacheTest.corners(0, 0, 1, 4, yStart, levels);
                        final float[] values = gpu.dispatchF64WithLayers(corners.glsl(), packed,
                                levels * roots.size(), layers);
                        final int[] params = {0, 0, 1, 4, yStart, bottom, top, 8, levels, roots.size(), 1};
                        final int[] expected = gpu.dispatchScan(upper.glsl(), values, 1, params);
                        assertArrayEquals(expected, gpu.dispatchStreaming(streaming.glsl(),
                                new double[]{0, 0, 1, 4, bottom, top, 1}, 1, layers, () -> false),
                                "synthetic=" + group + " range=" + bottom + ".." + top);
                    }
                }
            }
        }
    }

    @Test
    void checkedStreamingRetainsHighestUncertaintyAcrossNegativeAirAndLanes() {
        final var gpu = VulkanGpu.createOrNull();
        Assumptions.assumeTrue(gpu != null, "Vulkan unavailable");
        try (gpu) {
            Assumptions.assumeTrue(gpu.supportsFloat64(), "device has no shaderFloat64");
            final var gradient = node(DensityGraph26.Kind.GRADIENT);
            gradient.i0 = 1;
            gradient.i1 = -64;
            gradient.i2 = 128;
            gradient.i3 = 0;
            gradient.f0 = 0;
            gradient.f1 = 1;
            final var filler = interpolation(constant(0));
            final var ground = choice(gradient, -64, 11, constant(1), constant(-1));
            for (float uncertain : new float[]{-0.0005F, 0.0005F, Float.NaN, Float.POSITIVE_INFINITY,
                    Float.NEGATIVE_INFINITY}) {
                final var island = choice(gradient, 80, 81, constant(uncertain), ground);
                final var root = node(DensityGraph26.Kind.ADD, island, filler);
                for (int lanes : new int[]{1, 4, 8}) {
                    final var kernel = lanes == 1 ? GlslGenerator26.generateStreamingScan(List.of(filler), root, true)
                            : GlslGenerator26.generateStreamingLaneScan(List.of(filler), root, lanes, true);
                    final byte[] layers = kernel.layerBytes().length == 0 ? new byte[1080] : kernel.layerBytes();
                    final double[] params = {-4, 8, 3, 4, -64, 95, 6, 1};
                    final int[] words = lanes == 1
                            ? gpu.dispatchStreaming(kernel.glsl(), params, 6, layers, () -> false)
                            : gpu.dispatchStreamingLanes(kernel.glsl(), params, 6, lanes, layers, () -> false);
                    final int expectedHeight = uncertain > 0 ? 81 : 11;
                    for (int word : words) {
                        org.junit.jupiter.api.Assertions.assertEquals(expectedHeight, -64 + (word & 0xffff));
                        org.junit.jupiter.api.Assertions.assertEquals(80, -64 + (word >>> 16) - 1,
                                "negative air below an uncertain floating island must not clear its watermark");
                    }
                }
            }
            final var belowGround = choice(gradient, -64, 0, constant(-0.0005F), ground);
            final var root = node(DensityGraph26.Kind.ADD, belowGround, filler);
            final var kernel = GlslGenerator26.generateStreamingLaneScan(List.of(filler), root, 8, true);
            final int[] words = gpu.dispatchStreamingLanes(kernel.glsl(), new double[]{0, 0, 1, 4, -64, 95, 1},
                    1, 8, new byte[1080], () -> false);
            org.junit.jupiter.api.Assertions.assertEquals(11, -64 + (words[0] & 0xffff));
            org.junit.jupiter.api.Assertions.assertEquals(0, words[0] >>> 16,
                    "uncertainty below the final hit is irrelevant even in a different lane");
        }
    }

    private static DensityGraph26.Node choice(DensityGraph26.Node selector, float min, float max,
                                               DensityGraph26.Node inside, DensityGraph26.Node outside) {
        final var node = node(DensityGraph26.Kind.RANGE_CHOICE, selector, inside, outside);
        node.f0 = min;
        node.f1 = max;
        return node;
    }

    @Test
    void invalidInterpolationCutIsRejected() {
        final var inner = interpolation(constant(-0.25F));
        inner.i1 = 16;
        final var outer = interpolation(inner);
        assertThrows(UnsupportedOperationException.class,
                () -> GlslGenerator26.generateStreamingScan(List.of(outer), outer));
        final var missing = interpolation(constant(0.25F));
        final var root = node(DensityGraph26.Kind.ADD, outer, missing);
        assertThrows(UnsupportedOperationException.class,
                () -> GlslGenerator26.generateUpperScan(List.of(outer), root));
    }

    @Test
    void concurrentStreamingAndStagedCallsShareOneDevice() throws Exception {
        final var settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
        final var state = RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), 42L, settings);
        final var staged = GpuHeightScan26.create(state, settings, true, true, true, false);
        Assumptions.assumeTrue(staged != null, "Vulkan unavailable");
        final var streaming = GpuHeightScan26.create(state, settings, true, true, true, true);
        try (staged; streaming) {
            assertNotNull(streaming);
            final int[][] origins = {{0, 0}, {-512, 256}, {1232, -568}, {-14400, -52800}};
            final int[][] expected = new int[origins.length][];
            for (int i = 0; i < origins.length; i++) {
                expected[i] = staged.tryTopSolidHeights(origins[i][0], origins[i][1], 64, 4, -64, 319);
                assertNotNull(expected[i]);
            }
            assertNull(streaming.tryTopSolidHeights(0, 0, 64, 4, -64, 319, () -> true));
            assertTrue(streaming.hasStreamingScan());
            assertNotNull(streaming.tryTopSolidHeights(0, 0, 64, 4, -64, 319));
            assertTrue(streaming.lastStreaming);
            try (var pool = Executors.newFixedThreadPool(8)) {
                final var futures = new java.util.ArrayList<java.util.concurrent.Future<int[]>>();
                for (int task = 0; task < 8; task++) {
                    final int index = task % origins.length;
                    final boolean fused = task % 2 == 0;
                    futures.add(pool.submit(() -> fused
                            ? streaming.tryTopSolidHeights(origins[index][0], origins[index][1], 64, 4, -64, 319)
                            : streaming.tryTopSolidHeightsWithBands(origins[index][0], origins[index][1], 64, 4,
                                    -64, 319, 12)));
                }
                for (int task = 0; task < futures.size(); task++) {
                    assertArrayEquals(expected[task % origins.length], futures.get(task).get(30, TimeUnit.SECONDS));
                }
            }
            assertTrue(streaming.hasStreamingScan());
            assertTrue(streaming.hasColumnCache());
            assertTrue(streaming.usesGpuUpperGraph());
            assertNotNull(streaming.tryTopSolidHeights(0, 0, 4, 4, -64, 319));
            assertTrue(streaming.lastStreaming, "small units use lane streaming");
        }
    }

    @Test
    void failedStreamingCompilationKeepsStagedGpuPath() {
        final var settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
        final var state = RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), 42L, settings);
        final var graph = DensityGraph26.build(state, settings.noiseRouter().finalDensity());
        final var interpolations = GpuHeightScan26.outermostInterpolations(graph);
        for (int i = 0; i < interpolations.size(); i++) interpolations.get(i).gpuRootIndex = i;
        final var fillers = interpolations.stream().map(n -> n.in.get(0)).toList();
        final var kernel = GlslGenerator26.generateCornerGrid(fillers, true);
        final var upper = GlslGenerator26.generateUpperScan(interpolations, graph.root());
        final var columns = GlslGenerator26.generateColumnCachedGrid(
                fillers, GlslGenerator26.yInvariantNodes(kernel.nodes()));
        final var invalid = new GlslGenerator26.Kernel(
                "#version 450\n#error streaming scan test failure\nvoid main() {}\n",
                kernel.layerBytes(), kernel.layerCount(), kernel.nodeCount(), kernel.nodes());
        final var gpu = VulkanGpu.createOrNull();
        Assumptions.assumeTrue(gpu != null, "Vulkan unavailable");
        try (var scanner = new GpuHeightScan26(gpu, graph, interpolations, kernel, upper, columns, invalid)) {
            assertNull(scanner.tryTopSolidHeights(0, 0, 64, 4, -64, 319, () -> true));
            assertTrue(scanner.hasStreamingScan());
            final var density = state.samplersWithContext(SamplerContext.builder().enableCaches().build())
                    .get(settings.noiseRouter().finalDensity());
            final int[] expected = BulkDensityScan.topSolidHeights(density, 0, 0, 64, 4, -64, 319);
            assertArrayEquals(expected, scanner.tryTopSolidHeights(0, 0, 64, 4, -64, 319));
            assertFalse(scanner.hasStreamingScan());
            assertFalse(scanner.lastStreaming);
            assertTrue(scanner.hasColumnCache());
            assertTrue(scanner.usesGpuUpperGraph());
            assertTrue(gpu.isAvailable());
            assertArrayEquals(expected, scanner.tryTopSolidHeights(0, 0, 64, 4, -64, 319));
        }
    }

    private static DensityGraph26.Node constant(float value) {
        final var node = node(DensityGraph26.Kind.CONSTANT);
        node.f0 = value;
        return node;
    }

    private static DensityGraph26.Node interpolation(DensityGraph26.Node input) {
        final var node = node(DensityGraph26.Kind.INTERPOLATED, input);
        node.i0 = 4;
        node.i1 = 8;
        return node;
    }

    private static DensityGraph26.Node node(DensityGraph26.Kind kind, DensityGraph26.Node... inputs) {
        final var node = new DensityGraph26.Node();
        node.kind = kind;
        node.in.addAll(List.of(inputs));
        return node;
    }

    @Test
    void measureStreamingAgainstStagedColumnCache() {
        final var settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
        final var state = RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), 10292992L, settings);
        final var graph = DensityGraph26.build(state, settings.noiseRouter().finalDensity());
        final var kernel = GlslGenerator26.generateStreamingScan(
                GpuHeightScan26.outermostInterpolations(graph), graph.root());
        final var scanner = GpuHeightScan26.create(state, settings, true, true, true, false);
        Assumptions.assumeTrue(scanner != null, "Vulkan unavailable");
        final var gpu = VulkanGpu.createOrNull();
        assertNotNull(gpu);
        try (scanner; gpu) {
            for (int pts : new int[]{4, 16, 32, 64}) {
                for (int maxY : new int[]{255, 319}) {
                    final int[] expected = scanner.tryTopSolidHeights(0, 0, pts, 4, -64, maxY);
                    assertNotNull(expected);
                    final double[] params = {0, 0, pts, 4, -64, maxY, pts * pts};
                    assertArrayEquals(expected, gpu.dispatchStreaming(kernel.glsl(), params,
                            pts * pts, kernel.layerBytes(), () -> false));
                    final double[][] millis = new double[2][5];
                    for (int run = 0; run < millis[0].length; run++) {
                        for (int turn = 0; turn < 2; turn++) {
                            final int which = (run + turn) & 1;
                            final long start = System.nanoTime();
                            final int[] heights = which == 0
                                    ? scanner.tryTopSolidHeights(0, 0, pts, 4, -64, maxY)
                                    : gpu.dispatchStreaming(kernel.glsl(), params,
                                            pts * pts, kernel.layerBytes(), () -> false);
                            millis[which][run] = (System.nanoTime() - start) / 1e6;
                            assertArrayEquals(expected, heights);
                        }
                    }
                    for (double[] times : millis) Arrays.sort(times);
                    System.out.printf("STREAMING pts=%d maxY=%d: staged median=%.3f min=%.3f ms, streaming median=%.3f min=%.3f ms%n",
                            pts, maxY, millis[0][2], millis[0][0], millis[1][2], millis[1][0]);
                }
            }
        }
    }
}
