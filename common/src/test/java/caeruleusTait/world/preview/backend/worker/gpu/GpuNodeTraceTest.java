// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker.gpu;

import net.minecraft.SharedConstants;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * Per-node comparison for a corner where the GPU graph is a few ULP off.
 * Writes every node value from one shader invocation and compares it with the
 * CPU IR, so the first divergent node identifies the offending operation.
 */
class GpuNodeTraceTest {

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
    void traceFirstDivergentNode() {
        final VulkanGpu gpu = VulkanGpu.createOrNull();
        Assumptions.assumeTrue(gpu != null, "Vulkan unavailable");
        try (gpu) {
            Assumptions.assumeTrue(gpu.supportsFloat64(), "device has no shaderFloat64");
            final RandomState state = RandomState.createForTesting(
                    lookup.lookupOrThrow(Registries.NOISE), SEED, overworld);
            final DensityFunction root = overworld.noiseRouter().finalDensity();
            final DensityGraph26 graph = DensityGraph26.build(state, root);
            final GlslGenerator26.Kernel kernel = GlslGenerator26.generateTrace(graph);
            System.out.println("TRACE kernel nodes=" + kernel.nodeCount()
                    + " layers=" + kernel.layerCount());

            final int[][] positions = {{12, 40, 8}, {12, 64, 0}};
            for (int[] p : positions) {
                final int extra = 4;
                final float[] gpuValues = gpu.dispatchF64WithLayers(
                        kernel.glsl(), new double[]{p[0], p[1], p[2]},
                        kernel.nodeCount() + extra, kernel.layerBytes());
                List<DensityGraph26.Node> nodes = kernel.nodes();
                int mismatches = 0;
                for (int i = 0; i < nodes.size(); i++) {
                    DensityGraph26.Node node = nodes.get(i);
                    float expected = DensityGraph26.evalNode(node, p[0], p[1], p[2]);
                    float actual = gpuValues[i];
                    if (Float.floatToRawIntBits(expected) != Float.floatToRawIntBits(actual)) {
                        mismatches++;
                        if (mismatches <= 15) {
                            System.out.println("TRACE mismatch at " + p[0] + "," + p[1] + "," + p[2]
                                    + " node=" + i + " kind=" + node.kind
                                    + " cpu=" + expected + " gpu=" + actual
                                    + " ulp=" + Math.abs(Float.floatToRawIntBits(expected)
                                    - Float.floatToRawIntBits(actual)));
                        }
                    }
                }
                DensityGraph26.Node blend = null;
                for (DensityGraph26.Node node : nodes) {
                    if (node.kind == DensityGraph26.Kind.BLENDED_NOISE) {
                        blend = node;
                        break;
                    }
                }
                if (blend != null) {
                    float min = DensityGraph26.bulkNoise(blend.minNoise, blend.bXz, blend.bY,
                            1.0F, p[0], p[1], p[2]);
                    float max = DensityGraph26.bulkNoise(blend.maxNoise, blend.bXz, blend.bY,
                            1.0F, p[0], p[1], p[2]);
                    float main = DensityGraph26.bulkNoise(blend.mainNoise, blend.bXzMain, blend.bYMain,
                            1.0F, p[0], p[1], p[2]);
                    float alpha = Math.clamp(main + 0.5F, 0.0F, 1.0F);
                    int base = nodes.size();
                    System.out.println("TRACE blend cpu min=" + min + " max=" + max
                            + " main=" + main + " alpha=" + alpha);
                    System.out.println("TRACE blend gpu min=" + gpuValues[base]
                            + " max=" + gpuValues[base + 1] + " main=" + gpuValues[base + 2]
                            + " alpha=" + gpuValues[base + 3] + " node=" + gpuValues[nodes.indexOf(blend)]);
                }
                System.out.println("TRACE position " + p[0] + "," + p[1] + "," + p[2]
                        + ": " + mismatches + "/" + nodes.size() + " nodes differ");
            }
        }
    }
}
