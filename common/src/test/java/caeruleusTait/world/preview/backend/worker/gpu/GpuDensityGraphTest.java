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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Compiles 26.3's finalDensity graph to a Vulkan compute shader and compares
 * every corner value with the CPU IR (which is already bit-identical to the
 * compiled bulk sampler).
 */
class GpuDensityGraphTest {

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
    void gpuMatchesCpuIrAtCellCorners() {
        final VulkanGpu gpu = VulkanGpu.createOrNull();
        Assumptions.assumeTrue(gpu != null, "Vulkan unavailable");
        try (gpu) {
            Assumptions.assumeTrue(gpu.supportsFloat64(), "device has no shaderFloat64");
            final RandomState state = RandomState.createForTesting(
                    lookup.lookupOrThrow(Registries.NOISE), SEED, overworld);
            final DensityFunction root = overworld.noiseRouter().finalDensity();
            final DensityGraph26 graph = DensityGraph26.build(state, root);

            final int[][] origins = {{0, 0}, {-32, 16}, {1232, -568}};
            final int[] yBases = {-64, -32, 0, 32, 64, 128, 200, 312};
            final List<int[]> corners = new ArrayList<>();
            for (int[] origin : origins) {
                for (int cellX = 0; cellX < 4; cellX++) {
                    for (int cellZ = 0; cellZ < 4; cellZ++) {
                        final int x0 = origin[0] + cellX * 4;
                        final int z0 = origin[1] + cellZ * 4;
                        for (int y0 : yBases) {
                            for (int ix = 0; ix < 2; ix++) {
                                for (int iy = 0; iy < 2; iy++) {
                                    for (int iz = 0; iz < 2; iz++) {
                                        corners.add(new int[]{
                                                x0 + ix * 4, y0 + iy * 8, z0 + iz * 4});
                                    }
                                }
                            }
                        }
                    }
                }
            }

            final double[] packed = new double[corners.size() * 3];
            for (int i = 0; i < corners.size(); i++) {
                final int[] p = corners.get(i);
                packed[i * 3] = p[0];
                packed[i * 3 + 1] = p[1];
                packed[i * 3 + 2] = p[2];
            }

            final long buildStart = System.nanoTime();
            final GlslGenerator26.Kernel kernel = GlslGenerator26.generate(graph, corners.size());
            final long buildEnd = System.nanoTime();
            System.out.println("GPU graph kernel: nodes=" + kernel.nodeCount()
                    + " layers=" + kernel.layerCount()
                    + " glsl=" + kernel.glsl().length() + " chars"
                    + " build=" + (buildEnd - buildStart) / 1e6 + " ms");

            try {
                Files.createDirectories(Path.of("C:/tmp/wp-gpu"));
                Files.writeString(Path.of("C:/tmp/wp-gpu/kernel.comp"), kernel.glsl());
                Files.write(Path.of("C:/tmp/wp-gpu/layers.bin"), kernel.layerBytes());
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
            System.out.println("GPU graph dump written; dispatching...");
            final float[] values;
            final long gpuStart = System.nanoTime();
            try {
                values = gpu.dispatchF64WithLayers(
                        kernel.glsl(), packed, corners.size(), kernel.layerBytes());
            } catch (Throwable t) {
                System.out.println("GPU dispatch failed: " + t);
                t.printStackTrace(System.out);
                throw t;
            }
            final long gpuEnd = System.nanoTime();
            System.out.printf("GPU graph dispatch: %.3f ms for %d corners%n",
                    (gpuEnd - gpuStart) / 1e6, corners.size());

            int mismatches = 0;
            int maxUlp = 0;
            for (int i = 0; i < corners.size(); i++) {
                final int[] p = corners.get(i);
                final float expected = graph.eval(p[0], p[1], p[2]);
                final float actual = values[i];
                if (Float.floatToRawIntBits(expected) != Float.floatToRawIntBits(actual)) {
                    mismatches++;
                    final int ulp = Math.abs(Float.floatToRawIntBits(expected)
                            - Float.floatToRawIntBits(actual));
                    maxUlp = Math.max(maxUlp, ulp);
                    if (mismatches <= 12) {
                        System.out.println("GPU mismatch at " + p[0] + "," + p[1] + "," + p[2]
                                + " expected=" + expected + " actual=" + actual + " ulp=" + ulp);
                    }
                }
            }
            System.out.println("GPU graph check: " + corners.size() + " corners, " + mismatches
                    + " mismatches, maxUlp=" + maxUlp);
            assertEquals(0, mismatches, "GPU graph must match the CPU IR bit-for-bit");
        }
    }
}
