// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker.gpu;

import net.minecraft.SharedConstants;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/** Exercises the actual production helpers, not a second arithmetic implementation. */
class ClimateExactnessTest {
    private static String shader(int count, String body) {
        return "#version 450\nlayout(local_size_x = 64) in;\n"
                + "layout(std430, binding = 0) buffer In { double pos[]; } inBuf;\n"
                + "layout(std430, binding = 1) buffer Out { uint vals[]; } outBuf;\n"
                + "bool climateUncertain = false;\n" + GlslGenerator26.exactFloatHelpers()
                + "void main() { uint i = gl_GlobalInvocationID.x; if (i >= " + count + "u) return;\n"
                + body + "\n}\n";
    }

    @Test
    void normalDomainOperationsAndSignedZeroMatchJavaRawBits() {
        final int count = 16_384;
        double[] packed = new double[count * 2];
        float[] a = new float[count], b = new float[count];
        Random random = new Random(20261213L);
        for (int i = 0; i < count; i++) {
            a[i] = Math.scalb((random.nextFloat() - 0.5f) * 2, random.nextInt(33) - 16);
            b[i] = Math.scalb((random.nextFloat() - 0.5f) * 2, random.nextInt(33) - 16);
            if (b[i] == 0) b[i] = 1;
        }
        float[] zeros = {0.0f, -0.0f};
        int z = 0;
        for (float zero : zeros) for (float denominator : new float[]{1, -1, 2, -2}) {
            a[z] = zero; b[z++] = denominator;
        }
        for (int i = 0; i < count; i++) {
            packed[i * 2] = Float.floatToRawIntBits(a[i]) & 0xffffffffL;
            packed[i * 2 + 1] = Float.floatToRawIntBits(b[i]) & 0xffffffffL;
        }
        String src = shader(count, """
                float a = uintBitsToFloat(uint(inBuf.pos[i * 2u]));
                float b = uintBitsToFloat(uint(inBuf.pos[i * 2u + 1u]));
                climateUncertain = false;
                outBuf.vals[i * 5u] = floatBitsToUint(fadd(a, b));
                outBuf.vals[i * 5u + 1u] = floatBitsToUint(fsub(a, b));
                outBuf.vals[i * 5u + 2u] = floatBitsToUint(fmul(a, b));
                outBuf.vals[i * 5u + 3u] = floatBitsToUint(fdiv(a, b));
                outBuf.vals[i * 5u + 4u] = climateUncertain ? 1u : 0u;
                """);
        try (var gpu = VulkanGpu.createOrNull()) {
            Assumptions.assumeTrue(gpu != null && gpu.supportsFloat64(), "Vulkan fp64 unavailable");
            int[] output = gpu.dispatchIntGridWithLayers(src, packed, count, count * 5, new byte[1080], () -> false);
            for (int i = 0; i < count; i++) {
                float[] expected = {a[i] + b[i], a[i] - b[i], a[i] * b[i], a[i] / b[i]};
                for (int op = 0; op < 4; op++) {
                    assertEquals(Float.floatToRawIntBits(expected[op]), output[i * 5 + op],
                            "op " + op + " pair " + i + " a=" + a[i] + " b=" + b[i]);
                }
                assertEquals(0, output[i * 5 + 4], "finite normal/zero arithmetic should stay on GPU");
            }
        }
    }

    @Test
    void exceptionalIntermediatesRemainMarkedAfterReturningToFinite() {
        // All final values are finite, including a NaN that is explicitly replaced.
        String[] expressions = {
                "min(fmul(uintBitsToFloat(0x7f7fffffu), 2.0), 1.0)",
                "fmul(fmul(uintBitsToFloat(0x00800000u), 0.5), 0.0)",
                "min(fdiv(1.0, 0.0), 1.0)",
                "fmul(uintBitsToFloat(0x00000001u), 0.0)",
                "(isnan(fdiv(0.0, 0.0)) ? 1.0 : 2.0)",
                "fadd(uintBitsToFloat(0x7fc00000u), 1.0)"
        };
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < expressions.length; i++) {
            body.append("climateUncertain = false; float v").append(i).append(" = ")
                    .append(expressions[i]).append(";\n")
                    .append("outBuf.vals[").append(i * 2).append("] = floatBitsToUint(v").append(i).append(");\n")
                    .append("outBuf.vals[").append(i * 2 + 1).append("] = climateUncertain ? 1u : 0u;\n");
        }
        try (var gpu = VulkanGpu.createOrNull()) {
            Assumptions.assumeTrue(gpu != null && gpu.supportsFloat64(), "Vulkan fp64 unavailable");
            int[] result = gpu.dispatchIntGridWithLayers(shader(1, body.toString()), new double[]{0, 0, 0},
                    1, expressions.length * 2, new byte[1080], () -> false);
            for (int i = 0; i < expressions.length; i++) {
                assertEquals(1, result[i * 2 + 1], "intermediate exception must be marked: " + expressions[i]);
                if (i != expressions.length - 1) assertTrue(Float.isFinite(Float.intBitsToFloat(result[i * 2])));
            }
        }
    }

    private static DensityGraph26.Node node(DensityGraph26.Kind kind, DensityGraph26.Node... children) {
        var result = new DensityGraph26.Node();
        result.kind = kind;
        result.in.addAll(List.of(children));
        return result;
    }

    private static DensityGraph26.Node constant(float value) {
        var result = node(DensityGraph26.Kind.CONSTANT);
        result.f0 = value;
        return result;
    }

    @Test
    void nestedSliceIntermediateMarkerTriggersCompiledCpuRecheck() {
        // Overflow is hidden by MIN, then by two coordinate scopes. The final
        // output is finite but the kernel must still mark the row uncertain.
        var multiply = node(DensityGraph26.Kind.MUL, constant(Float.MAX_VALUE), constant(2));
        var finite = node(DensityGraph26.Kind.MIN, multiply, constant(1));
        var inner = node(DensityGraph26.Kind.SLICE, finite); inner.i0 = 2; inner.i1 = -32;
        var outer = node(DensityGraph26.Kind.SLICE, inner); outer.i0 = 0; outer.i1 = 16;
        var roots = List.of(outer, constant(2), constant(3), constant(4), constant(5), constant(6));
        var kernel = GlslGenerator26.generateMultiLazyExactUnbounded(roots);
        final double[] positions = {32, 0, 0, 121820, 8, 65900};
        try (var gpu = VulkanGpu.createOrNull()) {
            Assumptions.assumeTrue(gpu != null && gpu.supportsFloat64(), "Vulkan fp64 unavailable");
            float[] result = gpu.dispatchGridWithLayers(kernel.glsl(), positions, 2, 12,
                    new byte[1080], () -> false);
            assertTrue(Float.isNaN(result[0]));
            assertTrue(Float.isNaN(result[6]));
            SharedConstants.tryDetectVersion(); Bootstrap.bootStrap();
            var lookup = VanillaRegistries.createWorldLookup();
            var settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                    .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
            var state = RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), 42L, settings);
            var reference = state.createClimateSampler(SamplerContext.EMPTY_UNCACHED);
            GpuClimateSampler26.recheckRows(reference, positions, result, 2, () -> false);
            for (int i = 0; i < 2; i++) {
                int x = (int) positions[i * 3], y = (int) positions[i * 3 + 1], z = (int) positions[i * 3 + 2];
                float[] expected = {reference.temperature().sampleValue(x, y, z),
                        reference.humidity().sampleValue(x, y, z), reference.continentalness().sampleValue(x, y, z),
                        reference.erosion().sampleValue(x, y, z), reference.depth().sampleValue(x, y, z),
                        reference.weirdness().sampleValue(x, y, z)};
                for (int c = 0; c < 6; c++) assertEquals(Float.floatToRawIntBits(expected[c]),
                        Float.floatToRawIntBits(result[i * 6 + c]), "compiled CPU row " + i + " channel " + c);
            }
        }
    }
}
