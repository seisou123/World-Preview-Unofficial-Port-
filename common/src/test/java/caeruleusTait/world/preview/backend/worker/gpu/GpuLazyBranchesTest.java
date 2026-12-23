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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The eager shader remains an independent bitwise reference for branch pruning. */
class GpuLazyBranchesTest {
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
    void lazyCornersMatchEagerAcrossSeedsAndSettings() {
        final var gpu = VulkanGpu.createOrNull();
        Assumptions.assumeTrue(gpu != null, "Vulkan unavailable");
        try (gpu) {
            Assumptions.assumeTrue(gpu.supportsFloat64(), "device has no shaderFloat64");
            for (var key : List.of(NoiseGeneratorSettings.OVERWORLD, NoiseGeneratorSettings.AMPLIFIED)) {
                final var settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(key).value();
                for (long seed : new long[]{10292992L, 42L}) {
                    final var state = RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), seed, settings);
                    final var graph = DensityGraph26.build(state, settings.noiseRouter().finalDensity());
                    final var fillers = fillers(graph);
                    final var eager = GlslGenerator26.generateMultiFastUnbounded(fillers);
                    final var lazy = GlslGenerator26.generateMultiLazyUnbounded(fillers);
                    final double[] packed = corners(8, 4, new int[][]{{0, 0}, {-512, 256},
                            {1232, -568}, {-14400, -52800}, {29999952, -29999952}, {-29999952, 29999952}});
                    final int outputs = packed.length / 3 * fillers.size();
                    System.out.printf("LAZY setting=%s seed=%d nodes=%d layers=%d source=%d -> %d chars%n",
                            key, seed, eager.nodeCount(), eager.layerCount(), eager.glsl().length(), lazy.glsl().length());
                    final float[] expected = gpu.dispatchF64WithLayers(
                            eager.glsl(), packed, outputs, eager.layerBytes());
                    final long start = System.nanoTime();
                    final float[] actual = gpu.dispatchF64WithLayers(
                            lazy.glsl(), packed, outputs, lazy.layerBytes());
                    System.out.printf("LAZY compile+dispatch %.1f ms, %d outputs%n",
                            (System.nanoTime() - start) / 1e6, outputs);
                    assertBits(expected, actual);
                }
            }
        }
    }

    @Test
    void sharedBranchesAndExactEndpointsMatchCpu() {
        final var gpu = VulkanGpu.createOrNull();
        Assumptions.assumeTrue(gpu != null, "Vulkan unavailable");
        try (gpu) {
            Assumptions.assumeTrue(gpu.supportsFloat64(), "device has no shaderFloat64");
            final var selector = new DensityGraph26.Node();
            selector.kind = DensityGraph26.Kind.GRADIENT;
            selector.i0 = 0;
            selector.i1 = -16;
            selector.i2 = 16;
            selector.f1 = 0.25F;
            final var shared = node(DensityGraph26.Kind.ADD, selector, constant(0.125F));
            final var positive = node(DensityGraph26.Kind.SQUARE, shared);
            final var negative = node(DensityGraph26.Kind.SUB, constant(-0.0F), shared);
            final var range = node(DensityGraph26.Kind.RANGE_CHOICE, selector, positive, negative);
            range.f0 = 0.0F;
            range.f1 = 1.0F;
            final var interval = node(DensityGraph26.Kind.INTERVAL_SELECT,
                    selector, negative, shared, positive, range);
            interval.numbers = new float[]{-1.0F, 0.0F, 1.0F};
            final var lerp = node(DensityGraph26.Kind.LERP, selector, interval, range);
            final var spline = node(DensityGraph26.Kind.SPLINE);
            final var nested = new DensityGraph26.SplineMultipoint(shared,
                    new float[]{-1.0F, 1.0F}, new float[]{0.25F, -0.5F},
                    new DensityGraph26.SplineTree[]{new DensityGraph26.SplineConstant(-2.0F),
                            new DensityGraph26.SplineConstant(3.0F)});
            spline.spline = new DensityGraph26.SplineMultipoint(selector,
                    new float[]{-1.0F, 0.0F, 1.0F}, new float[]{0.0F, 0.5F, 0.0F},
                    new DensityGraph26.SplineTree[]{nested, new DensityGraph26.SplineConstant(0.5F), nested});
            final var splineRange = node(DensityGraph26.Kind.RANGE_CHOICE, selector, spline, interval);
            splineRange.f0 = -1.0F;
            splineRange.f1 = 1.0F;
            final List<DensityGraph26.Node> roots = new ArrayList<>(
                    List.of(lerp, range, interval, shared, lerp, splineRange, spline));
            for (float alpha : new float[]{-0.0F, 0.0F, 1.0F, -1.0F, 0.5F, 2.0F}) {
                roots.add(node(DensityGraph26.Kind.LERP, constant(alpha), constant(-0.0F), constant(-2.0F)));
            }
            roots.add(node(DensityGraph26.Kind.LERP, constant(-0.0F), constant(-0.0F), constant(Float.NaN)));
            roots.add(node(DensityGraph26.Kind.LERP, constant(1.0F), constant(Float.POSITIVE_INFINITY), constant(-0.0F)));
            roots.add(node(DensityGraph26.Kind.INTERVAL_SELECT, selector, shared));
            roots.getLast().numbers = new float[0];
            for (float selected : new float[]{Float.NaN, Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY}) {
                final var choice = node(DensityGraph26.Kind.RANGE_CHOICE, constant(selected), shared, range);
                choice.f0 = -1.0F;
                choice.f1 = 1.0F;
                roots.add(choice);
                final var select = node(DensityGraph26.Kind.INTERVAL_SELECT,
                        constant(selected), shared, range, interval);
                select.numbers = new float[]{-1.0F, 1.0F};
                roots.add(select);
            }
            final double[] packed = new double[17 * 3];
            final float[] expected = new float[17 * roots.size()];
            for (int i = 0; i < 17; i++) {
                final int x = i - 8;
                packed[i * 3] = x;
                for (int r = 0; r < roots.size(); r++) {
                    expected[i * roots.size() + r] = DensityGraph26.evalNode(roots.get(r), x, 0, 0);
                }
            }
            for (var kernel : List.of(GlslGenerator26.generateMultiFastUnbounded(roots),
                    GlslGenerator26.generateMultiLazyUnbounded(roots))) {
                assertBits(expected, gpu.dispatchF64(kernel.glsl(), packed, expected.length));
            }
        }
    }

    @Test
    void measureCornerBranchesOnFullWorkUnit() {
        final var gpu = VulkanGpu.createOrNull();
        Assumptions.assumeTrue(gpu != null, "Vulkan unavailable");
        try (gpu) {
            Assumptions.assumeTrue(gpu.supportsFloat64(), "device has no shaderFloat64");
            final var settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                    .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
            final var state = RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), 10292992L, settings);
            final var graph = DensityGraph26.build(state, settings.noiseRouter().finalDensity());
            final var fillers = fillers(graph);
            final var eager = GlslGenerator26.generateMultiFastUnbounded(fillers);
            final var lazy = GlslGenerator26.generateMultiLazyUnbounded(fillers);
            final double[] packed = corners(64, 4, new int[][]{{0, 0}});
            final int outputs = packed.length / 3 * fillers.size();
            final float[] expected = gpu.dispatchF64WithLayers(eager.glsl(), packed, outputs, eager.layerBytes());
            assertBits(expected, gpu.dispatchF64WithLayers(lazy.glsl(), packed, outputs, lazy.layerBytes()));
            final double[][] millis = new double[2][5];
            for (int run = 0; run < millis[0].length; run++) {
                for (int turn = 0; turn < 2; turn++) {
                    final int which = (run + turn) & 1;
                    final var kernel = which == 0 ? eager : lazy;
                    final long start = System.nanoTime();
                    final float[] values = gpu.dispatchF64WithLayers(
                            kernel.glsl(), packed, outputs, kernel.layerBytes());
                    millis[which][run] = (System.nanoTime() - start) / 1e6;
                    assertBits(expected, values);
                }
            }
            for (double[] times : millis) Arrays.sort(times);
            System.out.printf("LAZY FULL %d positions: eager median=%.3f min=%.3f ms, lazy median=%.3f min=%.3f ms%n",
                    packed.length / 3, millis[0][2], millis[0][0], millis[1][2], millis[1][0]);
        }
    }

    @Test
    void lazyHeightScansMatchEagerWithSameBandPolicy() {
        final var settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
        for (long seed : new long[]{10292992L, 42L}) {
            final var state = RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), seed, settings);
            final var eager = GpuHeightScan26.create(state, settings, true, false, false);
            Assumptions.assumeTrue(eager != null, "Vulkan unavailable");
            final var lazy = GpuHeightScan26.create(state, settings, true, true, false);
            try (eager; lazy) {
                assertNotNull(lazy);
                assertNotNull(eager.tryTopSolidHeights(0, 0, 4, 4, -64, 255));
                assertNotNull(lazy.tryTopSolidHeights(0, 0, 4, 4, -64, 255));
                for (int pts : new int[]{4, 16, 32}) {
                    final int stride = Math.max(4, 256 / pts);
                    final int[] expected = eager.tryTopSolidHeights(-512, 256, pts, stride, -64, 255);
                    assertNotNull(expected);
                    final double[][] millis = new double[2][5];
                    for (int run = 0; run < millis[0].length; run++) {
                        for (int turn = 0; turn < 2; turn++) {
                            final int which = (run + turn) & 1;
                            final var scanner = which == 0 ? eager : lazy;
                            final long start = System.nanoTime();
                            final int[] actual = scanner.tryTopSolidHeights(-512, 256, pts, stride, -64, 255);
                            millis[which][run] = (System.nanoTime() - start) / 1e6;
                            assertArrayEquals(expected, actual);
                            assertTrue(scanner.usesGpuUpperGraph());
                        }
                    }
                    for (double[] times : millis) Arrays.sort(times);
                    System.out.printf("LAZY SMALL seed=%d pts=%d: eager median=%.3f min=%.3f ms, lazy median=%.3f min=%.3f ms%n",
                            seed, pts, millis[0][2], millis[0][0], millis[1][2], millis[1][0]);
                }
                for (int[] origin : new int[][]{{0, 0}, {-512, 256}, {1232, -568}}) {
                    for (int maxY : new int[]{255, 319}) {
                        final int[] expected = eager.tryTopSolidHeights(origin[0], origin[1], 64, 4, -64, maxY);
                        assertNotNull(expected);
                        final double[][] millis = new double[2][5];
                        for (int run = 0; run < millis[0].length; run++) {
                            for (int turn = 0; turn < 2; turn++) {
                                final int which = (run + turn) & 1;
                                final var scanner = which == 0 ? eager : lazy;
                                final long start = System.nanoTime();
                                final int[] actual = scanner.tryTopSolidHeights(
                                        origin[0], origin[1], 64, 4, -64, maxY);
                                millis[which][run] = (System.nanoTime() - start) / 1e6;
                                assertArrayEquals(expected, actual);
                                assertTrue(scanner.usesGpuUpperGraph());
                            }
                        }
                        for (double[] times : millis) Arrays.sort(times);
                        System.out.printf("LAZY SCAN seed=%d origin=%d,%d maxY=%d: eager median=%.3f min=%.3f ms, lazy median=%.3f min=%.3f ms%n",
                                seed, origin[0], origin[1], maxY,
                                millis[0][2], millis[0][0], millis[1][2], millis[1][0]);
                    }
                }
            }
        }
    }

    @Test
    void amplifiedHeightsMatchBulkAtPartialYBounds() {
        final var settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(NoiseGeneratorSettings.AMPLIFIED).value();
        final var state = RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), 42L, settings);
        final var density = state.samplersWithContext(SamplerContext.builder().enableCaches().build())
                .get(settings.noiseRouter().finalDensity());
        final var scanner = GpuHeightScan26.create(state, settings, true, true);
        Assumptions.assumeTrue(scanner != null, "Vulkan unavailable");
        try (scanner) {
            for (int[] origin : new int[][]{{-512, 256}, {1232, -568}}) {
                for (int[] range : new int[][]{{-64, 319}, {-61, 251}, {241, 317}}) {
                    final int[] expected = BulkDensityScan.topSolidHeights(
                            density, origin[0], origin[1], 16, 8, range[0], range[1]);
                    assertArrayEquals(expected, scanner.tryTopSolidHeightsWithBands(
                            origin[0], origin[1], 16, 8, range[0], range[1], 12));
                    assertTrue(scanner.usesGpuUpperGraph());
                }
            }
        }
    }

    @Test
    void nestedBranchesHaveLinearSourceSize() {
        var lerp = constant(2.0F);
        var range = constant(3.0F);
        for (int i = 0; i < 32; i++) {
            final var selector = node(DensityGraph26.Kind.GRADIENT);
            selector.i0 = i % 3;
            selector.i1 = -8;
            selector.i2 = 8;
            selector.f1 = 0.125F;
            lerp = node(DensityGraph26.Kind.LERP, selector, lerp, constant(i + 4.0F));
            final var choice = node(DensityGraph26.Kind.RANGE_CHOICE, selector, range, range);
            choice.f0 = 0.0F;
            choice.f1 = 1.0F;
            range = choice;
        }
        final var kernel = GlslGenerator26.generateMultiLazyUnbounded(List.of(lerp, range));
        assertTrue(kernel.glsl().length() < 100_000,
                "linear graph must not produce exponentially duplicated shader source");
        for (int id = 0; id < kernel.nodeCount(); id++) {
            final String assignment = "n" + id + " = ";
            final int assignments = kernel.nodes().get(id).kind == DensityGraph26.Kind.RANGE_CHOICE ? 2 : 1;
            assertEquals(assignments, kernel.glsl().split(assignment, -1).length - 1,
                    "node " + id + " must have one computation body");
        }
    }

    private static List<DensityGraph26.Node> fillers(DensityGraph26 graph) {
        final List<DensityGraph26.Node> roots = new ArrayList<>();
        // Every interpolation is a valid corner identity, including any nested one.
        for (var node : graph.nodes()) {
            if (node.kind == DensityGraph26.Kind.INTERPOLATED) roots.add(node.in.get(0));
        }
        return roots;
    }

    private static double[] corners(int pts, int stride, int[][] origins) {
        final int levels = 49;
        final double[] packed = new double[origins.length * pts * pts * levels * 3];
        int p = 0;
        for (int[] origin : origins) {
            for (int ix = 0; ix < pts; ix++) {
                for (int iz = 0; iz < pts; iz++) {
                    for (int level = 0; level < levels; level++) {
                        packed[p++] = origin[0] + ix * stride;
                        packed[p++] = -64 + level * 8;
                        packed[p++] = origin[1] + iz * stride;
                    }
                }
            }
        }
        return packed;
    }

    private static DensityGraph26.Node constant(float value) {
        final var node = new DensityGraph26.Node();
        node.kind = DensityGraph26.Kind.CONSTANT;
        node.f0 = value;
        return node;
    }

    private static DensityGraph26.Node node(DensityGraph26.Kind kind, DensityGraph26.Node... inputs) {
        final var node = new DensityGraph26.Node();
        node.kind = kind;
        node.in.addAll(List.of(inputs));
        return node;
    }

    private static void assertBits(float[] expected, float[] actual) {
        assertEquals(expected.length, actual.length);
        for (int i = 0; i < expected.length; i++) {
            if (Float.floatToRawIntBits(expected[i]) != Float.floatToRawIntBits(actual[i])) {
                assertEquals(Float.floatToRawIntBits(expected[i]), Float.floatToRawIntBits(actual[i]),
                        "corner output " + i + ": " + expected[i] + " vs " + actual[i]);
            }
        }
    }
}
