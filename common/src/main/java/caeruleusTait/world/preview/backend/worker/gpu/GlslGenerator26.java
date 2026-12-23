// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker.gpu;

import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.synth.Noise;
import net.minecraft.world.level.levelgen.synth.NoiseStack;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;
import net.minecraft.world.level.levelgen.synth.SmearedPerlinNoise;
import net.minecraft.world.level.levelgen.synth.GradientNoise;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Compiles the 26.3 explicit density graph into a Vulkan compute shader.
 *
 * <p>Float arithmetic uses {@code precise} helpers or double round-trips to
 * prevent FMA contraction from changing the last bit. Noise coordinate math
 * remains double precision. Permutation tables, offsets and amplitudes are
 * uploaded as an SSBO. The eager generator emits the DAG in topological order;
 * the lazy generator places exclusive dependencies inside selected branches
 * and shared dependencies at their consumers' common scope.</p>
 *
 * <p>The evaluator assumes the scan lattice is aligned to the interpolation
 * cells (x/z multiples of 4, y multiples of 8), so {@code InterpolatedFunction}
 * nodes are identities here. That is exactly the region
 * {@code BulkDensityScan} uses.</p>
 */
final class GlslGenerator26 {

    record Kernel(String glsl, byte[] layerBytes, int layerCount, int nodeCount,
                  List<DensityGraph26.Node> nodes) {
    }

    record LayerData(PerlinNoise noise, double ox, double oy, double oz, double frequency,
                     float amplitude, boolean smeared, double fudgeScale, int[] perms) {
    }

    record ColumnKernel(String columnGlsl, String cornerGlsl, byte[] layerBytes,
                        int valuesPerColumn, int nodeCount, int layerCount) {
    }

    private static final int LAYER_BYTES = 1080;

    private GlslGenerator26() {
    }

    static Kernel generate(DensityGraph26 graph, int invocationCount) {
        return generateRoots(List.of(graph.root()), invocationCount, false, false);
    }

    static Kernel generateMulti(List<DensityGraph26.Node> roots, int invocationCount) {
        return generateRoots(roots, invocationCount, false, false);
    }

    static Kernel generateMultiFast(List<DensityGraph26.Node> roots, int invocationCount) {
        return generateRoots(roots, invocationCount, false, true);
    }

    static Kernel generateMultiFastUnbounded(List<DensityGraph26.Node> roots) {
        return generateRoots(roots, -1, false, true);
    }

    static Kernel generateMultiLazyUnbounded(List<DensityGraph26.Node> roots) {
        return generateRoots(roots, -1, false, true, true);
    }

    /** Same arithmetic and root order as packed corners; only coordinate decoding differs. */
    static Kernel generateCornerGrid(List<DensityGraph26.Node> roots, boolean lazy) {
        return generateRoots(roots, -1, false, true, lazy, true);
    }

    /**
     * Corner input: [levels, positions, columns, width, stride, minX, minZ, yStart,
     * mode, rowMajor], followed by active original-column indices (mode 1), or
     * sorted X then Z corner coordinates (mode 2). Mode 0 is a regular lattice.
     * A position is always column * levels + level, including sparse grids.
     */
    private static void cornerGridCoordinates(StringBuilder s, boolean columnPass) {
        s.append("  uint column = ").append(columnPass ? "i" : "i / uint(inBuf.pos[0])").append(";\n");
        s.append("  int y = int(inBuf.pos[7])");
        if (!columnPass) s.append(" + int(i % uint(inBuf.pos[0])) * 8");
        s.append(";\n");
        s.append("  int width = int(inBuf.pos[3]);\n");
        s.append("  int mode = int(inBuf.pos[8]);\n");
        s.append("  int x; int z;\n");
        s.append("  if (mode == 2) {\n");
        s.append("    x = int(inBuf.pos[10u + column % uint(width)]);\n");
        s.append("    z = int(inBuf.pos[10u + uint(width) + column / uint(width)]);\n");
        s.append("  } else {\n");
        s.append("    uint original = mode == 1 ? uint(inBuf.pos[10u + column]) : column;\n");
        s.append("    bool rowMajor = int(inBuf.pos[9]) != 0;\n");
        s.append("    int cx = int(original / uint(width));\n");
        s.append("    int cz = int(original % uint(width));\n");
        s.append("    x = int(inBuf.pos[5]) + (rowMajor ? cz : cx) * int(inBuf.pos[4]);\n");
        s.append("    z = int(inBuf.pos[6]) + (rowMajor ? cx : cz) * int(inBuf.pos[4]);\n");
        s.append("  }\n");
    }

    /**
     * Point-climate kernel. Binary32 arithmetic is rounded through binary64,
     * with exception-domain points marked for a compiled CPU recheck. The
     * normal binary32 quotient needs 53 >= 2*24+2 working bits: a quotient
     * of two p-bit significands that is not a binary32 midpoint is separated
     * from that midpoint by more than binary64 rounding error; an exact
     * midpoint is representable in binary64. Underflow/overflow/nonfinite
     * operands are not covered and are marked for CPU evaluation instead.
     * No empirical quantization tolerance is used. Callers require shaderFloat64.
     */
    static Kernel generateMultiLazyExactUnbounded(List<DensityGraph26.Node> roots) {
        Kernel kernel = generateRoots(roots, -1, false, false, true);
        String source = kernel.glsl().replace(
                "float fmul(float a, float b) { return float(double(a) * double(b)); }",
                "bool climateUncertain = false;\n" + exactFloatHelpers());
        source = source.replace(
                "float fadd(float a, float b) { return float(double(a) + double(b)); }\n", "")
                .replace("float fsub(float a, float b) { return float(double(a) - double(b)); }\n", "")
                .replace("float fdiv(float a, float b) { return float(double(a) / double(b)); }\n", "");
        source = source.replace("void main() {\n", "void main() {\n  climateUncertain = false;\n");
        // Every channel is re-evaluated on the CPU if any arithmetic operation
        // left the supported finite normal-or-zero domain. NaN is only a marker.
        int end = source.lastIndexOf('}');
        source = source.substring(0, end) + "  if (climateUncertain) outBuf.vals[i * "
                + roots.size() + "u] = uintBitsToFloat(0x7fc00000u);\n" + source.substring(end);
        return new Kernel(source, kernel.layerBytes(), kernel.layerCount(), kernel.nodeCount(), kernel.nodes());
    }

    /** Package-visible so the precision fixture tests the production helpers. */
    static String exactFloatHelpers() {
        return """
                bool normalOrZero(float v) {
                  uint magnitude = floatBitsToUint(v) & 0x7fffffffu;
                  return magnitude == 0u || (magnitude >= 0x00800000u && magnitude < 0x7f800000u);
                }
                float checkedFloat(double v, float a, float b) {
                  precise float r = float(v);
                  if (!normalOrZero(a) || !normalOrZero(b) || !normalOrZero(r)
                      || (v != 0.0LF && abs(v) < 1.1754943508222875e-38LF)) climateUncertain = true;
                  return r;
                }
                precise float fmul(float a, float b) {
                  precise double r = double(a) * double(b); return checkedFloat(r, a, b);
                }
                precise float fadd(float a, float b) {
                  precise double r = double(a) + double(b); return checkedFloat(r, a, b);
                }
                precise float fsub(float a, float b) {
                  precise double r = double(a) - double(b); return checkedFloat(r, a, b);
                }
                precise float fdiv(float a, float b) {
                  precise double r = double(a) / double(b); return checkedFloat(r, a, b);
                }
                """;
    }

    /** Conservative, bit-preserving invariance on the aligned corner lattice. */
    static Set<DensityGraph26.Node> yInvariantNodes(List<DensityGraph26.Node> order) {
        Set<DensityGraph26.Node> invariant = Collections.newSetFromMap(new IdentityHashMap<>());
        for (DensityGraph26.Node node : order) {
            boolean children = LazyEmitter.dependencies(node).stream().allMatch(invariant::contains);
            boolean independent = switch (node.kind) {
                case CONSTANT, SHIFT_A, SHIFT_B -> true;
                case GRADIENT -> node.i0 != 1;
                case NOISE -> node.noise instanceof NoiseStack && node.d1 == 0.0
                        && Double.isFinite(node.d0) && children;
                case SHIFT, BLENDED_NOISE, INTERPOLATED -> false;
                case SLICE -> node.i0 == 1 || children;
                default -> children;
            };
            if (independent) invariant.add(node);
        }
        return invariant;
    }

    /** Column metadata precedes packed positions: levels, positions, columns. */
    static ColumnKernel generateColumnCached(List<DensityGraph26.Node> roots,
                                              Set<DensityGraph26.Node> invariant) {
        return generateColumnCached(roots, invariant, false);
    }

    static ColumnKernel generateColumnCachedGrid(List<DensityGraph26.Node> roots,
                                                  Set<DensityGraph26.Node> invariant) {
        return generateColumnCached(roots, invariant, true);
    }

    private static ColumnKernel generateColumnCached(List<DensityGraph26.Node> roots,
                                                      Set<DensityGraph26.Node> invariant,
                                                      boolean gridCoordinates) {
        Kernel reference = generateMultiLazyUnbounded(roots);
        List<DensityGraph26.Node> order = reference.nodes();
        Map<DensityGraph26.Node, Integer> ids = new IdentityHashMap<>();
        for (int i = 0; i < order.size(); i++) ids.put(order.get(i), i);
        Set<DensityGraph26.Node> frontier = Collections.newSetFromMap(new IdentityHashMap<>());
        for (DensityGraph26.Node node : order) {
            if (invariant.contains(node)) continue;
            for (DensityGraph26.Node dependency : LazyEmitter.dependencies(node)) {
                if (invariant.contains(dependency) && dependency.kind != DensityGraph26.Kind.CONSTANT) {
                    frontier.add(dependency);
                }
            }
        }
        for (DensityGraph26.Node root : roots) {
            if (invariant.contains(root) && root.kind != DensityGraph26.Kind.CONSTANT) frontier.add(root);
        }
        if (frontier.isEmpty()) return null;
        List<DensityGraph26.Node> cached = order.stream().filter(frontier::contains).toList();
        Map<Noise, int[]> ranges = new IdentityHashMap<>();
        List<LayerData> layers = new ArrayList<>();
        for (DensityGraph26.Node node : order) {
            switch (node.kind) {
                case NOISE, SHIFT, SHIFT_A, SHIFT_B -> register(node.noise, ranges, layers);
                case BLENDED_NOISE -> {
                    register(node.minNoise, ranges, layers);
                    register(node.maxNoise, ranges, layers);
                    register(node.mainNoise, ranges, layers);
                }
                default -> {
                }
            }
        }
        StringBuilder columns = new StringBuilder(65_536);
        header(columns, true);
        splineFunctions(columns, order, ids);
        sliceFunctions(columns, order, ids, ranges);
        columns.append("void main() {\n");
        columns.append("  uint i = gl_GlobalInvocationID.x;\n");
        columns.append("  if (i >= uint(inBuf.pos[2])) return;\n");
        if (gridCoordinates) {
            cornerGridCoordinates(columns, true);
        } else {
            columns.append("  uint p = 3u + i * uint(inBuf.pos[0]) * 3u;\n");
            columns.append("  int x = int(inBuf.pos[p]);\n");
            columns.append("  int y = int(inBuf.pos[p + 1u]);\n");
            columns.append("  int z = int(inBuf.pos[p + 2u]);\n");
        }

        new LazyEmitter(columns, order, ids, ranges, cached).emit();
        columns.append("  uint base = uint(inBuf.pos[1]) * ").append(roots.size())
                .append("u + i * ").append(cached.size()).append("u;\n");
        for (int i = 0; i < cached.size(); i++) {
            columns.append("  outBuf.vals[base + ").append(i).append("u] = n")
                    .append(ids.get(cached.get(i))).append(";\n");
        }
        columns.append("}\n");

        StringBuilder corners = new StringBuilder(65_536);
        header(corners, true);
        splineFunctions(corners, order, ids);
        sliceFunctions(corners, order, ids, ranges);
        corners.append("void main() {\n");
        corners.append("  uint i = gl_GlobalInvocationID.x;\n");
        corners.append("  if (i >= uint(inBuf.pos[1])) return;\n");
        if (gridCoordinates) {
            cornerGridCoordinates(corners, false);
        } else {
            corners.append("  uint p = 3u + i * 3u;\n");
            corners.append("  int x = int(inBuf.pos[p]);\n");
            corners.append("  int y = int(inBuf.pos[p + 1u]);\n");
            corners.append("  int z = int(inBuf.pos[p + 2u]);\n");
        }

        corners.append("  uint cacheBase = uint(inBuf.pos[1]) * ").append(roots.size())
                .append("u + (i / uint(inBuf.pos[0])) * ").append(cached.size()).append("u;\n");
        Map<DensityGraph26.Node, String> external = new IdentityHashMap<>();
        for (int i = 0; i < cached.size(); i++) {
            external.put(cached.get(i), "outBuf.vals[cacheBase + " + i + "u]");
        }
        new LazyEmitter(corners, order, ids, ranges, roots, external).emit();
        for (int i = 0; i < roots.size(); i++) {
            corners.append("  outBuf.vals[i * ").append(roots.size()).append("u + ")
                    .append(i).append("u] = n").append(ids.get(roots.get(i))).append(";\n");
        }
        corners.append("}\n");
        return new ColumnKernel(columns.toString(), corners.toString(), layerBytes(layers),
                cached.size(), order.size(), layers.size());
    }

    /** Evaluates corners on demand in each column, carrying the shared cell boundary downward. */
    static Kernel generateStreamingScan(List<DensityGraph26.Node> interpolations, DensityGraph26.Node root) {
        return generateStreamingScan(interpolations, root, false);
    }

    static Kernel generateStreamingScan(List<DensityGraph26.Node> interpolations,
                                        DensityGraph26.Node root, boolean checked) {
        return generateStreaming(interpolations, root, 1, checked);
    }

    static Kernel generateStreamingLaneScan(List<DensityGraph26.Node> interpolations,
                                            DensityGraph26.Node root, int lanes) {
        return generateStreamingLaneScan(interpolations, root, lanes, false);
    }

    static Kernel generateStreamingLaneScan(List<DensityGraph26.Node> interpolations,
                                            DensityGraph26.Node root, int lanes, boolean checked) {
        return generateStreaming(interpolations, root, lanes, checked);
    }

    private static Kernel generateStreaming(List<DensityGraph26.Node> interpolations,
                                            DensityGraph26.Node root, int lanes, boolean checked) {
        List<DensityGraph26.Node> roots = interpolations.stream().map(n -> n.in.get(0)).toList();
        Kernel reference = generateMultiLazyUnbounded(roots);
        List<DensityGraph26.Node> order = reference.nodes();
        if (order.stream().anyMatch(node -> node.kind == DensityGraph26.Kind.INTERPOLATED)) {
            throw new UnsupportedOperationException("streaming filler contains nested interpolation");
        }
        Map<DensityGraph26.Node, Integer> ids = new IdentityHashMap<>();
        for (int i = 0; i < order.size(); i++) ids.put(order.get(i), i);
        Set<DensityGraph26.Node> invariant = yInvariantNodes(order);
        Set<DensityGraph26.Node> frontier = Collections.newSetFromMap(new IdentityHashMap<>());
        for (DensityGraph26.Node node : order) {
            if (invariant.contains(node)) continue;
            for (DensityGraph26.Node dependency : LazyEmitter.dependencies(node)) {
                if (invariant.contains(dependency) && dependency.kind != DensityGraph26.Kind.CONSTANT) {
                    frontier.add(dependency);
                }
            }
        }
        for (DensityGraph26.Node node : roots) {
            if (invariant.contains(node) && node.kind != DensityGraph26.Kind.CONSTANT) frontier.add(node);
        }
        List<DensityGraph26.Node> cached = order.stream().filter(frontier::contains).toList();
        Map<Noise, int[]> ranges = new IdentityHashMap<>();
        List<LayerData> layers = new ArrayList<>();
        for (DensityGraph26.Node node : order) {
            switch (node.kind) {
                case NOISE, SHIFT, SHIFT_A, SHIFT_B -> register(node.noise, ranges, layers);
                case BLENDED_NOISE -> {
                    register(node.minNoise, ranges, layers);
                    register(node.maxNoise, ranges, layers);
                    register(node.mainNoise, ranges, layers);
                }
                default -> {
                }
            }
        }
        List<DensityGraph26.Node> upper = new ArrayList<>();
        Map<DensityGraph26.Node, Integer> upperIds = new IdentityHashMap<>();
        collectUpper(root, upper, upperIds);
        Map<DensityGraph26.Node, String> interpolationVars = new IdentityHashMap<>();
        StringBuilder s = new StringBuilder(65_536);
        header(s, true, true);
        splineFunctions(s, order, ids);
        sliceFunctions(s, order, ids, ranges);
        s.append("struct Corners {\n");
        for (int r = 0; r < roots.size(); r++) {
            s.append("  float v").append(r).append(";\n");
            interpolationVars.put(interpolations.get(r), "values.v" + r);
        }
        s.append("};\n");
        s.append("Corners sampleCorners(int x, int y, int z");
        for (int i = 0; i < cached.size(); i++) s.append(", float cv").append(i);
        s.append(") {\n");
        Map<DensityGraph26.Node, String> external = new IdentityHashMap<>();
        for (int i = 0; i < cached.size(); i++) external.put(cached.get(i), "cv" + i);
        new LazyEmitter(s, order, ids, ranges, roots, external).emit();
        s.append("  Corners result;\n");
        for (int r = 0; r < roots.size(); r++) {
            s.append("  result.v").append(r).append(" = n").append(ids.get(roots.get(r))).append(";\n");
        }
        s.append("  return result;\n}\n");
        s.append("float sampleUpper(int x, int y, int z, Corners values) {\n");
        for (DensityGraph26.Node node : upper) {
            emitNode(s, node, upperIds, Collections.emptyMap(), interpolationVars);
        }
        s.append("  return n").append(upperIds.get(root)).append(";\n}\n");
        scanArithmetic(s);
        if (lanes > 1) {
            if (lanes > 64 || 64 % lanes != 0) {
                throw new IllegalArgumentException("unsupported lane count " + lanes);
            }
            s.append("shared int laneHeights[64];\n");
            if (checked) s.append("shared int laneUncertain[64];\n");
        }
        emitStreamingMain(s, order, ids, ranges, roots, cached, lanes, checked);
        return new Kernel(s.toString(), layerBytes(layers), layers.size(), order.size(), order);
    }

    private static void emitStreamingMain(StringBuilder s, List<DensityGraph26.Node> order,
                                          Map<DensityGraph26.Node, Integer> ids,
                                          Map<Noise, int[]> ranges, List<DensityGraph26.Node> roots,
                                          List<DensityGraph26.Node> cached, int lanes, boolean checked) {
        final StringBuilder args = new StringBuilder();
        for (DensityGraph26.Node node : cached) args.append(", n").append(ids.get(node));
        s.append("void main() {\n");
        if (lanes == 1) {
            s.append("  uint i = gl_GlobalInvocationID.x;\n");
            s.append("  if (i >= uint(inBuf.pos[6])) return;\n");
            streamingCoordinates(s, "i");
            s.append("  int minY = int(inBuf.pos[4]);\n");
            s.append("  int maxY = int(inBuf.pos[5]);\n");
            s.append("  int top = maxY;\n");
            s.append("  int y = top & ~7;\n");
            if (checked) s.append("  int uncertain = int(0x80000000u);\n");
            new LazyEmitter(s, order, ids, ranges, cached).emit();
            s.append("  Corners hi = sampleCorners(x, y + 8, z").append(args).append(");\n");
            s.append("  for (int base = y; top >= minY; base -= 8) {\n");
            s.append("    Corners lo = sampleCorners(x, base, z").append(args).append(");\n");
            s.append("    int bottom = max(minY, base);\n");
            s.append("    for (int yy = top; yy >= bottom; yy--) {\n");
            s.append("      Corners values;\n");
            s.append("      int first = rampStart(yy, minY, maxY);\n");
            for (int r = 0; r < roots.size(); r++) {
                s.append("      values.v").append(r).append(" = rampValue(lo.v").append(r)
                        .append(", hi.v").append(r).append(", yy - base, first);\n");
            }
            s.append("      float density = sampleUpper(x, yy, z, values);\n");
            if (checked) {
                s.append("      if (uncertainDensity(density)) uncertain = max(uncertain, yy);\n");
            }
            s.append("      if (density > 0.0) {\n");
            s.append("        outBuf.vals[i] = ")
                    .append(checked ? "checkedHeight(yy + 1, uncertain, minY)" : "uint(yy + 1)")
                    .append(";\n        return;\n      }\n");
            s.append("    }\n");
            s.append("    hi = lo;\n    top = base - 1;\n  }\n");
            s.append("  outBuf.vals[i] = ")
                    .append(checked ? "checkedHeight(int(0x80000000u), uncertain, minY)" : "0x80000000u")
                    .append(";\n}\n");
            return;
        }
        s.append("  uint lid = gl_LocalInvocationID.x;\n");
        s.append("  uint column = gl_WorkGroupID.x * ").append(64 / lanes)
                .append("u + lid / ").append(lanes).append("u;\n");
        s.append("  int lane = int(lid % ").append(lanes).append("u);\n");
        s.append("  int result = int(0x80000000u);\n");
        if (checked) s.append("  int uncertain = int(0x80000000u);\n");
        s.append("  if (column < uint(inBuf.pos[6])) {\n");
        streamingCoordinates(s, "column");
        s.append("    int minY = int(inBuf.pos[4]);\n");
        s.append("    int maxY = int(inBuf.pos[5]);\n");
        s.append("    int top = maxY;\n");
        s.append("    int cellTop = top & ~7;\n");
        s.append("    int cellBottom = minY & ~7;\n");
        s.append("    int cells = (cellTop - cellBottom) / 8 + 1;\n");
        s.append("    int startCell = (cells * lane) / ").append(lanes).append(";\n");
        s.append("    int endCell = (cells * (lane + 1)) / ").append(lanes).append(";\n");
        s.append("    if (startCell < endCell) {\n");
        s.append("      int y = top & ~7;\n");
        new LazyEmitter(s, order, ids, ranges, cached).emit();
        s.append("      int firstBase = cellTop - startCell * 8;\n");
        s.append("      Corners hi = sampleCorners(x, firstBase + 8, z").append(args).append(");\n");
        s.append("      for (int j = startCell; j < endCell && result == int(0x80000000u); j++) {\n");
        s.append("        int base = cellTop - j * 8;\n");
        s.append("        Corners lo = sampleCorners(x, base, z").append(args).append(");\n");
        s.append("        int blockTop = base == cellTop ? top : (base + 7);\n");
        s.append("        int blockBottom = max(minY, base);\n");
        s.append("        for (int yy = blockTop; yy >= blockBottom; yy--) {\n");
        s.append("          Corners values;\n");
        s.append("          int first = rampStart(yy, minY, maxY);\n");
        for (int r = 0; r < roots.size(); r++) {
            s.append("          values.v").append(r).append(" = rampValue(lo.v").append(r)
                    .append(", hi.v").append(r).append(", yy - base, first);\n");
        }
        s.append("          float density = sampleUpper(x, yy, z, values);\n");
        if (checked) s.append("          if (uncertainDensity(density)) uncertain = max(uncertain, yy);\n");
        s.append("          if (density > 0.0) {\n");
        s.append("            result = yy + 1;\n            break;\n          }\n");
        s.append("        }\n");
        s.append("        hi = lo;\n      }\n    }\n  }\n");
        s.append("  laneHeights[lid] = result;\n");
        if (checked) s.append("  laneUncertain[lid] = uncertain;\n");
        s.append("  barrier();\n");
        s.append("  if (lane == 0 && column < uint(inBuf.pos[6])) {\n");
        s.append("    int best = int(0x80000000u);\n");
        if (checked) s.append("    int highestUncertain = int(0x80000000u);\n");
        s.append("    for (int j = 0; j < ").append(lanes).append("; j++) {\n");
        s.append("      best = max(best, laneHeights[lid + uint(j)]);\n");
        if (checked) s.append("      highestUncertain = max(highestUncertain, laneUncertain[lid + uint(j)]);\n");
        s.append("    }\n");
        s.append("    outBuf.vals[column] = ")
                .append(checked ? "checkedHeight(best, highestUncertain, int(inBuf.pos[4]))" : "uint(best)")
                .append(";\n  }\n}\n");
    }

    private static void streamingCoordinates(StringBuilder s, String index) {
        s.append("  int pts = int(inBuf.pos[2]);\n");
        s.append("  bool rowMajor = inBuf.pos.length() >= 8 && int(inBuf.pos[7]) == 1;\n");
        s.append("  int cx = int(").append(index).append(" / uint(pts));\n");
        s.append("  int cz = int(").append(index).append(" % uint(pts));\n");
        s.append("  int x = int(inBuf.pos[0]) + (rowMajor ? cz : cx) * int(inBuf.pos[3]);\n");
        s.append("  int z = int(inBuf.pos[1]) + (rowMajor ? cx : cz) * int(inBuf.pos[3]);\n");
    }

    /** Match fillCell's multiply for its first requested Y, then repeated additions. */
    private static void scanArithmetic(StringBuilder s) {
        s.append("int rampStart(int y, int minY, int maxY) {\n");
        s.append("  int slabBottom = max(minY, maxY - ((maxY - y) / 32) * 32 - 31);\n");
        s.append("  return max(0, slabBottom - (y & ~7));\n}\n");
        s.append("float rampValue(float lo, float hi, int offset, int first) {\n");
        s.append("  if (offset == 0) return lo;\n");
        s.append("  float step = fmul(fsub(hi, lo), 0.125);\n");
        s.append("  float value = fadd(lo, fmul(step, float(first)));\n");
        s.append("  for (int k = first; k < offset; k++) value = fadd(value, step);\n");
        s.append("  return value;\n}\n");
        s.append("bool uncertainDensity(float v) { return isnan(v) || isinf(v) || abs(v) < 0.001; }\n");
        // One output word retains the height and highest uncertainty, avoiding a
        // second transfer. Host checks bound the Y range to 16-bit relative values.
        s.append("uint checkedHeight(int height, int uncertain, int minY) {\n");
        s.append("  uint hit = height == int(0x80000000u) ? 0u : uint(height - minY);\n");
        s.append("  uint flag = uncertain == int(0x80000000u) || (height != int(0x80000000u) && uncertain < height - 1)\n");
        s.append("      ? 0u : uint(uncertain - minY + 1);\n");
        s.append("  return hit | (flag << 16);\n}\n");
    }

    /**
     * Fused upper-graph scan kernel: reads the pass-1 corner values, performs
     * the same per-block interpolation ramp the CPU scanner uses, evaluates the
     * nonlinear graph above the interpolation nodes and writes one top-solid
     * height per column (block + 1, or {@link Integer#MIN_VALUE}).
     *
     * <p>Parameter block (binding 2): {@code 0}=minBlockX, {@code 1}=minBlockZ,
     * {@code 2}=ptsPerAxis, {@code 3}=stride, {@code 4}=yStart, {@code 5}=minY,
     * {@code 6}=maxY, {@code 7}=cellSizeY (must be 8), {@code 8}=levels,
     * {@code 9}=rootCount, {@code 10}=columnCount. Optional entries starting at
     * {@code 11} map compacted input columns back to the original lattice.</p>
     *
     * <p>Requires the scan lattice to sit on interpolation cell corners
     * ({@code x % cellSizeXz == 0}, {@code z % cellSizeXz == 0}) and every node
     * above the interpolation to be arithmetic (no noise leaves, no splines).
     * {@link GpuHeightScan26} checks both; otherwise this method throws
     * {@link UnsupportedOperationException} and the CPU upper graph is used.</p>
     */
    static Kernel generateUpperScan(List<DensityGraph26.Node> interpolations, DensityGraph26.Node root) {
        return generateUpperScan(interpolations, root, false);
    }

    static Kernel generateUpperScan(List<DensityGraph26.Node> interpolations,
                                    DensityGraph26.Node root, boolean checked) {
        List<DensityGraph26.Node> order = new ArrayList<>();
        Map<DensityGraph26.Node, Integer> ids = new IdentityHashMap<>();
        collectUpper(root, order, ids);
        Map<DensityGraph26.Node, String> interpolationVars = new IdentityHashMap<>();
        for (int r = 0; r < interpolations.size(); r++) {
            interpolationVars.put(interpolations.get(r), "v" + r);
        }

        StringBuilder s = new StringBuilder(16_384);
        upperHeader(s);
        scanArithmetic(s);
        s.append("void main() {\n");
        s.append("  uint i = gl_GlobalInvocationID.x;\n");
        s.append("  if (i >= uint(paramBuf.p[10])) return;\n");
        s.append("  int pts = abs(paramBuf.p[2]);\n");
        s.append("  bool rowMajor = paramBuf.p[2] < 0;\n");
        s.append("  int column = paramBuf.p.length() > 11 ? paramBuf.p[11 + int(i)] : int(i);\n");
        s.append("  int cx = column / pts;\n");
        s.append("  int cz = column - cx * pts;\n");
        s.append("  int x = paramBuf.p[0] + (rowMajor ? cz : cx) * paramBuf.p[3];\n");
        s.append("  int z = paramBuf.p[1] + (rowMajor ? cx : cz) * paramBuf.p[3];\n");
        s.append("  int minY = paramBuf.p[5];\n");
        s.append("  int maxY = paramBuf.p[6];\n");
        if (checked) {
            s.append("  int scanMinY = minY;\n  int scanMaxY = maxY;\n");
            s.append("  int uncertain = int(0x80000000u);\n");
        } else {
            s.append("  int scanMinY = minY;\n  int scanMaxY = maxY;\n");
        }
        s.append("  uint base = i * uint(paramBuf.p[8] * paramBuf.p[9]);\n");
        s.append("  for (int y = maxY; y >= minY; y--) {\n");
        s.append("    int rel = y - paramBuf.p[4];\n");
        s.append("    int level = rel / paramBuf.p[7];\n");
        s.append("    int inCell = rel - level * paramBuf.p[7];\n");
        s.append("    int first = rampStart(y, scanMinY, scanMaxY);\n");
        s.append("    uint p = base + uint(level) * uint(paramBuf.p[9]);\n");
        for (int r = 0; r < interpolations.size(); r++) {
            s.append("    float v").append(r).append(" = cornerBuf.vals[p + ").append(r).append("u];\n");
            s.append("    if (inCell > 0) {\n");
            s.append("      float vn").append(r).append(" = cornerBuf.vals[p + uint(paramBuf.p[9]) + ")
                    .append(r).append("u];\n");
            s.append("      v").append(r).append(" = rampValue(v").append(r).append(", vn")
                    .append(r).append(", inCell, first);\n");
            s.append("    }\n");
        }
        for (DensityGraph26.Node node : order) {
            emitNode(s, node, ids, Collections.emptyMap(), interpolationVars);
        }
        if (checked) {
            s.append("    if (uncertainDensity(n").append(ids.get(root))
                    .append(")) uncertain = max(uncertain, y);\n");
        }
        s.append("    if (n").append(ids.get(root)).append(" > 0.0) {\n");
        s.append("      heightBuf.heights[i] = ")
                .append(checked ? "checkedHeight(y + 1, uncertain, minY)" : "uint(y + 1)")
                .append(";\n");
        s.append("      return;\n");
        s.append("    }\n");
        s.append("  }\n");
        s.append("  heightBuf.heights[i] = ")
                .append(checked ? "checkedHeight(int(0x80000000u), uncertain, minY)" : "0x80000000u")
                .append(";\n}\n");
        return new Kernel(s.toString(), new byte[0], 0, order.size(), order);
    }

    /**
     * Separate staged export scan. The large noise shader is unchanged: only
     * this small arithmetic kernel reads four X/Z corners per Y boundary.
     * Parameters 11..15 are corner origin X/Z, compact corner width/height and
     * cell width. Entries from 16 map each requested X, then Z to its lower
     * corner; upper corners immediately follow, even across unsampled gaps.
     */
    static Kernel generateGridUpperScan(List<DensityGraph26.Node> interpolations,
                                        DensityGraph26.Node root) {
        List<DensityGraph26.Node> order = new ArrayList<>();
        Map<DensityGraph26.Node, Integer> ids = new IdentityHashMap<>();
        collectUpper(root, order, ids);
        Map<DensityGraph26.Node, String> interpolationVars = new IdentityHashMap<>();
        for (int r = 0; r < interpolations.size(); r++) interpolationVars.put(interpolations.get(r), "v" + r);
        StringBuilder s = new StringBuilder(16_384);
        upperHeader(s);
        scanArithmetic(s);
        s.append("float boundaryValue(int cx, int cz, int level, int root, float ax, float az) {\n");
        s.append("  int levels = paramBuf.p[8];\n  int roots = paramBuf.p[9];\n");
        s.append("  int width = paramBuf.p[13];\n");
        s.append("  int p00 = ((cz * width + cx) * levels + level) * roots + root;\n");
        s.append("  int p10 = p00 + levels * roots;\n");
        s.append("  int p01 = p00 + width * levels * roots;\n");
        s.append("  int p11 = p01 + levels * roots;\n");
        s.append("  float z0 = lerpf(az, cornerBuf.vals[p00], cornerBuf.vals[p01]);\n");
        s.append("  float z1 = lerpf(az, cornerBuf.vals[p10], cornerBuf.vals[p11]);\n");
        s.append("  return lerpf(ax, z0, z1);\n}\n");
        s.append("void main() {\n");
        s.append("  uint i = gl_GlobalInvocationID.x;\n");
        s.append("  if (i >= uint(paramBuf.p[10])) return;\n");
        s.append("  int width = abs(paramBuf.p[2]);\n");
        s.append("  int a = int(i) / width;\n  int b = int(i) % width;\n");
        s.append("  int ix = paramBuf.p[2] < 0 ? b : a;\n");
        s.append("  int iz = paramBuf.p[2] < 0 ? a : b;\n");
        s.append("  int x = paramBuf.p[0] + ix * paramBuf.p[3];\n");
        s.append("  int z = paramBuf.p[1] + iz * paramBuf.p[3];\n");
        s.append("  int xCount = paramBuf.p[2] < 0 ? width : paramBuf.p[10] / width;\n");
        s.append("  int cx = paramBuf.p[16 + ix];\n");
        s.append("  int cz = paramBuf.p[16 + xCount + iz];\n");
        s.append("  int cell = paramBuf.p[15];\n");
        s.append("  int rx = x % cell;\n  int rz = z % cell;\n");
        s.append("  float ax = float(rx < 0 ? rx + cell : rx) / float(cell);\n");
        s.append("  float az = float(rz < 0 ? rz + cell : rz) / float(cell);\n");
        s.append("  int minY = paramBuf.p[5];\n  int maxY = paramBuf.p[6];\n");
        s.append("  int uncertain = int(0x80000000u);\n");
        s.append("  for (int y = maxY; y >= minY; y--) {\n");
        s.append("    int rel = y - paramBuf.p[4];\n  int level = rel / 8;\n");
        s.append("    int offset = rel % 8;\n");
        s.append("    int first = rampStart(y, minY, maxY);\n");
        for (int r = 0; r < interpolations.size(); r++) {
            s.append("    float lo").append(r).append(" = boundaryValue(cx, cz, level, ")
                    .append(r).append(", ax, az);\n");
            s.append("    float hi").append(r).append(" = boundaryValue(cx, cz, level + 1, ")
                    .append(r).append(", ax, az);\n");
            s.append("    float v").append(r).append(" = rampValue(lo").append(r).append(", hi")
                    .append(r).append(", offset, first);\n");
        }
        for (DensityGraph26.Node node : order) emitNode(s, node, ids, Collections.emptyMap(), interpolationVars);
        s.append("    float density = n").append(ids.get(root)).append(";\n");
        s.append("    if (uncertainDensity(density)) uncertain = max(uncertain, y);\n");
        s.append("    if (density > 0.0) {\n");
        s.append("      heightBuf.heights[i] = checkedHeight(y + 1, uncertain, minY);\n      return;\n    }\n");
        s.append("  }\n");
        s.append("  heightBuf.heights[i] = checkedHeight(int(0x80000000u), uncertain, minY);\n}\n");
        return new Kernel(s.toString(), new byte[0], 0, order.size(), order);
    }

    /**
     * Collects the graph from {@code root} down to (and including) the
     * interpolation nodes. Interpolations are leaves here: their fillers are
     * pass-1 corner values, already evaluated by the other kernel.
     */
    private static void collectUpper(DensityGraph26.Node node, List<DensityGraph26.Node> order,
                                      Map<DensityGraph26.Node, Integer> ids) {
        if (ids.containsKey(node)) {
            return;
        }
        if (node.kind == DensityGraph26.Kind.INTERPOLATED) {
            ids.put(node, order.size());
            order.add(node);
            return;
        }
        switch (node.kind) {
            case CONSTANT, IDENTITY, ADD, SUB, MUL, DIV, MIN, MAX, ABS, SQUARE, CUBE,
                    HALF_NEGATIVE, QUARTER_NEGATIVE, SQUEEZE, CLAMP, RANGE_CHOICE, LERP,
                    INTERVAL_SELECT, GRADIENT -> {
            }
            default -> throw new UnsupportedOperationException(
                    "upper graph node " + node.kind + " cannot be evaluated by the scan kernel");
        }
        for (DensityGraph26.Node child : node.in) {
            collectUpper(child, order, ids);
        }
        ids.put(node, order.size());
        order.add(node);
    }

    private static void upperHeader(StringBuilder s) {
        s.append("#version 450\n");
        s.append("layout(local_size_x = 64) in;\n");
        s.append("layout(std430, binding = 0) readonly buffer Corners { float vals[]; } cornerBuf;\n");
        s.append("layout(std430, binding = 1) writeonly buffer Heights { uint heights[]; } heightBuf;\n");
        s.append("layout(std430, binding = 2) readonly buffer Params { int p[]; } paramBuf;\n");
        s.append("precise float fmul(float a, float b) { precise float r = a * b; return r; }\n");
        s.append("precise float fadd(float a, float b) { precise float r = a + b; return r; }\n");
        s.append("precise float fsub(float a, float b) { precise float r = a - b; return r; }\n");
        s.append("precise float fdiv(float a, float b) { precise float r = a / b; return r; }\n");
        s.append("float lerpf(float a, float b, float c) { return fadd(b, fmul(a, fsub(c, b))); }\n");
        s.append("float clampf(float v, float lo, float hi) { return v < lo ? lo : min(v, hi); }\n");
    }

    static Kernel generateTrace(DensityGraph26 graph) {
        return generateRoots(List.of(graph.root()), 1, true, false);
    }

    private static Kernel generateRoots(List<DensityGraph26.Node> roots, int invocationCount,
                                        boolean trace, boolean fastFloat) {
        return generateRoots(roots, invocationCount, trace, fastFloat, false);
    }

    private static Kernel generateRoots(List<DensityGraph26.Node> roots, int invocationCount,
                                        boolean trace, boolean fastFloat, boolean lazy) {
        return generateRoots(roots, invocationCount, trace, fastFloat, lazy, false);
    }

    private static Kernel generateRoots(List<DensityGraph26.Node> roots, int invocationCount,
                                        boolean trace, boolean fastFloat, boolean lazy, boolean gridCoordinates) {
        List<DensityGraph26.Node> order = new ArrayList<>();
        Map<DensityGraph26.Node, Integer> ids = new IdentityHashMap<>();
        for (DensityGraph26.Node root : roots) {
            collect(root, order, ids);
        }

        Map<Noise, int[]> ranges = new IdentityHashMap<>();
        List<LayerData> layers = new ArrayList<>();
        for (DensityGraph26.Node node : order) {
            switch (node.kind) {
                case NOISE, SHIFT, SHIFT_A, SHIFT_B -> register(node.noise, ranges, layers);
                case BLENDED_NOISE -> {
                    register(node.minNoise, ranges, layers);
                    register(node.maxNoise, ranges, layers);
                    register(node.mainNoise, ranges, layers);
                }
                default -> {
                }
            }
        }

        StringBuilder s = new StringBuilder(65_536);
        header(s, fastFloat);
        splineFunctions(s, order, ids);
        sliceFunctions(s, order, ids, ranges);
        s.append("void main() {\n");
        s.append("  uint i = gl_GlobalInvocationID.x;\n");
        if (gridCoordinates) {
            s.append("  if (i >= uint(inBuf.pos[1])) return;\n");
            cornerGridCoordinates(s, false);
        } else {
            if (invocationCount > 0) {
                s.append("  if (i >= ").append(invocationCount).append("u) return;\n");
            } else {
                s.append("  if (i * 3u + 2u >= uint(inBuf.pos.length())) return;\n");
            }
            s.append("  int x = int(inBuf.pos[i * 3u]);\n");
            s.append("  int y = int(inBuf.pos[i * 3u + 1u]);\n");
            s.append("  int z = int(inBuf.pos[i * 3u + 2u]);\n");
        }

        if (lazy) {
            new LazyEmitter(s, order, ids, ranges, roots).emit();
        } else {
            for (DensityGraph26.Node node : order) {
                emitNode(s, node, ids, ranges);
                if (trace) {
                    int traceId = ids.get(node);
                    s.append("  outBuf.vals[").append(traceId).append("] = n").append(traceId).append(";\n");
                    if (node.kind == DensityGraph26.Kind.BLENDED_NOISE) {
                        int base = order.size();
                        s.append("  outBuf.vals[").append(base).append("] = bm").append(traceId).append(";\n");
                        s.append("  outBuf.vals[").append(base + 1).append("] = bM").append(traceId).append(";\n");
                        s.append("  outBuf.vals[").append(base + 2).append("] = bC").append(traceId).append(";\n");
                        s.append("  outBuf.vals[").append(base + 3).append("] = ba").append(traceId).append(";\n");
                    }
                }
            }
        }
        if (!trace) {
            for (int rootIndex = 0; rootIndex < roots.size(); rootIndex++) {
                s.append("  outBuf.vals[i * ").append(roots.size()).append("u + ")
                        .append(rootIndex).append("u] = n")
                        .append(ids.get(roots.get(rootIndex))).append(";\n");
            }
        }
        s.append("}\n");

        return new Kernel(s.toString(), layerBytes(layers), layers.size(), order.size(), order);
    }

    /** Point-density searches for a surface lattice; each value is followed by its uncertainty flag. */
    static Kernel generateSurfaceGrid(List<DensityGraph26.Node> roots) {
        List<DensityGraph26.Node> order = new ArrayList<>();
        Map<DensityGraph26.Node, Integer> ids = new IdentityHashMap<>();
        for (DensityGraph26.Node root : roots) collect(root, order, ids);
        if (order.stream().anyMatch(n -> n.kind == DensityGraph26.Kind.INTERPOLATED
                || n.kind == DensityGraph26.Kind.BLENDED_NOISE)) {
            throw new UnsupportedOperationException("surface input contains unsupported interpolation or blended noise");
        }
        Map<Noise, int[]> ranges = new IdentityHashMap<>();
        List<LayerData> layers = new ArrayList<>();
        for (DensityGraph26.Node node : order) {
            if (node.kind == DensityGraph26.Kind.NOISE || node.kind == DensityGraph26.Kind.SHIFT
                    || node.kind == DensityGraph26.Kind.SHIFT_A || node.kind == DensityGraph26.Kind.SHIFT_B) {
                register(node.noise, ranges, layers);
            }
        }
        StringBuilder s = new StringBuilder(65_536);
        header(s, true);
        splineFunctions(s, order, ids);
        sliceFunctions(s, order, ids, ranges);
        s.append("bool surfaceUncertain;\n");
        Map<DensityGraph26.Node, String> external = new IdentityHashMap<>();
        for (DensityGraph26.Node node : order) {
            if (node.kind != DensityGraph26.Kind.FIND_TOP_SURFACE) continue;
            s.append("float surface").append(ids.get(node)).append("(int x, int y, int z);\n");
            external.put(node, "surface" + ids.get(node) + "(x, y, z)");
        }
        for (DensityGraph26.Node node : order) {
            if (node.kind != DensityGraph26.Kind.FIND_TOP_SURFACE) continue;
            s.append("float surface").append(ids.get(node)).append("(int x, int y, int z) {\n");
            s.append("  y = 0;\n");
            new LazyEmitter(s, order, ids, ranges, List.of(node.in.get(1)), external).emit();
            s.append("  float bound = n").append(ids.get(node.in.get(1))).append(";\n");
            s.append("  float quotient = fdiv(bound, ").append(node.i1).append(".0);\n");
            s.append("  surfaceUncertain = surfaceUncertain || isnan(bound) || isinf(bound)")
                    .append(" || quotient < -1048576.0 || quotient > 1048576.0")
                    .append(" || abs(quotient - round(quotient)) < 0.00001;\n");
            s.append("  if (isnan(bound) || isinf(bound) || quotient < -1048576.0 || quotient > 1048576.0) return ")
                    .append(node.i0).append(".0;\n");
            s.append("  int top = int(floor(quotient)) * ").append(node.i1).append(";\n");
            s.append("  if (top <= ").append(node.i0).append(") return ").append(node.i0).append(".0;\n");
            s.append("  for (y = top; y >= ").append(node.i0).append("; y -= ").append(node.i1).append(") {\n");
            new LazyEmitter(s, order, ids, ranges, List.of(node.in.get(0)), external).emit();
            s.append("    float density = n").append(ids.get(node.in.get(0))).append(";\n");
            s.append("    surfaceUncertain = surfaceUncertain || isnan(density) || isinf(density) || abs(density) < 0.001;\n");
            s.append("    if (density > 0.0) return float(y);\n  }\n");
            s.append("  return ").append(node.i0).append(".0;\n}\n");
        }
        s.append("void main() {\n");
        s.append("  uint i = gl_GlobalInvocationID.x;\n");
        s.append("  if (i >= uint(inBuf.pos[0])) return;\n");
        s.append("  int width = int(inBuf.pos[3]);\n");
        s.append("  int x = int(inBuf.pos[1]) + int(i % uint(width)) * int(inBuf.pos[4]);\n");
        s.append("  int y = 0;\n");
        s.append("  int z = int(inBuf.pos[2]) + int(i / uint(width)) * int(inBuf.pos[4]);\n");
        for (int r = 0; r < roots.size(); r++) {
            s.append("  {\n    surfaceUncertain = false;\n");
            new LazyEmitter(s, order, ids, ranges, List.of(roots.get(r)), external).emit();
            s.append("    outBuf.vals[i * ").append(roots.size() * 2).append("u + ")
                    .append(r * 2).append("u] = n").append(ids.get(roots.get(r))).append(";\n");
            s.append("    outBuf.vals[i * ").append(roots.size() * 2).append("u + ")
                    .append(r * 2 + 1).append("u] = surfaceUncertain ? 1.0 : 0.0;\n  }\n");
        }
        s.append("}\n");
        return new Kernel(s.toString(), layerBytes(layers), layers.size(), order.size(), order);
    }

    /** Places each DAG node once, at the common ancestor of its consumers' branch scopes. */
    private static final class LazyEmitter {
        private static final class Scope {
            final Scope parent;
            final int depth;
            final List<DensityGraph26.Node> nodes = new ArrayList<>();

            Scope(Scope parent) {
                this.parent = parent;
                this.depth = parent == null ? 0 : parent.depth + 1;
            }
        }

        private final StringBuilder s;
        private final List<DensityGraph26.Node> order;
        private final Map<DensityGraph26.Node, Integer> ids;
        private final Map<Noise, int[]> ranges;
        private final Scope entry = new Scope(null);
        private final Map<DensityGraph26.Node, Scope> placement = new IdentityHashMap<>();
        private final Map<DensityGraph26.Node, List<Scope>> arms = new IdentityHashMap<>();
        private final Map<DensityGraph26.Node, String> external;
        private int depth = 1;

        LazyEmitter(StringBuilder s, List<DensityGraph26.Node> order,
                    Map<DensityGraph26.Node, Integer> ids, Map<Noise, int[]> ranges,
                    List<DensityGraph26.Node> roots) {
            this(s, order, ids, ranges, roots, Collections.emptyMap());
        }

        LazyEmitter(StringBuilder s, List<DensityGraph26.Node> order,
                    Map<DensityGraph26.Node, Integer> ids, Map<Noise, int[]> ranges,
                    List<DensityGraph26.Node> roots, Map<DensityGraph26.Node, String> external) {
            this.s = s;
            this.order = order;
            this.ids = ids;
            this.ranges = ranges;
            this.external = external;
            for (DensityGraph26.Node root : roots) demand(root, entry);
            // All consumers precede their dependencies in this direction, so a
            // node's placement is final when its own dependencies are visited.
            for (int i = order.size() - 1; i >= 0; i--) {
                DensityGraph26.Node node = order.get(i);
                Scope scope = placement.get(node);
                if (scope == null || external.containsKey(node)) continue;
                switch (node.kind) {
                    // Slice dependencies execute in a different coordinate
                    // scope inside sliceFunctions, not again at the outer point.
                    case SLICE -> { }
                    case RANGE_CHOICE, LERP, INTERVAL_SELECT -> {
                        demand(node.in.get(0), scope);
                        List<Scope> branches = new ArrayList<>();
                        for (int child = 1; child < node.in.size(); child++) {
                            Scope branch = new Scope(scope);
                            branches.add(branch);
                            demand(node.in.get(child), branch);
                        }
                        arms.put(node, branches);
                    }
                    default -> {
                        for (DensityGraph26.Node dependency : dependencies(node)) demand(dependency, scope);
                    }
                }
            }
            for (DensityGraph26.Node node : order) {
                Scope scope = placement.get(node);
                if (scope != null) scope.nodes.add(node);
            }
        }

        void emit() {
            for (DensityGraph26.Node node : order) {
                if (placement.containsKey(node)) line("float " + value(node) + ";");
            }
            scope(entry);
        }

        private void scope(Scope scope) {
            for (DensityGraph26.Node node : scope.nodes) {
                String cached = external.get(node);
                if (cached != null) {
                    line(value(node) + " = " + cached + ";");
                    continue;
                }
                switch (node.kind) {
                    case RANGE_CHOICE -> {
                        String selector = value(node.in.get(0));
                        line("if (" + selector + " >= " + flt(node.f0) + " && "
                                + selector + " < " + flt(node.f1) + ") {");
                        arm(node, 0);
                        line("} else {");
                        arm(node, 1);
                        line("}");
                    }
                    case INTERVAL_SELECT -> {
                        if (node.numbers.length == 0) {
                            scope(arms.get(node).get(0));
                            line(value(node) + " = " + value(node.in.get(1)) + ";");
                            break;
                        }
                        for (int i = 0; i < node.numbers.length; i++) {
                            line((i == 0 ? "if (" : "} else if (") + value(node.in.get(0))
                                    + " < " + flt(node.numbers[i]) + ") {");
                            arm(node, i);
                        }
                        line("} else {");
                        arm(node, node.numbers.length);
                        line("}");
                    }
                    case LERP -> {
                        // Each endpoint is emitted once. The interior needs both;
                        // ±0 and 1 copy their chosen endpoint without arithmetic.
                        for (int i = 0; i < 2; i++) {
                            line("if (" + value(node.in.get(0)) + " != " + (i == 0 ? "1.0" : "0.0") + ") {");
                            depth++;
                            scope(arms.get(node).get(i));
                            depth--;
                            line("}");
                        }
                        expression(node);
                    }
                    case BLENDED_NOISE -> blended(node);
                    default -> expression(node);
                }
            }
        }

        private void arm(DensityGraph26.Node node, int arm) {
            depth++;
            scope(arms.get(node).get(arm));
            line(value(node) + " = " + value(node.in.get(arm + 1)) + ";");
            depth--;
        }

        private void expression(DensityGraph26.Node node) {
            StringBuilder expression = new StringBuilder();
            emitNode(expression, node, ids, ranges, null, false);
            for (String expressionLine : expression.toString().split("\n")) {
                line(expressionLine.stripLeading());
            }
        }

        private void blended(DensityGraph26.Node node) {
            String id = Integer.toString(ids.get(node));
            line("float bC" + id + " = " + noise(node.mainNoise, node.bXzMain, node.bYMain) + ";");
            line("float ba" + id + " = clampf(fadd(bC" + id + ", 0.5), 0.0, 1.0);");
            line("float bm" + id + ";");
            line("float bM" + id + ";");
            line("if (ba" + id + " != 1.0) {");
            depth++;
            line("bm" + id + " = " + noise(node.minNoise, node.bXz, node.bY) + ";");
            depth--;
            line("}");
            line("if (ba" + id + " != 0.0) {");
            depth++;
            line("bM" + id + " = " + noise(node.maxNoise, node.bXz, node.bY) + ";");
            depth--;
            line("}");
            line(value(node) + " = ba" + id + " == 0.0 ? bm" + id + " : (ba" + id
                    + " == 1.0 ? bM" + id + " : lerpf(ba" + id + ", bm" + id + ", bM" + id + "));");
        }

        private String noise(Noise noise, double xzScale, double yScale) {
            int[] range = ranges.get(noise);
            return "noiseStackBulk(" + range[0] + "u, " + range[1] + "u, "
                    + dbl(xzScale) + ", " + dbl(yScale) + ", 1.0, x, y, z)";
        }

        private void demand(DensityGraph26.Node node, Scope scope) {
            Scope current = placement.get(node);
            if (current != null) {
                while (current.depth > scope.depth) current = current.parent;
                while (scope.depth > current.depth) scope = scope.parent;
                while (current != scope) {
                    current = current.parent;
                    scope = scope.parent;
                }
                scope = current;
            }
            placement.put(node, scope);
        }

        private String value(DensityGraph26.Node node) {
            return "n" + ids.get(node);
        }

        private void line(String line) {
            s.append("  ".repeat(depth)).append(line).append('\n');
        }

        private static List<DensityGraph26.Node> dependencies(DensityGraph26.Node node) {
            if (node.kind != DensityGraph26.Kind.SPLINE) return node.in;
            List<DensityGraph26.Node> dependencies = new ArrayList<>(node.in);
            dependencies.addAll(splineCoordinates(node.spline));
            return dependencies;
        }
    }

    private static void collect(DensityGraph26.Node node, List<DensityGraph26.Node> order,
                                Map<DensityGraph26.Node, Integer> ids) {
        if (ids.containsKey(node)) {
            return;
        }
        for (DensityGraph26.Node child : node.in) {
            collect(child, order, ids);
        }
        if (node.kind == DensityGraph26.Kind.SPLINE) {
            collectSpline(node.spline, order, ids);
        }
        ids.put(node, order.size());
        order.add(node);
    }

    private static void collectSpline(DensityGraph26.SplineTree tree, List<DensityGraph26.Node> order,
                                      Map<DensityGraph26.Node, Integer> ids) {
        if (tree instanceof DensityGraph26.SplineMultipoint multipoint) {
            collect(multipoint.coordinate(), order, ids);
            for (DensityGraph26.SplineTree value : multipoint.values()) {
                collectSpline(value, order, ids);
            }
        }
    }

    private static void register(Noise noise, Map<Noise, int[]> ranges, List<LayerData> layers) {
        if (ranges.containsKey(noise)) {
            return;
        }
        List<LayerData> extracted = extractLayers(noise);
        int base = layers.size();
        layers.addAll(extracted);
        ranges.put(noise, new int[]{base, extracted.size()});
    }

    static List<LayerData> extractLayers(Noise noise) {
        try {
            if (!(noise instanceof NoiseStack)) {
                throw new IllegalStateException("unexpected noise type " + noise.getClass());
            }
            Field layersField = null;
            for (Field candidate : NoiseStack.class.getDeclaredFields()) {
                if (Modifier.isStatic(candidate.getModifiers())) {
                    continue;
                }
                Class<?> type = candidate.getType();
                if (type.isArray() && !type.getComponentType().isPrimitive()) {
                    layersField = candidate;
                    break;
                }
            }
            if (layersField == null) {
                throw new IllegalStateException("no layer array in NoiseStack");
            }
            layersField.setAccessible(true);
            Object[] rawLayers = (Object[]) layersField.get(noise);
            List<LayerData> result = new ArrayList<>(rawLayers.length);
            for (Object raw : rawLayers) {
                Class<?> type = raw.getClass();
                Field noiseField = null;
                Field frequencyField = null;
                Field amplitudeField = null;
                for (Field candidate : type.getDeclaredFields()) {
                    if (Modifier.isStatic(candidate.getModifiers())) {
                        continue;
                    }
                    if (Noise.class.isAssignableFrom(candidate.getType())) {
                        noiseField = candidate;
                    } else if (candidate.getType() == double.class) {
                        frequencyField = candidate;
                    } else if (candidate.getType() == float.class) {
                        amplitudeField = candidate;
                    }
                }
                if (noiseField == null || frequencyField == null || amplitudeField == null) {
                    throw new IllegalStateException("unexpected noise layer layout " + type);
                }
                noiseField.setAccessible(true);
                frequencyField.setAccessible(true);
                amplitudeField.setAccessible(true);
                Noise inner = (Noise) noiseField.get(raw);
                double frequency = frequencyField.getDouble(raw);
                float amplitude = amplitudeField.getFloat(raw);
                boolean smeared = inner instanceof SmearedPerlinNoise;
                if (!smeared && inner.getClass() != PerlinNoise.class) {
                    throw new IllegalStateException("unexpected layer noise " + inner.getClass());
                }
                double fudgeScale = 0.0;
                if (smeared) {
                    Field fudge = null;
                    for (Field candidate : SmearedPerlinNoise.class.getDeclaredFields()) {
                        if (!Modifier.isStatic(candidate.getModifiers())
                                && candidate.getType() == double.class) {
                            fudge = candidate;
                            break;
                        }
                    }
                    if (fudge == null) {
                        throw new IllegalStateException("no fudge scale in SmearedPerlinNoise");
                    }
                    fudge.setAccessible(true);
                    fudgeScale = fudge.getDouble(inner);
                }
                double[] offsets = offsets((PerlinNoise) inner);
                result.add(new LayerData(
                        (PerlinNoise) inner,
                        offsets[0], offsets[1], offsets[2],
                        frequency, amplitude, smeared, fudgeScale, perms(inner)));
            }
            return result;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("cannot read noise layers", e);
        }
    }

    /**
     * The three double fields of GradientNoise are offsetX/Y/Z in declaration
     * order. Field names are mapping-dependent (intermediary in production
     * Fabric), so they are located by type instead.
     */
    private static double[] offsets(PerlinNoise noise) throws ReflectiveOperationException {
        double[] offsets = new double[3];
        int count = 0;
        for (Field field : GradientNoise.class.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers()) || field.getType() != double.class) {
                continue;
            }
            field.setAccessible(true);
            if (count < 3) {
                offsets[count] = field.getDouble(noise);
            }
            count++;
        }
        if (count != 3) {
            throw new IllegalStateException("expected 3 GradientNoise offsets, got " + count);
        }
        return offsets;
    }

    private static int[] perms(Noise noise) throws ReflectiveOperationException {
        Field field = null;
        for (Field candidate : GradientNoise.class.getDeclaredFields()) {
            if (!Modifier.isStatic(candidate.getModifiers())
                    && candidate.getType() == byte[].class) {
                field = candidate;
                break;
            }
        }
        if (field == null) {
            throw new IllegalStateException("no permutation table in GradientNoise");
        }
        field.setAccessible(true);
        byte[] bytes = (byte[]) field.get(noise);
        int[] result = new int[256];
        for (int i = 0; i < 256; i++) {
            result[i] = bytes[i] & 0xFF;
        }
        return result;
    }

    private static byte[] layerBytes(List<LayerData> layers) {
        // Even a noise-free graph has a storage descriptor in the shader header.
        ByteBuffer buffer = ByteBuffer.allocate(Math.max(1, layers.size()) * LAYER_BYTES)
                .order(ByteOrder.LITTLE_ENDIAN);
        for (LayerData layer : layers) {
            buffer.putDouble(layer.ox());
            buffer.putDouble(layer.oy());
            buffer.putDouble(layer.oz());
            buffer.putDouble(layer.frequency());
            buffer.putDouble(layer.fudgeScale());
            buffer.putFloat(layer.amplitude());
            buffer.putInt(layer.smeared() ? 1 : 0);
            buffer.putInt(0);
            for (int perm : layer.perms()) {
                buffer.putInt(perm);
            }
            buffer.putInt(0);
        }
        return buffer.array();
    }

    private static void header(StringBuilder s, boolean fastFloat) {
        header(s, fastFloat, false);
    }

    private static void header(StringBuilder s, boolean fastFloat, boolean integerOutput) {
        s.append("#version 450\n");
        s.append("layout(local_size_x = 64) in;\n");
        s.append("layout(std430, binding = 0) buffer In { double pos[]; } inBuf;\n");
        s.append("layout(std430, binding = 1) buffer Out { ")
                .append(integerOutput ? "uint" : "float").append(" vals[]; } outBuf;\n");
        s.append("struct Layer {\n");
        s.append("  double ox; double oy; double oz; double freq; double fudge;\n");
        s.append("  float amp; uint smeared; uint pad;\n");
        s.append("  uint perms[256];\n");
        s.append("};\n");
        s.append("layout(std430, binding = 2) readonly buffer LayerBuf { Layer layers[]; } layerBuf;\n");
        s.append("const ivec3 GRAD[16] = ivec3[16](\n");
        s.append("  ivec3(1,1,0), ivec3(-1,1,0), ivec3(1,-1,0), ivec3(-1,-1,0),\n");
        s.append("  ivec3(1,0,1), ivec3(-1,0,1), ivec3(1,0,-1), ivec3(-1,0,-1),\n");
        s.append("  ivec3(0,1,1), ivec3(0,-1,1), ivec3(0,1,-1), ivec3(0,-1,-1),\n");
        s.append("  ivec3(1,1,0), ivec3(0,-1,1), ivec3(-1,1,0), ivec3(0,-1,-1)\n");
        s.append(");\n");
        if (fastFloat) {
            s.append("precise float fmul(float a, float b) { precise float r = a * b; return r; }\n");
            s.append("precise float fadd(float a, float b) { precise float r = a + b; return r; }\n");
            s.append("precise float fsub(float a, float b) { precise float r = a - b; return r; }\n");
            s.append("precise float fdiv(float a, float b) { precise float r = a / b; return r; }\n");
            s.append("float lerpf(float a, float b, float c) { return fadd(b, fmul(a, fsub(c, b))); }\n");
        } else {
            s.append("float fmul(float a, float b) { return float(double(a) * double(b)); }\n");
            s.append("float fadd(float a, float b) { return float(double(a) + double(b)); }\n");
            s.append("float fsub(float a, float b) { return float(double(a) - double(b)); }\n");
            s.append("float fdiv(float a, float b) { return float(double(a) / double(b)); }\n");
            s.append("float lerpf(float a, float b, float c) { return fadd(b, fmul(a, fsub(c, b))); }\n");
        }
        s.append("float clampf(float v, float lo, float hi) { return v < lo ? lo : min(v, hi); }\n");
        s.append("float lerp2(float a1, float a2, float x00, float x10, float x01, float x11) {\n");
        s.append("  return lerpf(a2, lerpf(a1, x00, x10), lerpf(a1, x01, x11));\n");
        s.append("}\n");
        s.append("float lerp3(float a1, float a2, float a3,\n");
        s.append("    float x000, float x100, float x010, float x110,\n");
        s.append("    float x001, float x101, float x011, float x111) {\n");
        s.append("  return lerpf(a3, lerp2(a1, a2, x000, x100, x010, x110), lerp2(a1, a2, x001, x101, x011, x111));\n");
        s.append("}\n");
        s.append("float smoothstepf(float x) {\n");
        s.append("  return fmul(fmul(fmul(x, x), x), fadd(fmul(x, fadd(fmul(x, 6.0), -15.0)), 10.0));\n");
        s.append("}\n");
        s.append("double wrap(double x) {\n");
        s.append("  double h = ").append(dbl(Math.nextDown(16_777_216.0))).append(";\n");
        s.append("  if (x >= -h && x < h) return x;\n");
        s.append("  return x - floor(x / 33554432.0 + 0.5) * 33554432.0;\n");
        s.append("}\n");
        s.append("uint permAt(uint idx, int v) { return layerBuf.layers[idx].perms[uint(v) & 255u]; }\n");
        s.append("ivec3 gradAt(uint hash) { return GRAD[int(hash & 15u)]; }\n");
        s.append("float dotXz(ivec3 g, float x, float z) {\n");
        s.append("  return fadd(fmul(float(g.x), x), fmul(float(g.z), z));\n");
        s.append("}\n");
        s.append("float gradDot(uint hash, float x, float y, float z) {\n");
        s.append("  ivec3 g = gradAt(hash);\n");
        s.append("  return fadd(fadd(fmul(float(g.x), x), fmul(float(g.y), y)), fmul(float(g.z), z));\n");
        s.append("}\n");
        s.append("double fudgeY(double originalY, double relativeY, double fudgeScale) {\n");
        s.append("  double fudgeLimit = (originalY >= 0.0 && originalY < relativeY) ? originalY : relativeY;\n");
        s.append("  return double(int(floor(fudgeLimit / fudgeScale + ")
                .append(dbl((double) 1.0E-7F)).append("))) * fudgeScale;\n");
        s.append("}\n");
        s.append("float perlinBulk(uint idx, int bx, int by, int bz, double xzScale, double yScale, float amplitude) {\n");
        s.append("  double z = wrap(double(bz) * xzScale) + layerBuf.layers[idx].oz;\n");
        s.append("  int fz = int(floor(z));\n");
        s.append("  float rz = float(z - double(fz));\n");
        s.append("  float az = smoothstepf(rz);\n");
        s.append("  double x = wrap(double(bx) * xzScale) + layerBuf.layers[idx].ox;\n");
        s.append("  int fx = int(floor(x));\n");
        s.append("  float rx = float(x - double(fx));\n");
        s.append("  float ax = smoothstepf(rx);\n");
        s.append("  double y = wrap(double(by) * yScale) + layerBuf.layers[idx].oy;\n");
        s.append("  int fy = int(floor(y));\n");
        s.append("  double relYd = y - double(fy);\n");
        s.append("  float ry = float(relYd);\n");
        s.append("  float ay = smoothstepf(ry);\n");
        s.append("  float fudged = ry;\n");
        s.append("  if (layerBuf.layers[idx].smeared != 0u) {\n");
        s.append("    fudged = float(relYd - fudgeY(double(by) * yScale, relYd, layerBuf.layers[idx].fudge));\n");
        s.append("  }\n");
        s.append("  uint x0 = permAt(idx, fx);\n");
        s.append("  uint x1 = permAt(idx, fx + 1);\n");
        s.append("  uint xy00 = permAt(idx, int(x0) + fy);\n");
        s.append("  uint xy01 = permAt(idx, int(x0) + fy + 1);\n");
        s.append("  uint xy10 = permAt(idx, int(x1) + fy);\n");
        s.append("  uint xy11 = permAt(idx, int(x1) + fy + 1);\n");
        s.append("  ivec3 g000 = gradAt(permAt(idx, int(xy00) + fz));\n");
        s.append("  ivec3 g100 = gradAt(permAt(idx, int(xy10) + fz));\n");
        s.append("  ivec3 g010 = gradAt(permAt(idx, int(xy01) + fz));\n");
        s.append("  ivec3 g110 = gradAt(permAt(idx, int(xy11) + fz));\n");
        s.append("  ivec3 g001 = gradAt(permAt(idx, int(xy00) + fz + 1));\n");
        s.append("  ivec3 g101 = gradAt(permAt(idx, int(xy10) + fz + 1));\n");
        s.append("  ivec3 g011 = gradAt(permAt(idx, int(xy01) + fz + 1));\n");
        s.append("  ivec3 g111 = gradAt(permAt(idx, int(xy11) + fz + 1));\n");
        s.append("  float rx1 = fsub(rx, 1.0);\n");
        s.append("  float rz1 = fsub(rz, 1.0);\n");
        s.append("  float d000 = dotXz(g000, rx, rz);\n");
        s.append("  float d100 = dotXz(g100, rx1, rz);\n");
        s.append("  float d010 = dotXz(g010, rx, rz);\n");
        s.append("  float d110 = dotXz(g110, rx1, rz);\n");
        s.append("  float d001 = dotXz(g001, rx, rz1);\n");
        s.append("  float d101 = dotXz(g101, rx1, rz1);\n");
        s.append("  float d011 = dotXz(g011, rx, rz1);\n");
        s.append("  float d111 = dotXz(g111, rx1, rz1);\n");
        s.append("  float y0 = fmul(float(g000.y), fudged);\n");
        s.append("  float y1 = fmul(float(g100.y), fudged);\n");
        s.append("  float y2 = fmul(float(g010.y), fsub(fudged, 1.0));\n");
        s.append("  float y3 = fmul(float(g110.y), fsub(fudged, 1.0));\n");
        s.append("  float y4 = fmul(float(g001.y), fudged);\n");
        s.append("  float y5 = fmul(float(g101.y), fudged);\n");
        s.append("  float y6 = fmul(float(g011.y), fsub(fudged, 1.0));\n");
        s.append("  float y7 = fmul(float(g111.y), fsub(fudged, 1.0));\n");
        s.append("  return fmul(amplitude, lerp3(ax, ay, az,\n");
        s.append("      fadd(d000, y0), fadd(d100, y1), fadd(d010, y2), fadd(d110, y3),\n");
        s.append("      fadd(d001, y4), fadd(d101, y5), fadd(d011, y6), fadd(d111, y7)));\n");
        s.append("}\n");
        s.append("float perlinPoint(uint idx, double px, double py, double pz) {\n");
        s.append("  double x = wrap(px) + layerBuf.layers[idx].ox;\n");
        s.append("  int fx = int(floor(x));\n");
        s.append("  double y = wrap(py) + layerBuf.layers[idx].oy;\n");
        s.append("  int fy = int(floor(y));\n");
        s.append("  double z = wrap(pz) + layerBuf.layers[idx].oz;\n");
        s.append("  int fz = int(floor(z));\n");
        s.append("  float rx = float(x - double(fx));\n");
        s.append("  float ry = float(y - double(fy));\n");
        s.append("  float rz = float(z - double(fz));\n");
        s.append("  float fudged = ry;\n");
        s.append("  if (layerBuf.layers[idx].smeared != 0u) {\n");
        s.append("    double relYd = y - double(fy);\n");
        s.append("    fudged = float(relYd - fudgeY(py, relYd, layerBuf.layers[idx].fudge));\n");
        s.append("  }\n");
        s.append("  uint x0 = permAt(idx, fx);\n");
        s.append("  uint x1 = permAt(idx, fx + 1);\n");
        s.append("  uint xy00 = permAt(idx, int(x0) + fy);\n");
        s.append("  uint xy01 = permAt(idx, int(x0) + fy + 1);\n");
        s.append("  uint xy10 = permAt(idx, int(x1) + fy);\n");
        s.append("  uint xy11 = permAt(idx, int(x1) + fy + 1);\n");
        s.append("  float rx1 = fsub(rx, 1.0);\n");
        s.append("  float ry1 = fsub(fudged, 1.0);\n");
        s.append("  float rz1 = fsub(rz, 1.0);\n");
        s.append("  float d000 = gradDot(permAt(idx, int(xy00) + fz), rx, fudged, rz);\n");
        s.append("  float d100 = gradDot(permAt(idx, int(xy10) + fz), rx1, fudged, rz);\n");
        s.append("  float d010 = gradDot(permAt(idx, int(xy01) + fz), rx, ry1, rz);\n");
        s.append("  float d110 = gradDot(permAt(idx, int(xy11) + fz), rx1, ry1, rz);\n");
        s.append("  float d001 = gradDot(permAt(idx, int(xy00) + fz + 1), rx, fudged, rz1);\n");
        s.append("  float d101 = gradDot(permAt(idx, int(xy10) + fz + 1), rx1, fudged, rz1);\n");
        s.append("  float d011 = gradDot(permAt(idx, int(xy01) + fz + 1), rx, ry1, rz1);\n");
        s.append("  float d111 = gradDot(permAt(idx, int(xy11) + fz + 1), rx1, ry1, rz1);\n");
        s.append("  return lerp3(smoothstepf(rx), smoothstepf(ry), smoothstepf(rz),\n");
        s.append("      d000, d100, d010, d110, d001, d101, d011, d111);\n");
        s.append("}\n");
        s.append("float noiseStackBulk(uint base, uint count, double xzScale, double yScale, float amplitude,\n");
        s.append("    int bx, int by, int bz) {\n");
        s.append("  float value = 0.0;\n");
        s.append("  for (uint i = 0u; i < count; i++) {\n");
        s.append("    uint idx = base + i;\n");
        s.append("    float amp = fmul(amplitude, layerBuf.layers[idx].amp);\n");
        s.append("    double sx = xzScale * layerBuf.layers[idx].freq;\n");
        s.append("    double sy = yScale * layerBuf.layers[idx].freq;\n");
        s.append("    value = fadd(value, perlinBulk(idx, bx, by, bz, sx, sy, amp));\n");
        s.append("  }\n");
        s.append("  return value;\n");
        s.append("}\n");
        s.append("float noiseStackPoint(uint base, uint count, double x, double y, double z) {\n");
        s.append("  float value = 0.0;\n");
        s.append("  for (uint i = 0u; i < count; i++) {\n");
        s.append("    uint idx = base + i;\n");
        s.append("    double f = layerBuf.layers[idx].freq;\n");
        s.append("    value = fadd(value, fmul(layerBuf.layers[idx].amp, perlinPoint(idx, x * f, y * f, z * f)));\n");
        s.append("  }\n");
        s.append("  return value;\n");
        s.append("}\n");
        s.append("float linearExtend(float splineInput, float location, float value, float derivative) {\n");
        s.append("  return derivative == 0.0 ? value : fadd(value, fmul(derivative, fsub(splineInput, location)));\n");
        s.append("}\n");
    }

    private static void sliceFunctions(StringBuilder s, List<DensityGraph26.Node> order,
                                        Map<DensityGraph26.Node, Integer> ids,
                                        Map<Noise, int[]> ranges) {
        for (DensityGraph26.Node slice : order) {
            if (slice.kind != DensityGraph26.Kind.SLICE) continue;
            s.append("float slice").append(ids.get(slice)).append("(int x, int y, int z);\n");
        }
        for (DensityGraph26.Node slice : order) {
            if (slice.kind != DensityGraph26.Kind.SLICE) continue;
            s.append("float slice").append(ids.get(slice)).append("(int x, int y, int z) {\n  ")
                    .append(switch (slice.i0) { case 0 -> "x"; case 1 -> "y"; default -> "z"; })
                    .append(" = ").append(slice.i1).append(";\n");
            List<DensityGraph26.Node> subtree = new ArrayList<>();
            collectSliceInput(slice.in.get(0), subtree, Collections.newSetFromMap(new IdentityHashMap<>()));
            // Reuse exactly the ordinary node expressions; nested slices call
            // helpers with local coordinates, so shared DAG nodes cannot leak
            // values from outside this coordinate scope.
            new LazyEmitter(s, order, ids, ranges, List.of(slice.in.get(0))).emit();
            s.append("  return n").append(ids.get(slice.in.get(0))).append(";\n}\n");
        }
    }

    private static void collectSliceInput(DensityGraph26.Node node, List<DensityGraph26.Node> order,
                                          Set<DensityGraph26.Node> seen) {
        if (!seen.add(node)) return;
        if (node.kind != DensityGraph26.Kind.SLICE) {
            for (DensityGraph26.Node child : LazyEmitter.dependencies(node)) collectSliceInput(child, order, seen);
        }
        if (node.kind == DensityGraph26.Kind.INTERPOLATED
                || node.kind == DensityGraph26.Kind.BLENDED_NOISE
                || node.kind == DensityGraph26.Kind.FIND_TOP_SURFACE) {
            throw new UnsupportedOperationException("unsupported slice input " + node.kind);
        }
        order.add(node);
    }

    private static void splineFunctions(StringBuilder s, List<DensityGraph26.Node> order,
                                        Map<DensityGraph26.Node, Integer> ids) {
        for (DensityGraph26.Node node : order) {
            if (node.kind != DensityGraph26.Kind.SPLINE
                    || node.spline instanceof DensityGraph26.SplineConstant) {
                continue;
            }
            final int id = ids.get(node);
            final List<DensityGraph26.SplineMultipoint> parts = new ArrayList<>();
            final Map<DensityGraph26.SplineMultipoint, Integer> partIndex = new IdentityHashMap<>();
            collectParts(node.spline, parts, partIndex);
            final List<DensityGraph26.Node> coordinates = splineCoordinates(node.spline);
            final Map<DensityGraph26.Node, Integer> coordinateIndex = new IdentityHashMap<>();
            for (int i = 0; i < coordinates.size(); i++) {
                coordinateIndex.put(coordinates.get(i), i);
            }
            final String params = parameters(coordinates.size());
            final String args = arguments(coordinates.size());

            for (int p = 0; p < parts.size(); p++) {
                s.append("float spline").append(id).append("_p").append(p)
                        .append("(").append(params).append(");\n");
            }
            for (int p = 0; p < parts.size(); p++) {
                final DensityGraph26.SplineMultipoint part = parts.get(p);
                final float[] locations = part.locations();
                final float[] derivatives = part.derivatives();
                final DensityGraph26.SplineTree[] values = part.values();
                final int n = locations.length;
                final int inputIndex = coordinateIndex.get(part.coordinate());
                s.append("float spline").append(id).append("_p").append(p)
                        .append("(").append(params).append(") {\n");
                s.append("  float splineInput = c").append(inputIndex).append(";\n");
                array(s, "L", locations);
                array(s, "D", derivatives);
                s.append("  float V[").append(n).append("] = float[").append(n).append("](");
                for (int i = 0; i < n; i++) {
                    if (i > 0) {
                        s.append(", ");
                    }
                    s.append(splineValue(values[i], id, partIndex, args));
                }
                s.append(");\n");
                s.append("  int start = ").append(n - 1).append(";\n");
                s.append("  for (int i = 0; i < ").append(n).append("; i++) {\n");
                s.append("    if (splineInput < L[i]) { start = i - 1; break; }\n");
                s.append("  }\n");
                s.append("  if (start < 0) return linearExtend(splineInput, L[0], V[0], D[0]);\n");
                s.append("  if (start == ").append(n - 1).append(") return linearExtend(splineInput, L[")
                        .append(n - 1).append("], V[").append(n - 1).append("], D[").append(n - 1)
                        .append("]);\n");
                s.append("  float x1 = L[start];\n");
                s.append("  float x2 = L[start + 1];\n");
                s.append("  float t = fdiv(fsub(splineInput, x1), fsub(x2, x1));\n");
                s.append("  float y1 = V[start];\n");
                s.append("  float y2 = V[start + 1];\n");
                s.append("  float d1 = D[start];\n");
                s.append("  float d2 = D[start + 1];\n");
                s.append("  float dx = fsub(x2, x1);\n");
                s.append("  float a = fsub(fmul(d1, dx), fsub(y2, y1));\n");
                s.append("  float b = fadd(fmul(-d2, dx), fsub(y2, y1));\n");
                s.append("  return fadd(lerpf(t, y1, y2), fmul(fmul(t, fsub(1.0, t)), lerpf(t, a, b)));\n");
                s.append("}\n");
            }
            s.append("float spline").append(id).append("(").append(params).append(") {\n");
            s.append("  return spline").append(id).append("_p0(").append(args).append(");\n");
            s.append("}\n");
        }
    }

    private static void array(StringBuilder s, String name, float[] values) {
        s.append("  float ").append(name).append("[").append(values.length).append("] = float[")
                .append(values.length).append("](");
        for (int i = 0; i < values.length; i++) {
            if (i > 0) {
                s.append(", ");
            }
            s.append(flt(values[i]));
        }
        s.append(");\n");
    }

    private static String splineValue(DensityGraph26.SplineTree value, int id,
                                      Map<DensityGraph26.SplineMultipoint, Integer> partIndex,
                                      String args) {
        if (value instanceof DensityGraph26.SplineConstant constant) {
            return flt(constant.value());
        }
        return "spline" + id + "_p" + partIndex.get((DensityGraph26.SplineMultipoint) value)
                + "(" + args + ")";
    }

    private static void collectParts(DensityGraph26.SplineTree tree,
                                     List<DensityGraph26.SplineMultipoint> parts,
                                     Map<DensityGraph26.SplineMultipoint, Integer> index) {
        if (tree instanceof DensityGraph26.SplineMultipoint multipoint) {
            index.put(multipoint, parts.size());
            parts.add(multipoint);
            for (DensityGraph26.SplineTree value : multipoint.values()) {
                collectParts(value, parts, index);
            }
        }
    }

    private static List<DensityGraph26.Node> splineCoordinates(DensityGraph26.SplineTree tree) {
        List<DensityGraph26.Node> result = new ArrayList<>();
        Set<DensityGraph26.Node> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        collectCoordinates(tree, result, seen);
        return result;
    }

    private static void collectCoordinates(DensityGraph26.SplineTree tree,
                                           List<DensityGraph26.Node> out,
                                           Set<DensityGraph26.Node> seen) {
        if (tree instanceof DensityGraph26.SplineMultipoint multipoint) {
            if (seen.add(multipoint.coordinate())) {
                out.add(multipoint.coordinate());
            }
            for (DensityGraph26.SplineTree value : multipoint.values()) {
                collectCoordinates(value, out, seen);
            }
        }
    }

    private static String parameters(int count) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < count; i++) {
            if (i > 0) {
                b.append(", ");
            }
            b.append("float c").append(i);
        }
        return b.toString();
    }

    private static String arguments(int count) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < count; i++) {
            if (i > 0) {
                b.append(", ");
            }
            b.append('c').append(i);
        }
        return b.toString();
    }

    private static void emitNode(StringBuilder s, DensityGraph26.Node node,
                                 Map<DensityGraph26.Node, Integer> ids,
                                 Map<Noise, int[]> ranges) {
        emitNode(s, node, ids, ranges, null);
    }

    private static void emitNode(StringBuilder s, DensityGraph26.Node node,
                                 Map<DensityGraph26.Node, Integer> ids,
                                 Map<Noise, int[]> ranges,
                                 Map<DensityGraph26.Node, String> interpolationVars) {
        emitNode(s, node, ids, ranges, interpolationVars, true);
    }

    private static void emitNode(StringBuilder s, DensityGraph26.Node node,
                                 Map<DensityGraph26.Node, Integer> ids,
                                 Map<Noise, int[]> ranges,
                                 Map<DensityGraph26.Node, String> interpolationVars, boolean declare) {
        int id = ids.get(node);
        String out = (declare ? "float n" : "n") + id;
        switch (node.kind) {
            case CONSTANT ->
                    s.append("  ").append(out).append(" = ").append(flt(node.f0)).append(";\n");
            case IDENTITY ->
                    s.append("  ").append(out).append(" = n")
                            .append(ids.get(node.in.get(0))).append(";\n");
            case INTERPOLATED -> {
                String var = interpolationVars == null ? null : interpolationVars.get(node);
                if (interpolationVars != null && var == null) {
                    throw new UnsupportedOperationException("upper interpolation has no corner slot");
                }
                if (var != null) {
                    s.append("  ").append(out).append(" = ").append(var).append(";\n");
                } else {
                    s.append("  ").append(out).append(" = n")
                            .append(ids.get(node.in.get(0))).append(";\n");
                }
            }
            case ADD -> binary(s, out, node, ids, "fadd");
            case SUB -> binary(s, out, node, ids, "fsub");
            case MUL -> binary(s, out, node, ids, "fmul");
            case DIV -> binary(s, out, node, ids, "fdiv");
            case MIN -> binary(s, out, node, ids, "min");
            case MAX -> binary(s, out, node, ids, "max");
            case ABS -> s.append("  ").append(out).append(" = abs(n")
                    .append(ids.get(node.in.get(0))).append(");\n");
            case SQUARE -> {
                int in = ids.get(node.in.get(0));
                s.append("  ").append(out).append(" = fmul(n").append(in)
                        .append(", n").append(in).append(");\n");
            }
            case CUBE -> {
                int in = ids.get(node.in.get(0));
                s.append("  ").append(out).append(" = fmul(fmul(n").append(in)
                        .append(", n").append(in).append("), n").append(in).append(");\n");
            }
            case HALF_NEGATIVE -> {
                int in = ids.get(node.in.get(0));
                s.append("  ").append(out).append(" = n").append(in)
                        .append(" > 0.0 ? n").append(in).append(" : fmul(n").append(in).append(", 0.5);\n");
            }
            case QUARTER_NEGATIVE -> {
                int in = ids.get(node.in.get(0));
                s.append("  ").append(out).append(" = n").append(in)
                        .append(" > 0.0 ? n").append(in).append(" : fmul(n").append(in).append(", 0.25);\n");
            }
            case SQUEEZE -> {
                int in = ids.get(node.in.get(0));
                s.append("  float c").append(id).append(" = clampf(n").append(in)
                        .append(", -1.0, 1.0);\n");
                s.append("  ").append(out).append(" = fsub(fdiv(c").append(id)
                        .append(", 2.0), fdiv(fmul(fmul(c").append(id).append(", c").append(id)
                        .append("), c").append(id).append("), 24.0));\n");
            }
            case CLAMP -> s.append("  ").append(out).append(" = clampf(n")
                    .append(ids.get(node.in.get(0))).append(", ").append(flt(node.f0))
                    .append(", ").append(flt(node.f1)).append(");\n");
            case RANGE_CHOICE -> s.append("  ").append(out).append(" = (n")
                    .append(ids.get(node.in.get(0))).append(" >= ").append(flt(node.f0))
                    .append(" && n").append(ids.get(node.in.get(0))).append(" < ").append(flt(node.f1))
                    .append(") ? n").append(ids.get(node.in.get(1))).append(" : n")
                    .append(ids.get(node.in.get(2))).append(";\n");
            case LERP -> {
                int alpha = ids.get(node.in.get(0));
                int first = ids.get(node.in.get(1));
                int second = ids.get(node.in.get(2));
                s.append("  float a").append(id).append(" = n").append(alpha).append(";\n");
                s.append("  ").append(out).append(" = a").append(id)
                        .append(" == 0.0 ? n").append(first).append(" : (a").append(id)
                        .append(" == 1.0 ? n").append(second).append(" : lerpf(a").append(id)
                        .append(", n").append(first).append(", n").append(second).append("));\n");
            }
            case INTERVAL_SELECT -> {
                int input = ids.get(node.in.get(0));
                String tail = "n" + ids.get(node.in.get(node.in.size() - 1));
                for (int i = node.numbers.length - 1; i >= 0; i--) {
                    tail = "(n" + input + " < " + flt(node.numbers[i]) + ") ? n"
                            + ids.get(node.in.get(i + 1)) + " : (" + tail + ")";
                }
                s.append("  ").append(out).append(" = ").append(tail).append(";\n");
            }
            case SPLINE -> {
                if (node.spline instanceof DensityGraph26.SplineConstant constant) {
                    s.append("  ").append(out).append(" = ").append(flt(constant.value())).append(";\n");
                } else {
                    List<DensityGraph26.Node> coordinates = splineCoordinates(node.spline);
                    StringBuilder call = new StringBuilder("spline").append(id).append("(");
                    for (int i = 0; i < coordinates.size(); i++) {
                        if (i > 0) {
                            call.append(", ");
                        }
                        call.append("n").append(ids.get(coordinates.get(i)));
                    }
                    call.append(")");
                    s.append("  ").append(out).append(" = ").append(call).append(";\n");
                }
            }
            case SLICE -> s.append("  ").append(out).append(" = slice").append(id)
                    .append("(x, y, z);\n");
            case NOISE -> {
                int[] range = ranges.get(node.noise);
                if (!node.shifted && !node.pointSampling) {
                    s.append("  ").append(out).append(" = noiseStackBulk(").append(range[0])
                            .append("u, ").append(range[1]).append("u, ").append(dbl(node.d0))
                            .append(", ").append(dbl(node.d1)).append(", 1.0, x, y, z);\n");
                } else {
                    s.append("  double sx").append(id).append(" = double(x) * ").append(dbl(node.d0))
                            .append(" + double(n").append(ids.get(node.in.get(0))).append(");\n");
                    s.append("  double sy").append(id).append(" = double(y) * ").append(dbl(node.d1))
                            .append(" + double(n").append(ids.get(node.in.get(1))).append(");\n");
                    s.append("  double sz").append(id).append(" = double(z) * ").append(dbl(node.d0))
                            .append(" + double(n").append(ids.get(node.in.get(2))).append(");\n");
                    s.append("  ").append(out).append(" = noiseStackPoint(").append(range[0])
                            .append("u, ").append(range[1]).append("u, sx").append(id).append(", sy")
                            .append(id).append(", sz").append(id).append(");\n");
                }
            }
            case SHIFT, SHIFT_A, SHIFT_B -> {
                int[] range = ranges.get(node.noise);
                if (node.pointSampling) {
                    final String coordinates = switch (node.kind) {
                        case SHIFT -> "double(x) * 0.25, double(y) * 0.25, double(z) * 0.25";
                        case SHIFT_A -> "double(x) * 0.25, 0.0LF, double(z) * 0.25";
                        default -> "double(z) * 0.25, double(x) * 0.25, 0.0LF";
                    };
                    s.append("  ").append(out).append(" = fmul(4.0, noiseStackPoint(")
                            .append(range[0]).append("u, ").append(range[1]).append("u, ")
                            .append(coordinates).append("));\n");
                } else if (node.kind == DensityGraph26.Kind.SHIFT_B) {
                    s.append("  ").append(out).append(" = noiseStackBulk(")
                            .append(range[0]).append("u, ").append(range[1])
                            .append("u, 0.25, 0.25, 4.0, z, x, 0);\n");
                } else {
                    s.append("  ").append(out).append(" = fmul(4.0, noiseStackBulk(")
                            .append(range[0]).append("u, ").append(range[1])
                            .append(node.kind == DensityGraph26.Kind.SHIFT_A
                                    ? "u, 0.25, 0.0, 1.0, x, y, z));\n"
                                    : "u, 0.25, 0.25, 1.0, x, y, z));\n");
                }
            }
            case GRADIENT -> {
                String coordinate = switch (node.i0) {
                    case 0 -> "x";
                    case 1 -> "y";
                    default -> "z";
                };
                s.append("  int g").append(id).append(" = clamp(").append(coordinate).append(", ")
                        .append(node.i1).append(", ").append(node.i2).append(") - ")
                        .append(node.i3).append(";\n");
                s.append("  ").append(out).append(" = fadd(").append(flt(node.f0))
                        .append(", fmul(float(g").append(id).append("), ").append(flt(node.f1))
                        .append("));\n");
            }
            case BLENDED_NOISE -> {
                int[] min = ranges.get(node.minNoise);
                int[] max = ranges.get(node.maxNoise);
                int[] main = ranges.get(node.mainNoise);
                s.append("  float bm").append(id).append(" = noiseStackBulk(").append(min[0])
                        .append("u, ").append(min[1]).append("u, ").append(dbl(node.bXz))
                        .append(", ").append(dbl(node.bY)).append(", 1.0, x, y, z);\n");
                s.append("  float bM").append(id).append(" = noiseStackBulk(").append(max[0])
                        .append("u, ").append(max[1]).append("u, ").append(dbl(node.bXz))
                        .append(", ").append(dbl(node.bY)).append(", 1.0, x, y, z);\n");
                s.append("  float bC").append(id).append(" = noiseStackBulk(").append(main[0])
                        .append("u, ").append(main[1]).append("u, ").append(dbl(node.bXzMain))
                        .append(", ").append(dbl(node.bYMain)).append(", 1.0, x, y, z);\n");
                s.append("  float ba").append(id).append(" = clampf(fadd(bC").append(id)
                        .append(", 0.5), 0.0, 1.0);\n");
                s.append("  ").append(out).append(" = ba").append(id).append(" == 0.0 ? bm")
                        .append(id).append(" : (ba").append(id).append(" == 1.0 ? bM").append(id)
                        .append(" : lerpf(ba").append(id).append(", bm").append(id).append(", bM")
                        .append(id).append("));\n");
            }
            default -> throw new IllegalStateException("unhandled node " + node.kind);
        }
    }

    private static void binary(StringBuilder s, String out, DensityGraph26.Node node,
                               Map<DensityGraph26.Node, Integer> ids, String function) {
        s.append("  ").append(out).append(" = ").append(function).append("(n")
                .append(ids.get(node.in.get(0))).append(", n").append(ids.get(node.in.get(1)))
                .append(");\n");
    }

    private static String dbl(double value) {
        return Double.toString(value) + "lf";
    }

    private static String flt(float value) {
        return "uintBitsToFloat(0x" + Integer.toHexString(Float.floatToRawIntBits(value)) + "u)";
    }
}
