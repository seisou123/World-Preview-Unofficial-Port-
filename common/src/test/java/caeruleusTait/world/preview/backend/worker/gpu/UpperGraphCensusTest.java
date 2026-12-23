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

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Counts the node kinds of the "upper" graph (everything reachable from the
 * root without entering an InterpolatedFunction filler) and times the CPU
 * per-block evaluation. This decides whether the upper part can stay on the
 * CPU or needs another GPU pass.
 */
class UpperGraphCensusTest {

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
    void censusAndTiming() {
        final RandomState state = RandomState.createForTesting(
                lookup.lookupOrThrow(Registries.NOISE), SEED, overworld);
        final DensityFunction root = overworld.noiseRouter().finalDensity();
        final DensityGraph26 graph = DensityGraph26.build(state, root);

        final Map<String, Integer> counts = new TreeMap<>();
        final Map<DensityGraph26.Node, Boolean> visited = new IdentityHashMap<>();
        walkUpper(graph.root(), counts, visited);
        System.out.println("UPPER nodes=" + visited.size());
        counts.forEach((name, count) -> System.out.println("UPPER " + count + " " + name));

        final DensityGraph26.CornerProvider provider = new DensityGraph26.CornerProvider() {
            @Override
            public boolean provides(DensityGraph26.Node node) {
                return true;
            }

            @Override
            public float value(DensityGraph26.Node node, int x, int y, int z) {
                return 0.0F;
            }
        };
        final int x = 1232;
        final int z = -568;
        // Warm up.
        for (int y = 40; y < 80; y++) {
            DensityGraph26.evalWithProvider(graph.root(), x, y, z, provider);
        }
        final int repeats = 100_000;
        final long start = System.nanoTime();
        float sink = 0.0F;
        for (int i = 0; i < repeats; i++) {
            sink += DensityGraph26.evalWithProvider(graph.root(), x, 40 + (i & 63), z, provider);
        }
        final long end = System.nanoTime();
        System.out.printf("UPPER eval: %.3f us/block (sink=%s)%n",
                (end - start) / 1e3 / repeats, sink);
    }

    private static void walkUpper(DensityGraph26.Node node,
                                  Map<String, Integer> counts,
                                  Map<DensityGraph26.Node, Boolean> visited) {
        if (visited.put(node, Boolean.TRUE) != null) {
            return;
        }
        counts.merge(node.kind.name(), 1, Integer::sum);
        if (node.kind == DensityGraph26.Kind.INTERPOLATED) {
            return;
        }
        for (DensityGraph26.Node child : node.in) {
            walkUpper(child, counts, visited);
        }
        if (node.kind == DensityGraph26.Kind.SPLINE) {
            walkSpline(node.spline, counts, visited);
        }
    }

    private static void walkSpline(DensityGraph26.SplineTree tree,
                                   Map<String, Integer> counts,
                                   Map<DensityGraph26.Node, Boolean> visited) {
        if (tree instanceof DensityGraph26.SplineMultipoint multipoint) {
            walkUpper(multipoint.coordinate(), counts, visited);
            for (DensityGraph26.SplineTree value : multipoint.values()) {
                walkSpline(value, counts, visited);
            }
        }
    }
}
