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
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Finite normal-number worldgen regression, not an arbitrary-float equivalence claim.
 * Non-finite, subnormal and near-zero density handling remains the scanner's CPU correction policy.
 */
class GlslDivisionPrecisionTest {
    @Test
    void bothProductionHeadersUseTheSamePreciseFp64Division() {
        List<String> headers = headers();
        String common = arithmetic(headers.get(0));
        assertEquals(common, arithmetic(headers.get(1)), "general and corner-reduction arithmetic must agree");
        assertTrue(common.contains("precise double q = double(a) / double(b);"));
        assertTrue(common.contains("precise float r = float(q);"));
        assertFalse(common.contains("precise float r = a / b;"));
    }

    @Test
    void densityRiskGuardsRemainInAllScanVariants() {
        DensityGraph.Node root = constant();
        DensityGraph.Node interpolation = new DensityGraph.Node();
        interpolation.kind = DensityGraph.Kind.INTERPOLATED;
        interpolation.cellXz = 4;
        interpolation.cellY = 8;
        interpolation.in.add(root);
        List<DensityGraph.Node> roots = List.of(interpolation);
        for (String shader : List.of(
                GlslGenerator.generateStreamingScan(roots, interpolation).glsl(),
                GlslGenerator.generateStreamingLaneScan(roots, interpolation, 32).glsl(),
                GlslGenerator.generateCornerReduction(roots, interpolation, List.of()).glsl())) {
            assertTrue(shader.contains("abs(density) < 0.0001 || isnan(density) || isinf(density)"),
                    "precision improvement must not remove the CPU-correction risk guard");
        }
    }

    @Test
    void actualFiniteNormalAndSplineDomainsMatchJavaBitsOnGpu() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        HolderLookup.Provider lookup = VanillaRegistries.createLookup();
        Corpus corpus = new Corpus();
        for (var key : List.of(NoiseGeneratorSettings.OVERWORLD, NoiseGeneratorSettings.AMPLIFIED)) {
            NoiseGeneratorSettings settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(key).value();
            for (long seed : new long[]{42L, 10292992L}) {
                RandomState state = RandomState.create(settings, lookup.lookupOrThrow(Registries.NOISE), seed);
                for (var function : List.of(state.router().finalDensity(), state.router().initialDensityWithoutJaggedness())) {
                    corpus.collect(DensityGraph.build(function, settings.noiseSettings()));
                }
            }
        }
        List<Sample> samples = new ArrayList<>();
        for (List<Sample> domain : corpus.domains.values()) samples.addAll(domain);
        assertTrue(samples.size() >= 1024, "must cover actual graph division inputs");
        assertTrue(corpus.domains.getOrDefault("spline_t", List.of()).size() >= 512,
                "must cover actual selected spline intervals, not random synthetic tables");
        assertTrue(corpus.domains.keySet().containsAll(List.of("gradient", "squeeze_cube", "spline_t")),
                "missing real legacy graph domains: " + corpus.domains.keySet());
        // Legacy presets need not contain invert; require it only when an actual node uses it.
        assertTrue(!corpus.hasInvert || corpus.domains.containsKey("invert"), "invert node must contribute samples");
        double[] input = pack(samples);
        try (GpuCompute gpu = GlCompute.createOrNull()) {
            Assumptions.assumeTrue(gpu != null && gpu.supportsFloat64(), "fp64 GL device unavailable");
            gpu.buildInBackground(false);
            for (String header : headers()) {
                // Both production definitions are independently exercised, not a hand-written test fdiv.
                String shader = PREFIX + arithmetic(header) + BODY;
                float[] actual = gpu.dispatchGridWithLayers(shader, input, samples.size(), samples.size() * 2,
                        null, () -> false);
                for (int i = 0; i < samples.size(); i++) {
                    Sample sample = samples.get(i);
                    assertEquals(Float.floatToRawIntBits(sample.a() / sample.b()),
                            Float.floatToRawIntBits(actual[i * 2]), sample.domain() + " quotient sample=" + i);
                    if (sample.segment() != null) {
                        assertEquals(Float.floatToRawIntBits(segment(sample.segment())),
                                Float.floatToRawIntBits(actual[i * 2 + 1]), "spline final-value sample=" + i);
                    }
                }
            }
            System.out.println("GL-DIVISION-PARITY device=" + gpu.deviceName() + " samples=" + samples.size()
                    + " splineSegments=" + corpus.domains.get("spline_t").size() + " headers=2");
        }
    }

    private static DensityGraph.Node constant() {
        DensityGraph.Node root = new DensityGraph.Node();
        root.kind = DensityGraph.Kind.CONSTANT;
        root.numbers = new double[]{1.0};
        return root;
    }

    private static List<String> headers() {
        DensityGraph.Node root = constant();
        return List.of(GlslGenerator.generateMultiLazyUnbounded(List.of(root)).glsl(),
                GlslGenerator.generateCornerReduction(List.of(), root, List.of()).glsl());
    }

    private static String arithmetic(String shader) {
        StringBuilder result = new StringBuilder();
        for (String signature : List.of("precise float fmul(", "precise float fadd(",
                "precise float fsub(", "precise float fdiv(", "float lerpf(")) {
            List<String> found = shader.lines().map(String::strip).filter(line -> line.startsWith(signature)).toList();
            assertEquals(1, found.size(), "missing/ambiguous production helper " + signature);
            result.append(found.get(0)).append('\n');
        }
        return result.toString();
    }

    private record Sample(String domain, float a, float b, Segment segment) { }
    private record Segment(float input, float x1, float x2, float y1, float y2, float d1, float d2) { }

    private static double[] pack(List<Sample> samples) {
        double[] input = new double[samples.size() * 10];
        for (int i = 0; i < samples.size(); i++) {
            Sample sample = samples.get(i);
            int p = i * 10;
            input[p] = sample.a();
            input[p + 1] = sample.b();
            if (sample.segment() != null) {
                Segment s = sample.segment();
                input[p + 2] = s.input();
                input[p + 3] = s.x1();
                input[p + 4] = s.x2();
                input[p + 5] = s.y1();
                input[p + 6] = s.y2();
                input[p + 7] = s.d1();
                input[p + 8] = s.d2();
                input[p + 9] = 1.0;
            }
        }
        return input;
    }

    private static final class Corpus {
        private final Map<String, List<Sample>> domains = new LinkedHashMap<>();
        private boolean hasInvert;

        void collect(DensityGraph graph) {
            hasInvert |= graph.nodes().stream().anyMatch(node -> node.kind == DensityGraph.Kind.MAPPED
                    && "invert".equals(node.mode));
            Set<DensityGraph.SplineTree> splines = Collections.newSetFromMap(new IdentityHashMap<>());
            for (DensityGraph.Node node : graph.nodes()) {
                if (node.kind == DensityGraph.Kind.SPLINE) collectSplines(node.spline, splines);
            }
            DensityGraph.Evaluator evaluator = new DensityGraph.Evaluator();
            for (int point = 0; point < 64; point++) {
                int x = ((point * 37) % 257 - 128) * 4;
                int z = ((point * 61) % 263 - 131) * 4;
                int y = -64 + ((point * 7) % 48) * 8;
                for (DensityGraph.Node node : graph.nodes()) {
                    if (node.kind == DensityGraph.Kind.Y_GRADIENT) {
                        add("gradient", (float) y - (float) node.numbers[0],
                                (float) node.numbers[1] - (float) node.numbers[0], null);
                    } else if (node.kind == DensityGraph.Kind.MAPPED && "squeeze".equals(node.mode)) {
                        float value = (float) evaluator.eval(node.in.get(0), x, y, z);
                        float c = Math.max(-1.0F, Math.min(1.0F, value));
                        add("squeeze_half", c, 2.0F, null);
                        add("squeeze_cube", (c * c) * c, 24.0F, null);
                    } else if (node.kind == DensityGraph.Kind.MAPPED && "invert".equals(node.mode)) {
                        add("invert", 1.0F, (float) evaluator.eval(node.in.get(0), x, y, z), null);
                    }
                }
                for (DensityGraph.SplineTree tree : splines) {
                    DensityGraph.SplineMultipoint part = (DensityGraph.SplineMultipoint) tree;
                    float input = (float) evaluator.eval(part.coordinate(), x, y, z);
                    int start = interval(part.locations(), input);
                    if (start < 0 || start >= part.locations().length - 1) continue;
                    Segment s = new Segment(input, part.locations()[start], part.locations()[start + 1],
                            spline(part.values()[start], evaluator, x, y, z),
                            spline(part.values()[start + 1], evaluator, x, y, z),
                            part.derivatives()[start], part.derivatives()[start + 1]);
                    if (Float.isFinite(segment(s))) add("spline_t", input - s.x1(), s.x2() - s.x1(), s);
                }
            }
        }

        private void add(String domain, float a, float b, Segment segment) {
            // Exceptional/subnormal operands and results are explicitly outside this regression domain.
            if (!normalOrZero(a) || !normalOrZero(b) || b == 0.0F || !normalOrZero(a / b)) return;
            List<Sample> samples = domains.computeIfAbsent(domain, ignored -> new ArrayList<>());
            if (samples.size() < 4096) samples.add(new Sample(domain, a, b, segment));
        }
    }

    private static boolean normalOrZero(float value) {
        return Float.isFinite(value) && (value == 0.0F || Math.abs(value) >= Float.MIN_NORMAL);
    }

    private static void collectSplines(DensityGraph.SplineTree tree, Set<DensityGraph.SplineTree> seen) {
        if (!(tree instanceof DensityGraph.SplineMultipoint part) || !seen.add(tree)) return;
        for (DensityGraph.SplineTree value : part.values()) collectSplines(value, seen);
    }

    private static int interval(float[] locations, float input) {
        int start = locations.length - 1;
        for (int i = 0; i < locations.length; i++) {
            if (input < locations[i]) { start = i - 1; break; }
        }
        return start;
    }

    private static float spline(DensityGraph.SplineTree tree, DensityGraph.Evaluator evaluator, int x, int y, int z) {
        if (tree instanceof DensityGraph.SplineConstant constant) return constant.value();
        DensityGraph.SplineMultipoint part = (DensityGraph.SplineMultipoint) tree;
        float input = (float) evaluator.eval(part.coordinate(), x, y, z);
        int start = interval(part.locations(), input);
        int last = part.locations().length - 1;
        if (start < 0 || start == last) {
            int index = start < 0 ? 0 : last;
            float value = spline(part.values()[index], evaluator, x, y, z);
            float derivative = part.derivatives()[index];
            return derivative == 0.0F ? value : value + derivative * (input - part.locations()[index]);
        }
        return segment(new Segment(input, part.locations()[start], part.locations()[start + 1],
                spline(part.values()[start], evaluator, x, y, z),
                spline(part.values()[start + 1], evaluator, x, y, z),
                part.derivatives()[start], part.derivatives()[start + 1]));
    }

    private static float segment(Segment s) {
        float t = (s.input() - s.x1()) / (s.x2() - s.x1());
        float dx = s.x2() - s.x1();
        float a = s.d1() * dx - (s.y2() - s.y1());
        float b = -s.d2() * dx + (s.y2() - s.y1());
        return (s.y1() + t * (s.y2() - s.y1())) + (t * (1.0F - t)) * (a + t * (b - a));
    }

    private static final String PREFIX = """
            #version 450
            layout(local_size_x = 64) in;
            layout(std430, binding = 0) buffer In { double pos[]; } inBuf;
            layout(std430, binding = 1) buffer Out { float vals[]; } outBuf;
            """;

    private static final String BODY = """
            float segment(float t, float x1, float x2, float y1, float y2, float d1, float d2) {
              float dx = fsub(x2, x1);
              float a = fsub(fmul(d1, dx), fsub(y2, y1));
              float b = fadd(fmul(-d2, dx), fsub(y2, y1));
              return fadd(lerpf(t, y1, y2), fmul(fmul(t, fsub(1.0, t)), lerpf(t, a, b)));
            }
            void main() {
              uint i = gl_GlobalInvocationID.x;
              if (i >= uint(inBuf.pos.length() / 10)) return;
              uint p = i * 10u;
              outBuf.vals[i * 2u] = fdiv(float(inBuf.pos[p]), float(inBuf.pos[p + 1u]));
              outBuf.vals[i * 2u + 1u] = 0.0;
              if (inBuf.pos[p + 9u] == 0.0) return;
              float splineInput = float(inBuf.pos[p + 2u]);
              float x1 = float(inBuf.pos[p + 3u]);
              float x2 = float(inBuf.pos[p + 4u]);
              float y1 = float(inBuf.pos[p + 5u]);
              float y2 = float(inBuf.pos[p + 6u]);
              float d1 = float(inBuf.pos[p + 7u]);
              float d2 = float(inBuf.pos[p + 8u]);
              outBuf.vals[i * 2u + 1u] = segment(fdiv(fsub(splineInput, x1), fsub(x2, x1)), x1, x2, y1, y2, d1, d2);
            }
            """;
}
