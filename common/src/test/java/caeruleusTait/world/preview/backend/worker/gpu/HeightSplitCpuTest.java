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
 * Validates the interpolation split on the CPU before moving it to the GPU.
 *
 * <p>The outer density is a nonlinear function of one or more interpolated
 * values (e.g. {@code squeeze(interpolated(...))}). Linearly interpolating the
 * final density between cell corners is therefore wrong: only the
 * <b>interpolation input</b> may be filled linearly, after which the remaining
 * graph is evaluated per block.</p>
 *
 * <p>This test builds corner grids for the outermost {@code InterpolatedFunction}
 * nodes with the CPU IR, evaluates the upper graph per block with a corner
 * provider, and compares the heights with {@link BulkDensityScan}.</p>
 */
class HeightSplitCpuTest {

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
    void splitHeightsMatchBulkScan() {
        final RandomState state = RandomState.create(
                lookup.lookupOrThrow(Registries.NOISE), SEED, overworld);
        final DensityFunction root = overworld.noiseRouter().finalDensity();
        final DensityGraph26 graph = DensityGraph26.build(state, root);
        final DensitySamplerSet samplers = state.samplersWithContext(
                SamplerContext.builder().enableCaches().build());
        final var density = samplers.get(root);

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
        System.out.println("SPLIT interpolations=" + interpolations.size()
                + " outermost=" + outermost.size()
                + " nodes=" + graph.nodes().size());

        final int minY = overworld.noiseSettings().minY();
        final int maxY = minY + overworld.noiseSettings().height() - 1;
        final int yStart = Math.floorDiv(minY, 8) * 8;
        final int levels = Math.floorDiv(maxY + 7, 8) - Math.floorDiv(yStart, 8) + 1;
        final int pts = 4;
        final int stride = 4;
        final int[][] origins = {{0, 0}, {-32, 16}, {1232, -568}};

        int total = 0;
        int mismatches = 0;
        long upperEvaluations = 0;
        final long start = System.nanoTime();
        for (int[] origin : origins) {
            final Map<DensityGraph26.Node, float[]> grids = new IdentityHashMap<>();
            final Map<DensityGraph26.Node, Boolean> provided = new IdentityHashMap<>();
            for (DensityGraph26.Node interpolation : outermost) {
                final float[] grid = new float[pts * pts * levels];
                final DensityGraph26.Node filler = interpolation.in.get(0);
                int index = 0;
                for (int ix = 0; ix < pts; ix++) {
                    for (int iz = 0; iz < pts; iz++) {
                        final int x = origin[0] + ix * stride;
                        final int z = origin[1] + iz * stride;
                        for (int level = 0; level < levels; level++) {
                            grid[index++] = DensityGraph26.evalNode(
                                    filler, x, yStart + level * 8, z);
                        }
                    }
                }
                grids.put(interpolation, grid);
                provided.put(interpolation, Boolean.TRUE);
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
                        upperEvaluations++;
                        if (DensityGraph26.evalWithProvider(graph.root(), x, y, z, provider) > 0.0F) {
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
                        System.out.println("SPLIT mismatch origin=" + origin[0] + "," + origin[1]
                                + " column=" + (i / pts) + "," + (i % pts)
                                + " expected=" + expected[i] + " actual=" + actual[i]);
                    }
                }
            }
        }
        final long end = System.nanoTime();
        System.out.printf("SPLIT heights: %d columns, %d mismatches, %d upper evals, %.1f ms%n",
                total, mismatches, upperEvaluations, (end - start) / 1e6);
        assertEquals(0, mismatches, "split evaluation must match BulkDensityScan");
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
