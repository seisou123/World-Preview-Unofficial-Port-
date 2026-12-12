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
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensitySamplerSet;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * GPU version of the interpolation split: the five outermost interpolation
 * fillers are evaluated by one fused Vulkan kernel at the cell corners, and the
 * upper graph is evaluated per block on the CPU from those corner grids.
 */
class HeightSplitGpuTest {

    private static final long SEED = 10292992L;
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
    void gpuSplitHeightsMatchBulkScan() {
        final VulkanGpu gpu = VulkanGpu.createOrNull();
        Assumptions.assumeTrue(gpu != null, "Vulkan unavailable");
        try (gpu) {
            Assumptions.assumeTrue(gpu.supportsFloat64(), "device has no shaderFloat64");
            final RandomState state = RandomState.create(
                    lookup.lookupOrThrow(Registries.NOISE), SEED, overworld);
            final DensityFunction root = overworld.noiseRouter().finalDensity();
            final DensityGraph26 graph = DensityGraph26.build(state, root);
            final DensitySamplerSet samplers = state.samplersWithContext(
                    SamplerContext.builder().enableCaches().build());
            final var density = samplers.get(root);

            final List<DensityGraph26.Node> outermost = outermostInterpolations(graph);
            final List<DensityGraph26.Node> fillers = new ArrayList<>();
            for (DensityGraph26.Node interpolation : outermost) {
                fillers.add(interpolation.in.get(0));
            }

            final int minY = overworld.noiseSettings().minY();
            final int maxY = minY + overworld.noiseSettings().height() - 1;
            final int yStart = Math.floorDiv(minY, 8) * 8;
            final int levels = Math.floorDiv(maxY + 7, 8) - Math.floorDiv(yStart, 8) + 1;
            final int pts = 4;
            final int stride = 4;
            final int[][] origins = {{0, 0}, {-32, 16}, {1232, -568}};
            final int perOrigin = pts * pts * levels;
            final int positions = origins.length * perOrigin;
            final int rootCount = fillers.size();

            final double[] packed = new double[positions * 3];
            int p = 0;
            for (int[] origin : origins) {
                for (int ix = 0; ix < pts; ix++) {
                    for (int iz = 0; iz < pts; iz++) {
                        for (int level = 0; level < levels; level++) {
                            packed[p++] = origin[0] + ix * stride;
                            packed[p++] = yStart + level * 8;
                            packed[p++] = origin[1] + iz * stride;
                        }
                    }
                }
            }

            final GlslGenerator26.Kernel kernel =
                    GlslGenerator26.generateMulti(fillers, positions);
            System.out.println("SPLIT-GPU kernel roots=" + rootCount
                    + " nodes=" + kernel.nodeCount() + " layers=" + kernel.layerCount()
                    + " glsl=" + kernel.glsl().length() + " chars");

            final long dispatchStart = System.nanoTime();
            final float[] values = gpu.dispatchF64WithLayers(kernel.glsl(), packed,
                    positions * rootCount, kernel.layerBytes());
            final long dispatchEnd = System.nanoTime();
            System.out.printf("SPLIT-GPU dispatch: %.1f ms for %d positions x %d roots%n",
                    (dispatchEnd - dispatchStart) / 1e6, positions, rootCount);

            final long warmStart = System.nanoTime();
            gpu.dispatchF64WithLayers(kernel.glsl(), packed, positions * rootCount,
                    kernel.layerBytes());
            final long warmEnd = System.nanoTime();
            System.out.printf("SPLIT-GPU warm dispatch: %.3f ms%n",
                    (warmEnd - warmStart) / 1e6);

            final GlslGenerator26.Kernel fastKernel =
                    GlslGenerator26.generateMultiFastUnbounded(fillers);
            final long fastStart = System.nanoTime();
            final float[] fastValues = gpu.dispatchF64WithLayers(fastKernel.glsl(), packed,
                    positions * rootCount, fastKernel.layerBytes());
            final long fastEnd = System.nanoTime();
            final long fastWarmStart = System.nanoTime();
            gpu.dispatchF64WithLayers(fastKernel.glsl(), packed, positions * rootCount,
                    fastKernel.layerBytes());
            final long fastWarmEnd = System.nanoTime();
            int fastMismatches = 0;
            for (int i = 0; i < values.length; i++) {
                if (Float.floatToRawIntBits(values[i])
                        != Float.floatToRawIntBits(fastValues[i])) {
                    fastMismatches++;
                    if (fastMismatches <= 8) {
                        System.out.println("SPLIT-GPU fast mismatch at " + i
                                + " double=" + values[i] + " fast=" + fastValues[i]);
                    }
                }
            }
            System.out.printf("SPLIT-GPU fast: compile %.1f ms, warm %.3f ms, %d/%d mismatches%n",
                    (fastEnd - fastStart) / 1e6, (fastWarmEnd - fastWarmStart) / 1e6,
                    fastMismatches, values.length);

            for (int scale : new int[]{1, 4, 16, 48}) {
                final double[] big = new double[packed.length * scale];
                for (int i = 0; i < scale; i++) {
                    System.arraycopy(packed, 0, big, i * packed.length, packed.length);
                }
                final int bigPositions = positions * scale;
                final float[] bigValues = gpu.dispatchF64WithLayers(
                        fastKernel.glsl(), big, bigPositions * rootCount, fastKernel.layerBytes());
                for (int i = 0; i < bigValues.length; i++) {
                    assertEquals(Float.floatToRawIntBits(fastValues[i % fastValues.length]),
                            Float.floatToRawIntBits(bigValues[i]), "expanded batch output " + i);
                }
                double best = Double.MAX_VALUE;
                for (int run = 0; run < 3; run++) {
                    final long t0 = System.nanoTime();
                    gpu.dispatchF64WithLayers(fastKernel.glsl(), big,
                            bigPositions * rootCount, fastKernel.layerBytes());
                    final long t1 = System.nanoTime();
                    best = Math.min(best, (t1 - t0) / 1e6);
                }
                System.out.printf("SPLIT-GPU batch %d: %.3f ms, %.4f ms/1000 positions%n",
                        bigPositions, best, best * 1000.0 / bigPositions);
            }

            int total = 0;
            int mismatches = 0;
            final long upperStart = System.nanoTime();
            for (int o = 0; o < origins.length; o++) {
                final int[] origin = origins[o];
                final int originBase = o * perOrigin;
                final Map<DensityGraph26.Node, float[]> grids = new IdentityHashMap<>();
                final Map<DensityGraph26.Node, Boolean> provided = new IdentityHashMap<>();
                for (int r = 0; r < rootCount; r++) {
                    final float[] grid = new float[perOrigin];
                    for (int pos = 0; pos < perOrigin; pos++) {
                        grid[pos] = values[(originBase + pos) * rootCount + r];
                    }
                    grids.put(outermost.get(r), grid);
                    provided.put(outermost.get(r), Boolean.TRUE);
                }

                final DensityGraph26.CornerProvider provider = new DensityGraph26.CornerProvider() {
                    @Override
                    public boolean provides(DensityGraph26.Node node) {
                        return provided.containsKey(node);
                    }

                    @Override
                    public float value(DensityGraph26.Node node, int x, int y, int z) {
                        final float[] grid = grids.get(node);
                        final int column = (x - origin[0]) / stride * pts
                                + (z - origin[1]) / stride;
                        final int level = Math.floorDiv(y - yStart, 8);
                        final float v0 = grid[column * levels + level];
                        final int inCell = Math.floorMod(y, 8);
                        if (inCell == 0) {
                            return v0;
                        }
                        final float v1 = grid[column * levels + level + 1];
                        final float step = (v1 - v0) * 0.125F;
                        float value = v0;
                        for (int k = 0; k < inCell; k++) {
                            value += step;
                        }
                        return value;
                    }
                };

                final int[] expected = BulkDensityScan.topSolidHeights(
                        density, origin[0], origin[1], pts, stride, minY, maxY);
                final int[] actual = new int[pts * pts];
                java.util.Arrays.fill(actual, Integer.MIN_VALUE);
                int column = 0;
                for (int ix = 0; ix < pts; ix++) {
                    for (int iz = 0; iz < pts; iz++) {
                        final int x = origin[0] + ix * stride;
                        final int z = origin[1] + iz * stride;
                        for (int y = maxY; y >= minY; y--) {
                            if (DensityGraph26.evalWithProvider(
                                    graph.root(), x, y, z, provider) > 0.0F) {
                                actual[column] = y + 1;
                                break;
                            }
                        }
                        column++;
                    }
                }
                for (int i = 0; i < expected.length; i++) {
                    total++;
                    if (expected[i] != actual[i]) {
                        mismatches++;
                        if (mismatches <= 12) {
                            System.out.println("SPLIT-GPU mismatch origin=" + origin[0] + "," + origin[1]
                                    + " column=" + (i / pts) + "," + (i % pts)
                                    + " expected=" + expected[i] + " actual=" + actual[i]);
                        }
                    }
                }
            }
            final long upperEnd = System.nanoTime();
            System.out.printf("SPLIT-GPU heights: %d columns, %d mismatches, upper %.1f ms%n",
                    total, mismatches, (upperEnd - upperStart) / 1e6);
            assertEquals(0, mismatches, "GPU split heights must match BulkDensityScan");
        }
    }

    private static List<DensityGraph26.Node> outermostInterpolations(DensityGraph26 graph) {
        final List<DensityGraph26.Node> interpolations = new ArrayList<>();
        for (DensityGraph26.Node node : graph.nodes()) {
            if (node.kind == DensityGraph26.Kind.INTERPOLATED) {
                interpolations.add(node);
            }
        }
        final List<DensityGraph26.Node> outermost = new ArrayList<>();
        for (DensityGraph26.Node candidate : interpolations) {
            boolean nested = false;
            for (DensityGraph26.Node other : interpolations) {
                if (other != candidate
                        && contains(other.in.get(0), candidate,
                        Collections.newSetFromMap(new IdentityHashMap<>()))) {
                    nested = true;
                    break;
                }
            }
            if (!nested) {
                outermost.add(candidate);
            }
        }
        return outermost;
    }

    private static boolean contains(DensityGraph26.Node root, DensityGraph26.Node target,
                                    Set<DensityGraph26.Node> seen) {
        if (root == target) {
            return true;
        }
        if (!seen.add(root)) {
            return false;
        }
        for (DensityGraph26.Node child : root.in) {
            if (contains(child, target, seen)) {
                return true;
            }
        }
        if (root.kind == DensityGraph26.Kind.SPLINE) {
            return containsSpline(root.spline, target, seen);
        }
        return false;
    }

    private static boolean containsSpline(DensityGraph26.SplineTree tree,
                                          DensityGraph26.Node target,
                                          Set<DensityGraph26.Node> seen) {
        if (tree instanceof DensityGraph26.SplineMultipoint multipoint) {
            if (contains(multipoint.coordinate(), target, seen)) {
                return true;
            }
            for (DensityGraph26.SplineTree value : multipoint.values()) {
                if (containsSpline(value, target, seen)) {
                    return true;
                }
            }
        }
        return false;
    }
}
