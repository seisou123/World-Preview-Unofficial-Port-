// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker.gpu;

import net.minecraft.SharedConstants;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.Noises;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.synth.GradientNoise;
import net.minecraft.world.level.levelgen.synth.Noise;
import net.minecraft.world.level.levelgen.synth.NoiseStack;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Checks whether the 26.3 worldgen noise can be reproduced bit-exactly on the
 * GPU (fp64 coordinates + float values).
 *
 * <p>The shader is generated from a real {@link Noise} instance: its
 * {@link NoiseStack} layers, each layer's {@link PerlinNoise} permutation table
 * and offsets, frequency and amplitude are baked as constants. Every float
 * operation is routed through a double round-trip so the GPU cannot contract
 * {@code a*b+c} into an FMA, which would break bit equality with Java.</p>
 *
 * <p>If this passes, the precision blocker for a GPU height scan is gone; if it
 * fails, the mismatch list shows which operation diverges.</p>
 */
class GpuNoiseEquivalenceTest {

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
    void gpuMatchesJavaNoise() {
        final VulkanGpu gpu = VulkanGpu.createOrNull();
        Assumptions.assumeTrue(gpu != null, "Vulkan unavailable");
        try (gpu) {
            Assumptions.assumeTrue(gpu.supportsFloat64(), "device has no shaderFloat64");
            System.out.println("GPU noise check on " + gpu.deviceName());

            final RandomState state = RandomState.createForTesting(
                    lookup.lookupOrThrow(Registries.NOISE), SEED, overworld);
            for (var key : List.of(Noises.TEMPERATURE, Noises.CONTINENTALNESS)) {
                final Noise noise = state.getOrCreateNoise(key);
                final List<Layer> layers = extractLayers(noise);
                final List<double[]> positions = positions();
                final double[] packed = new double[positions.size() * 3];
                for (int i = 0; i < positions.size(); i++) {
                    System.arraycopy(positions.get(i), 0, packed, i * 3, 3);
                }
                final String glsl = buildShader(layers, positions.size());
                final float[] gpuValues = gpu.dispatchF64(glsl, packed, positions.size());

                int mismatches = 0;
                float maxUlpDiff = 0.0F;
                for (int i = 0; i < positions.size(); i++) {
                    double[] p = positions.get(i);
                    final float expected = noise.get(p[0], p[1], p[2]);
                    final float actual = gpuValues[i];
                    if (Float.floatToRawIntBits(expected) != Float.floatToRawIntBits(actual)) {
                        mismatches++;
                        final int ulp = Math.abs(Float.floatToRawIntBits(expected)
                                - Float.floatToRawIntBits(actual));
                        maxUlpDiff = Math.max(maxUlpDiff, ulp);
                        if (mismatches <= 8) {
                            System.out.println("  mismatch at " + p[0] + "," + p[1] + "," + p[2]
                                    + " expected=" + expected + " actual=" + actual
                                    + " ulp=" + ulp);
                        }
                    }
                }
                System.out.println("NOISE " + key.identifier() + ": " + positions.size()
                        + " samples, " + mismatches + " mismatches, maxUlp=" + maxUlpDiff);
                assertEquals(0, mismatches, "GPU noise must be bit-exact for " + key.identifier());
            }
        }
    }

    private static List<Layer> extractLayers(Noise noise) {
        try {
            if (!(noise instanceof NoiseStack)) {
                throw new IllegalStateException("unexpected noise type " + noise.getClass());
            }
            Field layersField = NoiseStack.class.getDeclaredField("layers");
            layersField.setAccessible(true);
            Object[] rawLayers = (Object[]) layersField.get(noise);
            List<Layer> result = new ArrayList<>(rawLayers.length);
            for (Object raw : rawLayers) {
                Class<?> type = raw.getClass();
                Field noiseField = type.getDeclaredField("noise");
                Field frequencyField = type.getDeclaredField("frequency");
                Field amplitudeField = type.getDeclaredField("amplitude");
                noiseField.setAccessible(true);
                frequencyField.setAccessible(true);
                amplitudeField.setAccessible(true);
                Noise inner = (Noise) noiseField.get(raw);
                if (inner.getClass() != PerlinNoise.class) {
                    throw new IllegalStateException("unexpected layer noise " + inner.getClass());
                }
                result.add(new Layer(
                        (PerlinNoise) inner,
                        frequencyField.getDouble(raw),
                        amplitudeField.getFloat(raw)));
            }
            return result;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("cannot read noise layers", e);
        }
    }

    private static List<double[]> positions() {
        SplittableRandom random = new SplittableRandom(SEED);
        List<double[]> result = new ArrayList<>(4100);
        for (int i = 0; i < 4096; i++) {
            result.add(new double[]{
                    (random.nextDouble() * 2.0 - 1.0) * 20_000_000.0,
                    (random.nextDouble() * 2.0 - 1.0) * 2000.0,
                    (random.nextDouble() * 2.0 - 1.0) * 20_000_000.0
            });
        }
        // Wrap boundaries and exact cell corners.
        double half = Math.nextDown(16_777_216.0);
        double[] edges = {half, -half, Math.nextDown(half), Math.nextUp(-half), 0.0, 1.0, -1.0, 33554432.0};
        for (double x : edges) {
            result.add(new double[]{x, 0.5, -x});
            result.add(new double[]{-x, -0.5, x});
        }
        return result;
    }

    private static String buildShader(List<Layer> layers, int count) {
        StringBuilder s = new StringBuilder(16_384);
        s.append("#version 450\n");
        s.append("layout(local_size_x = 64) in;\n");
        s.append("layout(std430, binding = 0) buffer In { double pos[]; } inBuf;\n");
        s.append("layout(std430, binding = 1) buffer Out { float vals[]; } outBuf;\n");
        s.append("const ivec3 GRAD[16] = ivec3[16](\n");
        s.append("  ivec3(1,1,0), ivec3(-1,1,0), ivec3(1,-1,0), ivec3(-1,-1,0),\n");
        s.append("  ivec3(1,0,1), ivec3(-1,0,1), ivec3(1,0,-1), ivec3(-1,0,-1),\n");
        s.append("  ivec3(0,1,1), ivec3(0,-1,1), ivec3(0,1,-1), ivec3(0,-1,-1),\n");
        s.append("  ivec3(1,1,0), ivec3(0,-1,1), ivec3(-1,1,0), ivec3(0,-1,-1)\n");
        s.append(");\n");
        s.append("float fmul(float a, float b) { return float(double(a) * double(b)); }\n");
        s.append("float fadd(float a, float b) { return float(double(a) + double(b)); }\n");
        s.append("float fsub(float a, float b) { return float(double(a) - double(b)); }\n");
        s.append("float gradDot(uint hash, float x, float y, float z) {\n");
        s.append("  ivec3 g = GRAD[int(hash & 15u)];\n");
        s.append("  return fadd(fadd(fmul(float(g.x), x), fmul(float(g.y), y)), fmul(float(g.z), z));\n");
        s.append("}\n");
        s.append("float smoothstepf(float x) {\n");
        s.append("  return fmul(fmul(fmul(x, x), x), fadd(fmul(x, fadd(fmul(x, 6.0), -15.0)), 10.0));\n");
        s.append("}\n");
        s.append("float lerpf(float a, float b, float c) { return fadd(b, fmul(a, fsub(c, b))); }\n");
        s.append("float lerp2(float a1, float a2, float x00, float x10, float x01, float x11) {\n");
        s.append("  return lerpf(a2, lerpf(a1, x00, x10), lerpf(a1, x01, x11));\n");
        s.append("}\n");
        s.append("float lerp3(float a1, float a2, float a3,\n");
        s.append("    float x000, float x100, float x010, float x110,\n");
        s.append("    float x001, float x101, float x011, float x111) {\n");
        s.append("  return lerpf(a3, lerp2(a1, a2, x000, x100, x010, x110), lerp2(a1, a2, x001, x101, x011, x111));\n");
        s.append("}\n");
        s.append("double wrap(double x) {\n");
        s.append("  double h = ").append(dbl(Math.nextDown(16_777_216.0))).append(";\n");
        s.append("  if (x >= -h && x < h) return x;\n");
        s.append("  return x - floor(x / 33554432.0 + 0.5) * 33554432.0;\n");
        s.append("}\n");

        for (int i = 0; i < layers.size(); i++) {
            Layer layer = layers.get(i);
            byte[] perms = perms(layer.noise());
            s.append("const uint P").append(i).append("[256] = uint[256](\n");
            for (int j = 0; j < 256; j++) {
                if (j % 16 == 0) {
                    s.append("  ");
                }
                s.append(perms[j] & 0xFF).append('u');
                if (j != 255) {
                    s.append(j % 16 == 15 ? ",\n" : ", ");
                }
            }
            s.append("\n);\n");
            s.append("float perlin").append(i).append("(double px, double py, double pz) {\n");
            s.append("  double x = wrap(px) + ").append(dbl(layer.offsetX())).append(";\n");
            s.append("  double y = wrap(py) + ").append(dbl(layer.offsetY())).append(";\n");
            s.append("  double z = wrap(pz) + ").append(dbl(layer.offsetZ())).append(";\n");
            s.append("  int fx = int(floor(x));\n");
            s.append("  int fy = int(floor(y));\n");
            s.append("  int fz = int(floor(z));\n");
            s.append("  float rx = float(x - double(fx));\n");
            s.append("  float ry = float(y - double(fy));\n");
            s.append("  float rz = float(z - double(fz));\n");
            s.append("  uint x0 = P").append(i).append("[uint(fx) & 255u];\n");
            s.append("  uint x1 = P").append(i).append("[uint(fx + 1) & 255u];\n");
            s.append("  uint xy00 = P").append(i).append("[(x0 + uint(fy)) & 255u];\n");
            s.append("  uint xy01 = P").append(i).append("[(x0 + uint(fy + 1)) & 255u];\n");
            s.append("  uint xy10 = P").append(i).append("[(x1 + uint(fy)) & 255u];\n");
            s.append("  uint xy11 = P").append(i).append("[(x1 + uint(fy + 1)) & 255u];\n");
            s.append("  float d000 = gradDot(P").append(i).append("[(xy00 + uint(fz)) & 255u], rx, ry, rz);\n");
            s.append("  float d100 = gradDot(P").append(i).append("[(xy10 + uint(fz)) & 255u], fsub(rx, 1.0), ry, rz);\n");
            s.append("  float d010 = gradDot(P").append(i).append("[(xy01 + uint(fz)) & 255u], rx, fsub(ry, 1.0), rz);\n");
            s.append("  float d110 = gradDot(P").append(i).append("[(xy11 + uint(fz)) & 255u], fsub(rx, 1.0), fsub(ry, 1.0), rz);\n");
            s.append("  float d001 = gradDot(P").append(i).append("[(xy00 + uint(fz + 1)) & 255u], rx, ry, fsub(rz, 1.0));\n");
            s.append("  float d101 = gradDot(P").append(i).append("[(xy10 + uint(fz + 1)) & 255u], fsub(rx, 1.0), ry, fsub(rz, 1.0));\n");
            s.append("  float d011 = gradDot(P").append(i).append("[(xy01 + uint(fz + 1)) & 255u], rx, fsub(ry, 1.0), fsub(rz, 1.0));\n");
            s.append("  float d111 = gradDot(P").append(i).append("[(xy11 + uint(fz + 1)) & 255u], fsub(rx, 1.0), fsub(ry, 1.0), fsub(rz, 1.0));\n");
            s.append("  return lerp3(smoothstepf(rx), smoothstepf(ry), smoothstepf(rz),\n");
            s.append("      d000, d100, d010, d110, d001, d101, d011, d111);\n");
            s.append("}\n");
        }

        s.append("float noiseGet(double x, double y, double z) {\n");
        s.append("  float value = 0.0;\n");
        for (int i = 0; i < layers.size(); i++) {
            Layer layer = layers.get(i);
            s.append("  value = fadd(value, fmul(").append(flt(layer.amplitude()))
                    .append(", perlin").append(i).append("(x * ").append(dbl(layer.frequency()))
                    .append(", y * ").append(dbl(layer.frequency()))
                    .append(", z * ").append(dbl(layer.frequency())).append(")));\n");
        }
        s.append("  return value;\n");
        s.append("}\n");
        s.append("void main() {\n");
        s.append("  uint i = gl_GlobalInvocationID.x;\n");
        s.append("  if (i >= ").append(count).append("u) return;\n");
        s.append("  outBuf.vals[i] = noiseGet(inBuf.pos[i * 3u], inBuf.pos[i * 3u + 1u], inBuf.pos[i * 3u + 2u]);\n");
        s.append("}\n");
        return s.toString();
    }

    private static byte[] perms(PerlinNoise noise) {
        try {
            Field field = GradientNoise.class.getDeclaredField("perms");
            field.setAccessible(true);
            return (byte[]) field.get(noise);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("cannot read permutation table", e);
        }
    }

    /** Round-trip exact double literal; the {@code lf} suffix forces double precision. */
    private static String dbl(double value) {
        return Double.toString(value) + "lf";
    }

    /** Round-trip exact float literal. */
    private static String flt(float value) {
        return "uintBitsToFloat(0x" + Integer.toHexString(Float.floatToRawIntBits(value)) + "u)";
    }

    private record Layer(PerlinNoise noise, double frequency, float amplitude, double offsetX,
                         double offsetY, double offsetZ) {
        Layer(PerlinNoise noise, double frequency, float amplitude) {
            this(noise, frequency, amplitude, offset(noise, "offsetX"),
                    offset(noise, "offsetY"), offset(noise, "offsetZ"));
        }

        private static double offset(PerlinNoise noise, String name) {
            try {
                Field field = GradientNoise.class.getDeclaredField(name);
                field.setAccessible(true);
                return field.getDouble(noise);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("cannot read " + name, e);
            }
        }
    }
}
