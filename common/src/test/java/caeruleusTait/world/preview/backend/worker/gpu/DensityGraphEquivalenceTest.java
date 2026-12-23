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
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Verifies the 26.3 explicit density graph against the real compiled sampler.
 *
 * <p>The reference is {@code sampleVolume} on an aligned 2x2x2 cell volume, i.e.
 * exactly what {@code BulkDensityScan} asks the sampler for. That path evaluates
 * the filler at the eight cell corners with the bulk noise arithmetic
 * ({@code Noise.addToVolume}), which is what {@link DensityGraph26} reproduces.
 * The check is bitwise.</p>
 */
class DensityGraphEquivalenceTest {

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
    void irMatchesBulkCornerValues() {
        final RandomState state = RandomState.createForTesting(
                lookup.lookupOrThrow(Registries.NOISE), SEED, overworld);
        final DensityFunction root = overworld.noiseRouter().finalDensity();
        final DensityGraph26 graph = DensityGraph26.build(state, root);
        final DensitySampler sampler = state.getSampler(root);
        final SamplerContext context = SamplerContext.EMPTY_UNCACHED;

        final int[][] origins = {{0, 0}, {-32, 16}, {1232, -568}};
        final int[] yBases = {-64, -32, 0, 32, 64, 128, 200, 312};
        int corners = 0;
        int mismatches = 0;
        int maxUlp = 0;

        for (int[] origin : origins) {
            for (int cellX = 0; cellX < 4; cellX++) {
                for (int cellZ = 0; cellZ < 4; cellZ++) {
                    final int x0 = origin[0] + cellX * 4;
                    final int z0 = origin[1] + cellZ * 4;
                    for (int y0 : yBases) {
                        final DensityVolume volume = new DensityVolume(2, 2, 2, x0, y0, z0, 4, 8, 4);
                        try (ScopedDensityBuffer buffer = context.acquireBuffer(volume)) {
                            sampler.sampleVolume(context, buffer, volume);
                            for (int ix = 0; ix < 2; ix++) {
                                for (int iy = 0; iy < 2; iy++) {
                                    for (int iz = 0; iz < 2; iz++) {
                                        final int x = x0 + ix * 4;
                                        final int y = y0 + iy * 8;
                                        final int z = z0 + iz * 4;
                                        final float expected = buffer.get(volume.indexUnchecked(ix, iy, iz));
                                        final float actual = graph.eval(x, y, z);
                                        corners++;
                                        if (Float.floatToRawIntBits(expected)
                                                != Float.floatToRawIntBits(actual)) {
                                            mismatches++;
                                            int ulp = Math.abs(Float.floatToRawIntBits(expected)
                                                    - Float.floatToRawIntBits(actual));
                                            maxUlp = Math.max(maxUlp, ulp);
                                            if (mismatches <= 12) {
                                                System.out.println("IR mismatch at " + x + "," + y + "," + z
                                                        + " expected=" + expected + " actual=" + actual
                                                        + " ulp=" + ulp);
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        System.out.println("IR corner check: " + corners + " corners, " + mismatches
                + " mismatches, maxUlp=" + maxUlp);
        assertEquals(0, mismatches, "explicit IR must match the compiled bulk sampler bit-for-bit");
    }
}
