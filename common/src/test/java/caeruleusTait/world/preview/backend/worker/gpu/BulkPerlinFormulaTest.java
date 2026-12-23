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
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * CPU transcription of the GLSL bulk-Perlin function, compared layer by layer
 * with vanilla's {@code SmearedPerlinNoise.addToVolume}. This isolates a
 * 1-ULP difference seen in the BlendedNoise min/max stacks from GPU behavior.
 */
class BulkPerlinFormulaTest {

    private static final long SEED = 10292992L;
    private static final double HALF_ROUND_OFF = Math.nextDown(16_777_216.0);
    private static final int[][] GRADIENT = {
            {1, 1, 0}, {-1, 1, 0}, {1, -1, 0}, {-1, -1, 0},
            {1, 0, 1}, {-1, 0, 1}, {1, 0, -1}, {-1, 0, -1},
            {0, 1, 1}, {0, -1, 1}, {0, 1, -1}, {0, -1, -1},
            {1, 1, 0}, {0, -1, 1}, {-1, 1, 0}, {0, -1, -1}
    };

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
    void formulaMatchesVanillaPerLayer() {
        final RandomState state = RandomState.createForTesting(
                lookup.lookupOrThrow(Registries.NOISE), SEED, overworld);
        final DensityFunction root = overworld.noiseRouter().finalDensity();
        final DensityGraph26 graph = DensityGraph26.build(state, root);
        final GlslGenerator26.Kernel kernel = GlslGenerator26.generateTrace(graph);
        DensityGraph26.Node blend = null;
        for (DensityGraph26.Node node : kernel.nodes()) {
            if (node.kind == DensityGraph26.Kind.BLENDED_NOISE) {
                blend = node;
                break;
            }
        }
        if (blend == null) {
            Assumptions.abort("no BlendedNoise node");
        }

        final int x = 12;
        final int y = 40;
        final int z = 8;
        final double xzScale = blend.bXz;
        final double yScale = blend.bY;
        final List<GlslGenerator26.LayerData> layers =
                GlslGenerator26.extractLayers(blend.minNoise);
        System.out.println("FORMULA min stack layers=" + layers.size()
                + " xz=" + xzScale + " y=" + yScale);

        float sumVanilla = 0.0F;
        float sumEmu = 0.0F;
        int mismatches = 0;
        for (int i = 0; i < layers.size(); i++) {
            GlslGenerator26.LayerData layer = layers.get(i);
            float vanilla = vanillaLayer(layer, xzScale, yScale, x, y, z);
            float emu = emulatedLayer(layer, xzScale, yScale, x, y, z);
            sumVanilla += vanilla;
            sumEmu += emu;
            if (Float.floatToRawIntBits(vanilla) != Float.floatToRawIntBits(emu)) {
                mismatches++;
                if (mismatches <= 12) {
                    System.out.println("FORMULA layer " + i + " smeared=" + layer.smeared()
                            + " vanilla=" + vanilla + " emu=" + emu
                            + " ulp=" + Math.abs(Float.floatToRawIntBits(vanilla)
                            - Float.floatToRawIntBits(emu)));
                }
            }
        }
        float stack = DensityGraph26.bulkNoise(blend.minNoise, xzScale, yScale, 1.0F, x, y, z);
        System.out.println("FORMULA layers: " + mismatches + "/" + layers.size()
                + " differ; sumVanilla=" + sumVanilla + " sumEmu=" + sumEmu
                + " stack=" + stack);
    }

    private static float vanillaLayer(GlslGenerator26.LayerData layer, double xzScale, double yScale,
                                      int x, int y, int z) {
        DensityVolume volume = new DensityVolume(1, 1, 1, x, y, z, 1, 1, 1);
        try (ScopedDensityBuffer buffer = SamplerContext.EMPTY_UNCACHED.acquireBuffer(volume)) {
            buffer.fill(0.0F);
            layer.noise().addToVolume(buffer, volume,
                    xzScale * layer.frequency(), yScale * layer.frequency(), layer.amplitude());
            return buffer.get(0);
        }
    }

    private static float emulatedLayer(GlslGenerator26.LayerData layer, double xzScale, double yScale,
                                       int bx, int by, int bz) {
        final double sx = xzScale * layer.frequency();
        final double sy = yScale * layer.frequency();
        final double z = wrap(bz * sx) + layer.oz();
        final int fz = Mth.floor(z);
        final float rz = (float) (z - fz);
        final float az = Mth.smoothstep(rz);
        final double x = wrap(bx * sx) + layer.ox();
        final int fx = Mth.floor(x);
        final float rx = (float) (x - fx);
        final float ax = Mth.smoothstep(rx);
        final double originalY = by * sy;
        final double dy = wrap(originalY) + layer.oy();
        final int fy = Mth.floor(dy);
        final double relativeY = dy - fy;
        final float ry = (float) relativeY;
        final float ay = Mth.smoothstep(ry);
        float fudged = ry;
        if (layer.smeared()) {
            fudged = (float) (relativeY - fudgeY(originalY, relativeY, layer.fudgeScale()));
        }

        final int x0 = perm(layer, fx);
        final int x1 = perm(layer, fx + 1);
        final int xy00 = perm(layer, x0 + fy);
        final int xy01 = perm(layer, x0 + fy + 1);
        final int xy10 = perm(layer, x1 + fy);
        final int xy11 = perm(layer, x1 + fy + 1);
        final int[] g000 = GRADIENT[perm(layer, xy00 + fz) & 15];
        final int[] g100 = GRADIENT[perm(layer, xy10 + fz) & 15];
        final int[] g010 = GRADIENT[perm(layer, xy01 + fz) & 15];
        final int[] g110 = GRADIENT[perm(layer, xy11 + fz) & 15];
        final int[] g001 = GRADIENT[perm(layer, xy00 + fz + 1) & 15];
        final int[] g101 = GRADIENT[perm(layer, xy10 + fz + 1) & 15];
        final int[] g011 = GRADIENT[perm(layer, xy01 + fz + 1) & 15];
        final int[] g111 = GRADIENT[perm(layer, xy11 + fz + 1) & 15];

        final float rx1 = rx - 1.0F;
        final float rz1 = rz - 1.0F;
        final float d000 = dotXz(g000, rx, rz);
        final float d100 = dotXz(g100, rx1, rz);
        final float d010 = dotXz(g010, rx, rz);
        final float d110 = dotXz(g110, rx1, rz);
        final float d001 = dotXz(g001, rx, rz1);
        final float d101 = dotXz(g101, rx1, rz1);
        final float d011 = dotXz(g011, rx, rz1);
        final float d111 = dotXz(g111, rx1, rz1);
        final float y0 = g000[1] * fudged;
        final float y1 = g100[1] * fudged;
        final float y2 = g010[1] * (fudged - 1.0F);
        final float y3 = g110[1] * (fudged - 1.0F);
        final float y4 = g001[1] * fudged;
        final float y5 = g101[1] * fudged;
        final float y6 = g011[1] * (fudged - 1.0F);
        final float y7 = g111[1] * (fudged - 1.0F);

        return layer.amplitude() * Mth.lerp3(ax, ay, az,
                d000 + y0, d100 + y1, d010 + y2, d110 + y3,
                d001 + y4, d101 + y5, d011 + y6, d111 + y7);
    }

    private static int perm(GlslGenerator26.LayerData layer, int value) {
        return layer.perms()[value & 0xFF];
    }

    private static float dotXz(int[] gradient, float x, float z) {
        return gradient[0] * x + gradient[2] * z;
    }

    private static double wrap(double x) {
        return x >= -HALF_ROUND_OFF && x < HALF_ROUND_OFF
                ? x
                : x - Math.floor(x / 33_554_432.0 + 0.5) * 33_554_432.0;
    }

    private static double fudgeY(double originalY, double relativeY, double fudgeScale) {
        final double fudgeLimit = originalY >= 0.0 && originalY < relativeY
                ? originalY : relativeY;
        return Mth.floor(fudgeLimit / fudgeScale + 1.0E-7F) * fudgeScale;
    }
}
