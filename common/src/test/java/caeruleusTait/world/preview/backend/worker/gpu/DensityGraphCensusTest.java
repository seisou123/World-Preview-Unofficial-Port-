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

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Prints the class/op census of 26.3's overworld {@code finalDensity} graph.
 * Mirrors the coverage tables the plan layer used for 26.2/1.21.11/26.1.2 and
 * tells the GPU IR which node types have to be translated.
 */
class DensityGraphCensusTest {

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
    void printFinalDensityCensus() {
        RandomState state = RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), SEED, overworld);
        DensityFunction root = overworld.noiseRouter().finalDensity();
        Map<String, Integer> counts = new TreeMap<>();
        List<DensityFunction> nodes = new ArrayList<>();
        walk(root, Collections.newSetFromMap(new IdentityHashMap<>()), counts, nodes);

        System.out.println("CENSUS root=" + root.getClass().getSimpleName()
                + " nodes=" + nodes.size() + " distinct=" + counts.size());
        counts.forEach((name, count) -> System.out.println("CENSUS " + count + " " + name));
        for (DensityFunction node : nodes) {
            String name = node.getClass().getSimpleName();
            switch (name) {
                case "UpscaleFunction" -> System.out.println("CENSUS upscale axes="
                        + accessor(node, "x") + "/" + accessor(node, "y") + "/" + accessor(node, "z"));
                case "UnaryFunction", "RoundFunction", "BinaryFunction" -> System.out.println(
                        "CENSUS " + name + " type=" + accessor(node, "type"));
                case "SplineFunction" -> System.out.println("CENSUS spline=" + accessor(node, "spline"));
                case "NoiseFunction" -> System.out.println("CENSUS noise xz="
                        + accessor(node, "xzScale") + " y=" + accessor(node, "yScale"));
                case "BlendDensityFunction" -> System.out.println("CENSUS blend-density");
                default -> {
                }
            }
        }
        System.out.println("CENSUS router final=" + root);
    }

    private static void walk(DensityFunction function, Set<DensityFunction> seen,
                             Map<String, Integer> counts, List<DensityFunction> nodes) {
        if (!seen.add(function)) {
            return;
        }
        nodes.add(function);
        counts.merge(function.getClass().getSimpleName(), 1, Integer::sum);
        function.rewriteChildren(child -> {
            walk(child, seen, counts, nodes);
            return child;
        });
    }

    private static Object accessor(Object target, String name) {
        try {
            Method method = target.getClass().getDeclaredMethod(name);
            method.setAccessible(true);
            Object value = method.invoke(target);
            return value instanceof DensityFunction ? value.getClass().getSimpleName() : value;
        } catch (ReflectiveOperationException e) {
            return "?" + name;
        }
    }
}
