// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker.gpu;

import net.minecraft.world.level.levelgen.synth.BlendedNoise;
import net.minecraft.world.level.levelgen.synth.ImprovedNoise;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;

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
 * Compiles the 26.2 explicit density graph into a Vulkan compute shader.
 *
 * <p>26.2's interpolation is {@code Mth.lerp3} over the eight cell corners, so
 * the streaming kernel evaluates the interpolation inputs at exact lattice
 * points and replays the Y ramp per block. Interpolation nodes are leaves here;
 * the non-linear graph above them is emitted per block. {@code flat_cache}
 * nodes are Y-invariant by contract and are evaluated once per column at
 * y=0 on the 4-block lattice, exactly like vanilla's cache fill.</p>
 *
 * <p>Noise leaf arithmetic mirrors {@code NormalNoise.getValue}: two Perlin
 * halves, the {@code 1.0181268882175227} coordinate offset for the second half
 * and per-octave amplitude/value factors. Blended noise mirrors
 * {@code BlendedNoise.compute} op for op. Float arithmetic uses {@code precise}
 * helpers; noise coordinates stay double.</p>
 */
final class GlslGenerator262 {

    record Kernel(String glsl, byte[] layerBytes, int layerCount, int nodeCount,
                  List<DensityGraph262.Node> nodes) {
    }

    /**
     * Banded-scan kernels that share one layer buffer: a per-column prepass for
     * flat-cache values, the corner kernel for the interpolation fillers, and
     * the number of cached values per column. {@code columnGlsl} is null when
     * the graph has no flat caches, in which case the corner kernel is used
     * alone.
     */
    record ColumnKernel(String columnGlsl, String cornerGlsl, byte[] layerBytes,
                        int valuesPerColumn, int flatBase, int rootCount, int nodeCount,
                        int layerCount) {
    }

    /**
     * One Perlin octave: offsets, its coordinate factor/value factor and the
     * permutation table. Blended-noise octaves leave factor/value/amp at 1.
     */
    record LayerData(double ox, double oy, double oz, double factor, double valueFactor,
                     float amplitude, boolean present, int[] perms) {
    }

    record NoiseInfo(int baseA, int countA, int baseB, int countB, float valueFactor) {
    }

    private static final int LAYER_BYTES = 1080;
    private static final double NOISE_OFFSET = 1.0181268882175227;

    private GlslGenerator262() {
    }

    static Kernel generateStreamingScan(List<DensityGraph262.Node> interpolations,
                                        DensityGraph262.Node root) {
        return generateStreaming(interpolations, root, 1);
    }

    static Kernel generateStreamingLaneScan(List<DensityGraph262.Node> interpolations,
                                            DensityGraph262.Node root, int lanes) {
        return generateStreaming(interpolations, root, lanes);
    }

    private static Kernel generateStreaming(List<DensityGraph262.Node> interpolations,
                                            DensityGraph262.Node root, int lanes) {
        List<DensityGraph262.Node> roots = interpolations.stream().map(n -> n.in.get(0)).toList();
        List<DensityGraph262.Node> allFlats = new ArrayList<>();
        collectFlatRoots(root, allFlats, Collections.newSetFromMap(new IdentityHashMap<>()));
        List<DensityGraph262.Node> allRoots = new ArrayList<>(roots);
        for (DensityGraph262.Node flat : allFlats) {
            allRoots.add(flat.in.get(0));
        }
        List<DensityGraph262.Node> order = new ArrayList<>();
        Map<DensityGraph262.Node, Integer> orderIds = new IdentityHashMap<>();
        for (DensityGraph262.Node rootNode : allRoots) {
            collect(rootNode, order, orderIds);
        }
        if (order.stream().anyMatch(node -> node.kind == DensityGraph262.Kind.INTERPOLATED)) {
            throw new UnsupportedOperationException("streaming filler contains nested interpolation");
        }
        Map<DensityGraph262.Node, Integer> ids = new IdentityHashMap<>();
        for (int i = 0; i < order.size(); i++) ids.put(order.get(i), i);
        Set<DensityGraph262.Node> invariant = yInvariantNodes(order);
        Set<DensityGraph262.Node> frontier = Collections.newSetFromMap(new IdentityHashMap<>());
        for (DensityGraph262.Node node : order) {
            if (invariant.contains(node)) continue;
            for (DensityGraph262.Node dependency : LazyEmitter.dependencies(node)) {
                if (invariant.contains(dependency)
                        && dependency.kind != DensityGraph262.Kind.CONSTANT
                        && dependency.kind != DensityGraph262.Kind.FLAT_CACHE) {
                    frontier.add(dependency);
                }
            }
        }
        for (DensityGraph262.Node node : allRoots) {
            if (invariant.contains(node) && node.kind != DensityGraph262.Kind.CONSTANT
                    && node.kind != DensityGraph262.Kind.FLAT_CACHE) {
                frontier.add(node);
            }
        }
        List<DensityGraph262.Node> cached = order.stream().filter(frontier::contains).toList();
        Map<NormalNoise, NoiseInfo> noises = new IdentityHashMap<>();
        Map<DensityGraph262.BlendedRef, int[]> blended = new IdentityHashMap<>();
        List<LayerData> layers = new ArrayList<>();
        for (DensityGraph262.Node node : order) {
            switch (node.kind) {
                case NOISE, SHIFT, SHIFT_A, SHIFT_B, SHIFTED_NOISE ->
                        registerNormalNoise(node.noise, noises, layers);
                case BLENDED_NOISE -> registerBlended(node.blended, blended, layers);
                default -> {
                }
            }
        }

        List<DensityGraph262.Node> upper = new ArrayList<>();
        Map<DensityGraph262.Node, Integer> upperIds = new IdentityHashMap<>();
        collectUpper(root, upper, upperIds);
        List<DensityGraph262.Node> flatList = allFlats;
        Map<DensityGraph262.Node, String> interpolationVars = new IdentityHashMap<>();
        Map<DensityGraph262.Node, String> flatVars = new IdentityHashMap<>();
        for (int r = 0; r < interpolations.size(); r++) {
            interpolationVars.put(interpolations.get(r), "values.v" + r);
        }
        for (int f = 0; f < flatList.size(); f++) {
            flatVars.put(flatList.get(f), "flats.f" + f);
        }

        StringBuilder s = new StringBuilder(65_536);
        header(s);
        splineFunctions(s, order, ids);
        Map<DensityGraph262.Node, String> external = new IdentityHashMap<>();
        for (int i = 0; i < cached.size(); i++) {
            external.put(cached.get(i), "cv" + i);
        }
        final String cachedArgs = cachedArgs(cached.size());
        final String cachedParams = cachedParams(cached.size());
        for (DensityGraph262.Node flat : flatList) {
            s.append("float flat").append(ids.get(flat)).append("(int x, int z")
                    .append(cachedParams).append(");\n");
        }
        for (DensityGraph262.Node flat : flatList) {
            external.put(flat, "flat" + ids.get(flat) + "(x, z" + cachedArgs + ")");
        }
        for (DensityGraph262.Node flat : flatList) {
            final int flatId = ids.get(flat);
            s.append("float flat").append(flatId).append("(int x, int z")
                    .append(cachedParams).append(") {\n");
            s.append("  int y = 0;\n");
            s.append("  x &= ~3;\n  z &= ~3;\n");
            new LazyEmitter(s, order, ids, noises, blended, List.of(flat.in.get(0)), external).emit();
            s.append("  return n").append(ids.get(flat.in.get(0))).append(";\n}\n");
        }
        s.append("struct Corners {\n");
        for (int r = 0; r < roots.size(); r++) {
            s.append("  float v").append(r).append(";\n");
        }
        s.append("};\n");
        s.append("struct Flats {\n");
        for (int f = 0; f < flatList.size(); f++) {
            s.append("  float f").append(f).append(";\n");
        }
        if (flatList.isEmpty()) {
            s.append("  float pad;\n");
        }
        s.append("};\n");
        s.append("Corners sampleCorners(int x, int y, int z");
        for (int i = 0; i < cached.size(); i++) s.append(", float cv").append(i);
        s.append(") {\n");
        new LazyEmitter(s, order, ids, noises, blended, roots, external).emit();
        s.append("  Corners result;\n");
        for (int r = 0; r < roots.size(); r++) {
            s.append("  result.v").append(r).append(" = n")
                    .append(ids.get(roots.get(r))).append(";\n");
        }
        s.append("  return result;\n}\n");
        s.append("Flats sampleFlats(int x, int z");
        for (int i = 0; i < cached.size(); i++) s.append(", float cv").append(i);
        s.append(") {\n");
        s.append("  Flats result;\n");
        for (int f = 0; f < flatList.size(); f++) {
            s.append("  result.f").append(f).append(" = flat")
                    .append(ids.get(flatList.get(f)))
                    .append("(x, z").append(cachedArgs).append(");\n");
        }
        s.append("  return result;\n}\n");
        s.append("float sampleUpper(int x, int y, int z, Corners values, Flats flats) {\n");
        Map<DensityGraph262.Node, String> upperVars = new IdentityHashMap<>();
        upperVars.putAll(interpolationVars);
        upperVars.putAll(flatVars);
        for (DensityGraph262.Node node : upper) {
            emitNode(s, node, upperIds, noises, blended, upperVars);
        }
        s.append("  return n").append(upperIds.get(root)).append(";\n}\n");
        if (lanes > 1) {
            if (lanes > 64 || 64 % lanes != 0) {
                throw new IllegalArgumentException("unsupported lane count " + lanes);
            }
            s.append("shared int laneHeights[64];\nshared int laneUncertain[64];\n");
        }
        emitStreamingMain(s, order, ids, noises, blended, roots, cached, flatList, lanes);
        return new Kernel(s.toString(), layerBytes(layers), layers.size(), order.size(), order);
    }

    private static Map<DensityGraph262.Node, String> mainExternal(
            Map<DensityGraph262.Node, Integer> ids, List<DensityGraph262.Node> cached,
            List<DensityGraph262.Node> flatList) {
        StringBuilder args = new StringBuilder();
        for (DensityGraph262.Node node : cached) {
            args.append(", n").append(ids.get(node));
        }
        Map<DensityGraph262.Node, String> external = new IdentityHashMap<>();
        for (DensityGraph262.Node flat : flatList) {
            external.put(flat, "flat" + ids.get(flat) + "(x, z" + args + ")");
        }
        return external;
    }

    private static String cachedParams(int count) {
        StringBuilder params = new StringBuilder();
        for (int i = 0; i < count; i++) params.append(", float cv").append(i);
        return params.toString();
    }

    private static String cachedArgs(int count) {
        StringBuilder args = new StringBuilder();
        for (int i = 0; i < count; i++) args.append(", cv").append(i);
        return args.toString();
    }

    private static void emitStreamingMain(StringBuilder s, List<DensityGraph262.Node> order,
                                          Map<DensityGraph262.Node, Integer> ids,
                                          Map<NormalNoise, NoiseInfo> noises,
                                          Map<DensityGraph262.BlendedRef, int[]> blended,
                                          List<DensityGraph262.Node> roots,
                                          List<DensityGraph262.Node> cached,
                                          List<DensityGraph262.Node> flatList, int lanes) {
        final StringBuilder args = new StringBuilder();
        for (DensityGraph262.Node node : cached) args.append(", n").append(ids.get(node));
        s.append("void main() {\n");
        if (lanes == 1) {
            s.append("  uint i = gl_GlobalInvocationID.x;\n");
            s.append("  if (i >= uint(inBuf.pos[6])) return;\n");
            s.append("  int pts = int(inBuf.pos[2]);\n");
            s.append("  bool rowMajor = inBuf.pos[7] != 0.0;\n");
            s.append("  int x = int(inBuf.pos[0]) + int(rowMajor ? i % uint(pts) : i / uint(pts)) * int(inBuf.pos[3]);\n");
            s.append("  int z = int(inBuf.pos[1]) + int(rowMajor ? i / uint(pts) : i % uint(pts)) * int(inBuf.pos[3]);\n");
            s.append("  int minY = int(inBuf.pos[4]);\n");
            s.append("  int top = int(inBuf.pos[5]);\n");
            s.append("  int y = top & ~7;\n");
            s.append("  int uncertainY = int(0x80000000u);\n");
            new LazyEmitter(s, order, ids, noises, blended, cached,
                    mainExternal(ids, cached, flatList)).emit();
            s.append("  Flats flats = sampleFlats(x, z").append(args).append(");\n");
            s.append("  Corners hi = sampleCorners(x, y + 8, z").append(args).append(");\n");
            s.append("  for (int base = y; top >= minY; base -= 8) {\n");
            s.append("    Corners lo = sampleCorners(x, base, z").append(args).append(");\n");
            s.append("    int bottom = max(minY, base);\n");
            s.append("    for (int yy = top; yy >= bottom; yy--) {\n");
            s.append("      Corners values = lo;\n");
            s.append("      int k = yy - base;\n");
            s.append("      if (k > 0) {\n");
            for (int r = 0; r < roots.size(); r++) {
                s.append("        float a").append(r).append(" = fmul(float(k), 0.125);\n");
                s.append("        values.v").append(r).append(" = lerpf(a").append(r)
                        .append(", lo.v").append(r).append(", hi.v").append(r).append(");\n");
            }
            s.append("      }\n");
            s.append("      float density = sampleUpper(x, yy, z, values, flats);\n");
            s.append("      if (abs(density) < 0.0001 || isnan(density) || isinf(density)) uncertainY = max(uncertainY, yy);\n");
            s.append("      if (density > 0.0) {\n");
            s.append("        uint risk = uncertainY == int(0x80000000u) ? 0u : uint(uncertainY - minY + 1);\n");
            s.append("        outBuf.vals[i] = uint(yy - minY + 2) | (risk << 16);\n        return;\n      }\n");
            s.append("    }\n");
            s.append("    hi = lo;\n    top = base - 1;\n  }\n");
            s.append("  outBuf.vals[i] = uncertainY == int(0x80000000u) ? 0u : (uint(uncertainY - minY + 1) << 16);\n}\n");
            return;
        }
        s.append("  uint lid = gl_LocalInvocationID.x;\n");
        s.append("  uint column = gl_WorkGroupID.x * ").append(64 / lanes)
                .append("u + lid / ").append(lanes).append("u;\n");
        s.append("  int lane = int(lid % ").append(lanes).append("u);\n");
        s.append("  int result = int(0x80000000u);\n");
        s.append("  int uncertainY = int(0x80000000u);\n");
        s.append("  if (column < uint(inBuf.pos[6])) {\n");
        s.append("    int pts = int(inBuf.pos[2]);\n");
        s.append("    bool rowMajor = inBuf.pos[7] != 0.0;\n");
        s.append("    int x = int(inBuf.pos[0]) + int(rowMajor ? column % uint(pts) : column / uint(pts)) * int(inBuf.pos[3]);\n");
        s.append("    int z = int(inBuf.pos[1]) + int(rowMajor ? column / uint(pts) : column % uint(pts)) * int(inBuf.pos[3]);\n");
        s.append("    int minY = int(inBuf.pos[4]);\n");
        s.append("    int top = int(inBuf.pos[5]);\n");
        s.append("    int cellTop = top & ~7;\n");
        s.append("    int cellBottom = minY & ~7;\n");
        s.append("    int cells = (cellTop - cellBottom) / 8 + 1;\n");
        s.append("    int startCell = (cells * lane) / ").append(lanes).append(";\n");
        s.append("    int endCell = (cells * (lane + 1)) / ").append(lanes).append(";\n");
        s.append("    if (startCell < endCell) {\n");
        s.append("      int y = top & ~7;\n");
        new LazyEmitter(s, order, ids, noises, blended, cached,
                mainExternal(ids, cached, flatList)).emit();
        s.append("      Flats flats = sampleFlats(x, z").append(args).append(");\n");
        s.append("      int firstBase = cellTop - startCell * 8;\n");
        s.append("      Corners hi = sampleCorners(x, firstBase + 8, z").append(args).append(");\n");
        s.append("      for (int j = startCell; j < endCell && result == int(0x80000000u); j++) {\n");
        s.append("        int base = cellTop - j * 8;\n");
        s.append("        Corners lo = sampleCorners(x, base, z").append(args).append(");\n");
        s.append("        int blockTop = (j == startCell && base == cellTop) ? top : (base + 7);\n");
        s.append("        int blockBottom = (j == endCell - 1) ? max(minY, base) : base;\n");
        s.append("        for (int yy = blockTop; yy >= blockBottom; yy--) {\n");
        s.append("          Corners values = lo;\n");
        s.append("          int k = yy - base;\n");
        s.append("          if (k > 0) {\n");
        for (int r = 0; r < roots.size(); r++) {
            s.append("            float a").append(r).append(" = fmul(float(k), 0.125);\n");
            s.append("            values.v").append(r).append(" = lerpf(a").append(r)
                    .append(", lo.v").append(r).append(", hi.v").append(r).append(");\n");
        }
        s.append("          }\n");
        s.append("          float density = sampleUpper(x, yy, z, values, flats);\n");
        s.append("          if (abs(density) < 0.0001 || isnan(density) || isinf(density)) uncertainY = max(uncertainY, yy);\n");
        s.append("          if (density > 0.0) {\n");
        s.append("            result = yy + 1;\n            break;\n          }\n");
        s.append("        }\n");
        s.append("        hi = lo;\n      }\n    }\n  }\n");
        s.append("  laneHeights[lid] = result;\n");
        s.append("  laneUncertain[lid] = uncertainY;\n");
        s.append("  barrier();\n");
        s.append("  if (lane == 0 && column < uint(inBuf.pos[6])) {\n");
        s.append("    int best = int(0x80000000u);\n");
        s.append("    for (int j = 0; j < ").append(lanes).append("; j++) ");
        s.append("best = max(best, laneHeights[lid + uint(j)]);\n");
        s.append("    int riskY = int(0x80000000u);\n");
        s.append("    for (int j = 0; j < ").append(lanes).append("; j++) ");
        s.append("riskY = max(riskY, laneUncertain[lid + uint(j)]);\n");
        s.append("    bool uncertain = riskY != int(0x80000000u) && (best == int(0x80000000u) || riskY >= best - 1);\n");
        s.append("    int minY = int(inBuf.pos[4]);\n");
        s.append("    uint packed = best == int(0x80000000u) ? 0u : uint(best - minY + 1);\n");
        s.append("    outBuf.vals[column] = packed | (uncertain ? (uint(riskY - minY + 1) << 16) : 0u);\n  }\n}\n");
    }

    /** Conservative, bit-preserving invariance on the aligned corner lattice. */
    static Set<DensityGraph262.Node> yInvariantNodes(List<DensityGraph262.Node> order) {
        Set<DensityGraph262.Node> invariant = Collections.newSetFromMap(new IdentityHashMap<>());
        for (DensityGraph262.Node node : order) {
            boolean children = LazyEmitter.dependencies(node).stream().allMatch(invariant::contains);
            boolean independent = switch (node.kind) {
                case CONSTANT, SHIFT_A, SHIFT_B, FLAT_CACHE -> true;
                case NOISE, SHIFTED_NOISE -> node.d1 == 0.0 && children;
                case Y_GRADIENT, SHIFT, BLENDED_NOISE, INTERPOLATED, FIND_TOP_SURFACE -> false;
                default -> children;
            };
            if (independent) invariant.add(node);
        }
        return invariant;
    }

    /**
     * Outermost {@code flat_cache} nodes; their children are evaluated once per
     * column at (x, 0, z). A flat cache nested under another would be inlined
     * by the emitter, so only nodes not inside another one are collected.
     */
    private static void collectFlatRoots(DensityGraph262.Node node, List<DensityGraph262.Node> out,
                                         Set<DensityGraph262.Node> seen) {
        if (!seen.add(node)) {
            return;
        }
        if (node.kind == DensityGraph262.Kind.FLAT_CACHE) {
            out.add(node);
            // Continue through the child: a flat cache nested inside another
            // one still gets its own helper function.
        }
        for (DensityGraph262.Node child : LazyEmitter.dependencies(node)) {
            collectFlatRoots(child, out, seen);
        }
    }

    /**
     * Collects the graph from {@code root} down to (and including) the
     * interpolation and flat-cache nodes. Both are leaves here: their values
     * arrive as variables.
     */
    private static void collectUpper(DensityGraph262.Node node, List<DensityGraph262.Node> order,
                                     Map<DensityGraph262.Node, Integer> ids) {
        if (ids.containsKey(node)) {
            return;
        }
        if (node.kind == DensityGraph262.Kind.INTERPOLATED
                || node.kind == DensityGraph262.Kind.FLAT_CACHE) {
            ids.put(node, order.size());
            order.add(node);
            return;
        }
        switch (node.kind) {
            case CONSTANT, IDENTITY, AP2, CLAMP, MAPPED, RANGE_CHOICE, Y_GRADIENT,
                    SPLINE, INTERVAL_SELECT -> {
            }
            default -> throw new UnsupportedOperationException(
                    "upper graph node " + node.kind + " cannot be evaluated by the scan kernel");
        }
        for (DensityGraph262.Node child : node.in) {
            collectUpper(child, order, ids);
        }
        if (node.kind == DensityGraph262.Kind.SPLINE) {
            collectSplineUpper(node.spline, order, ids);
        }
        ids.put(node, order.size());
        order.add(node);
    }

    private static void collectSplineUpper(DensityGraph262.SplineTree tree,
                                           List<DensityGraph262.Node> order,
                                           Map<DensityGraph262.Node, Integer> ids) {
        if (tree instanceof DensityGraph262.SplineMultipoint multipoint) {
            collectUpper(multipoint.coordinate(), order, ids);
            for (DensityGraph262.SplineTree value : multipoint.values()) {
                collectSplineUpper(value, order, ids);
            }
        }
    }

    static Kernel generateMultiLazyUnbounded(List<DensityGraph262.Node> roots) {
        return generateMultiLazy(roots, 0);
    }

    static Kernel generateCornerGrid(List<DensityGraph262.Node> roots) {
        return generateMultiLazy(roots, 1);
    }

    static Kernel generateSurfaceGrid(DensityGraph262.Node root) {
        return generateMultiLazy(List.of(root), 2);
    }

    private static Kernel generateMultiLazy(List<DensityGraph262.Node> roots, int grid) {
        List<DensityGraph262.Node> order = new ArrayList<>();
        Map<DensityGraph262.Node, Integer> ids = new IdentityHashMap<>();
        for (DensityGraph262.Node root : roots) {
            collect(root, order, ids);
        }
        Map<NormalNoise, NoiseInfo> noises = new IdentityHashMap<>();
        Map<DensityGraph262.BlendedRef, int[]> blended = new IdentityHashMap<>();
        List<LayerData> layers = new ArrayList<>();
        for (DensityGraph262.Node node : order) {
            switch (node.kind) {
                case NOISE, SHIFT, SHIFT_A, SHIFT_B, SHIFTED_NOISE ->
                        registerNormalNoise(node.noise, noises, layers);
                case BLENDED_NOISE -> registerBlended(node.blended, blended, layers);
                default -> {
                }
            }
        }
        StringBuilder s = new StringBuilder(65_536);
        header(s, false);
        if (grid == 2) s.append("bool surfaceUncertain;\n");
        splineFunctions(s, order, ids);
        List<DensityGraph262.Node> flats = new ArrayList<>();
        Set<DensityGraph262.Node> seenFlats = Collections.newSetFromMap(new IdentityHashMap<>());
        for (DensityGraph262.Node rootNode : roots) {
            collectFlatRoots(rootNode, flats, seenFlats);
        }
        Map<DensityGraph262.Node, String> flatExternal = new IdentityHashMap<>();
        if (grid == 2) {
            for (DensityGraph262.Node node : order) {
                if (node.kind == DensityGraph262.Kind.FIND_TOP_SURFACE) {
                    s.append("float surface").append(ids.get(node)).append("(int x, int y, int z);\n");
                    flatExternal.put(node, "surface" + ids.get(node) + "(x, y, z)");
                }
            }
            for (DensityGraph262.Node node : order) {
                if (node.kind != DensityGraph262.Kind.FIND_TOP_SURFACE) continue;
                s.append("float surface").append(ids.get(node)).append("(int x, int y, int z) {\n");
                new LazyEmitter(s, order, ids, noises, blended, List.of(node.in.get(1)), flatExternal).emit();
                s.append("  float bound = n").append(ids.get(node.in.get(1))).append(";\n");
                final int lower = (int) node.numbers[0];
                final int step = (int) node.numbers[1];
                s.append("  float quotient = fdiv(bound, ").append(step).append(".0);\n");
                s.append("  surfaceUncertain = surfaceUncertain || isnan(bound) || isinf(bound)")
                        .append(" || abs(quotient - round(quotient)) < 0.00001;\n");
                s.append("  int top = int(floor(quotient)) * ").append(step).append(";\n");
                s.append("  if (top <= ").append(lower).append(") return ").append(lower).append(".0;\n");
                s.append("  for (y = top; y >= ").append(lower).append("; y -= ").append(step).append(") {\n");
                new LazyEmitter(s, order, ids, noises, blended, List.of(node.in.get(0)), flatExternal).emit();
                s.append("    float density = n").append(ids.get(node.in.get(0))).append(";\n");
                s.append("    surfaceUncertain = surfaceUncertain || abs(density) < 0.0001 || isnan(density) || isinf(density);\n");
                s.append("    if (density > 0.0) return float(y);\n  }\n");
                s.append("  return ").append(lower).append(".0;\n}\n");
            }
        }
        for (DensityGraph262.Node flat : flats) {
            s.append("float flat").append(ids.get(flat)).append("(int x, int z);\n");
        }
        for (DensityGraph262.Node flat : flats) {
            flatExternal.put(flat, "flat" + ids.get(flat) + "(x, z)");
        }
        for (DensityGraph262.Node flat : flats) {
            s.append("float flat").append(ids.get(flat)).append("(int x, int z) {\n");
            s.append("  int y = 0;\n");
            s.append("  x &= ~3;\n  z &= ~3;\n");
            new LazyEmitter(s, order, ids, noises, blended, List.of(flat.in.get(0)),
                    flatExternal).emit();
            s.append("  return n").append(ids.get(flat.in.get(0))).append(";\n}\n");
        }
        s.append("void main() {\n");
        s.append("  uint i = gl_GlobalInvocationID.x;\n");
        if (grid == 2) {
            s.append("  if (i >= uint(inBuf.pos[0])) return;\n");
            s.append("  int width = int(inBuf.pos[3]);\n");
            s.append("  int x = int(inBuf.pos[1]) + (int(i) % width) * int(inBuf.pos[4]);\n");
            s.append("  int y = 0;\n");
            s.append("  int z = int(inBuf.pos[2]) + (int(i) / width) * int(inBuf.pos[4]);\n");
            s.append("  surfaceUncertain = false;\n");
        } else if (grid == 1) {
            s.append("  if (i >= uint(inBuf.pos[0])) return;\n");
            s.append("  int levels = int(inBuf.pos[1]);\n");
            s.append("  int xCount = int(inBuf.pos[2]);\n");
            s.append("  int column = int(i) / levels;\n");
            s.append("  int x = int(inBuf.pos[5 + column % xCount]);\n");
            s.append("  int y = int(inBuf.pos[4]) + (int(i) % levels) * 8;\n");
            s.append("  int z = int(inBuf.pos[5 + xCount + column / xCount]);\n");
        } else {
            s.append("  if (i * 3u + 2u >= uint(inBuf.pos.length())) return;\n");
            s.append("  int x = int(inBuf.pos[i * 3u]);\n");
            s.append("  int y = int(inBuf.pos[i * 3u + 1u]);\n");
            s.append("  int z = int(inBuf.pos[i * 3u + 2u]);\n");
        }
        new LazyEmitter(s, order, ids, noises, blended, roots, flatExternal).emit();
        if (grid == 2) {
            s.append("  outBuf.vals[i * 2u] = n").append(ids.get(roots.get(0))).append(";\n");
            s.append("  outBuf.vals[i * 2u + 1u] = surfaceUncertain ? 1.0 : 0.0;\n");
        } else {
            for (int rootIndex = 0; rootIndex < roots.size(); rootIndex++) {
                s.append("  outBuf.vals[i * ").append(roots.size()).append("u + ")
                        .append(rootIndex).append("u] = n")
                        .append(ids.get(roots.get(rootIndex))).append(";\n");
            }
        }
        s.append("}\n");
        return new Kernel(s.toString(), layerBytes(layers), layers.size(), order.size(), order);
    }

    static Kernel generateCornerReduction(List<DensityGraph262.Node> interpolations,
                                           DensityGraph262.Node root,
                                           List<DensityGraph262.Node> flats) {
        List<DensityGraph262.Node> upper = new ArrayList<>();
        Map<DensityGraph262.Node, Integer> ids = new IdentityHashMap<>();
        collectUpper(root, upper, ids);
        StringBuilder s = new StringBuilder(16_384);
        s.append("""
                #version 450
                layout(local_size_x = 64) in;
                layout(std430, binding = 0) readonly buffer In { float vals[]; } inBuf;
                layout(std430, binding = 1) writeonly buffer Out { uint vals[]; } outBuf;
                layout(std430, binding = 2) readonly buffer Params { int p[]; } params;
                precise float fmul(float a, float b) { precise float r = a * b; return r; }
                precise float fadd(float a, float b) { precise float r = a + b; return r; }
                precise float fsub(float a, float b) { precise float r = a - b; return r; }
                precise float fdiv(float a, float b) { precise float r = a / b; return r; }
                float lerpf(float a, float b, float c) { return fadd(b, fmul(a, fsub(c, b))); }
                float clampf(float v, float lo, float hi) { return v < lo ? lo : min(v, hi); }
                float clampedLerp(float a, float b, float c) { return a < 0.0 ? b : (a > 1.0 ? c : lerpf(a, b, c)); }
                float linearExtend(float inputValue, float location, float value, float derivative) {
                    return derivative == 0.0 ? value : fadd(value, fmul(derivative, fsub(inputValue, location)));
                }
                float corner(int column, int level, int root) {
                    return inBuf.vals[(column * params.p[8] + level) * params.p[9] + root];
                }
                float interpolate(int c00, int level, int root, float fx, float fy, float fz) {
                    int c10 = c00 + 1;
                    int c01 = c00 + params.p[6];
                    int c11 = c01 + 1;
                    return lerpf(fz,
                        lerpf(fy, lerpf(fx, corner(c00, level, root), corner(c10, level, root)),
                                  lerpf(fx, corner(c00, level + 1, root), corner(c10, level + 1, root))),
                        lerpf(fy, lerpf(fx, corner(c01, level, root), corner(c11, level, root)),
                                  lerpf(fx, corner(c01, level + 1, root), corner(c11, level + 1, root))));
                }
                """);
        splineFunctions(s, upper, ids);
        s.append("float upperDensity(int x, int y, int z");
        for (int i = 0; i < interpolations.size(); i++) s.append(", float v").append(i);
        for (int i = 0; i < flats.size(); i++) s.append(", float f").append(i);
        s.append(") {\n");
        Map<DensityGraph262.Node, String> bindings = new IdentityHashMap<>();
        for (int i = 0; i < interpolations.size(); i++) bindings.put(interpolations.get(i), "v" + i);
        for (int i = 0; i < flats.size(); i++) bindings.put(flats.get(i), "f" + i);
        for (DensityGraph262.Node node : upper) {
            emitNode(s, node, ids, Collections.emptyMap(), Collections.emptyMap(), bindings);
        }
        s.append("  return n").append(ids.get(root)).append(";\n}\n");
        s.append("""
                void main() {
                    uint i = gl_GlobalInvocationID.x;
                    if (i >= uint(params.p[10])) return;
                    int width = params.p[2];
                    int ix = int(i) % width;
                    int iz = int(i) / width;
                    int x = params.p[0] + ix * params.p[3];
                    int z = params.p[1] + iz * params.p[3];
                    int c00 = params.p[12 + ix] + params.p[12 + width + iz] * params.p[6];
                    float fx = float(x & 3) * 0.25;
                    float fz = float(z & 3) * 0.25;
                    int uncertainY = int(0x80000000u);
                    for (int y = params.p[5]; y >= params.p[4]; y--) {
                        int level = ((y & ~7) - params.p[11]) / 8;
                        float fy = float(y & 7) * 0.125;
                """);
        s.append("    float density = upperDensity(x, y, z");
        for (int i = 0; i < interpolations.size(); i++) {
            s.append(", interpolate(c00, level, ").append(i).append(", fx, fy, fz)");
        }
        for (int i = 0; i < flats.size(); i++) {
            s.append(", corner(c00, 0, ").append(interpolations.size() + i).append(")");
        }
        s.append(");\n");
        s.append("""
                        if (abs(density) < 0.0001 || isnan(density) || isinf(density)) uncertainY = max(uncertainY, y);
                        if (density > 0.0) {
                            uint risk = uncertainY == int(0x80000000u) ? 0u : uint(uncertainY - params.p[4] + 1);
                            outBuf.vals[i] = uint(y - params.p[4] + 2) | (risk << 16);
                            return;
                        }
                    }
                    outBuf.vals[i] = uncertainY == int(0x80000000u) ? 0u : (uint(uncertainY - params.p[4] + 1) << 16);
                }
                """);
        return new Kernel(s.toString(), new byte[0], 0, upper.size(), upper);
    }

    /**
     * Banded-scan kernels sharing one layer buffer. The column kernel
     * evaluates every flat-cache value once per column; the corner kernel then
     * reuses those values while evaluating the interpolation fillers at each
     * cell corner of a band. Both kernels are emitted from the same node order
     * so the noise layer offsets agree with the single layer buffer the
     * three-pass dispatch binds to every pass.
     */
    static ColumnKernel generateColumnCache(List<DensityGraph262.Node> fillers,
                                            List<DensityGraph262.Node> flats) {
        List<DensityGraph262.Node> order = new ArrayList<>();
        Map<DensityGraph262.Node, Integer> ids = new IdentityHashMap<>();
        for (DensityGraph262.Node filler : fillers) {
            collect(filler, order, ids);
        }
        for (DensityGraph262.Node flat : flats) {
            collect(flat, order, ids);
        }
        Map<NormalNoise, NoiseInfo> noises = new IdentityHashMap<>();
        Map<DensityGraph262.BlendedRef, int[]> blended = new IdentityHashMap<>();
        List<LayerData> layers = new ArrayList<>();
        for (DensityGraph262.Node node : order) {
            switch (node.kind) {
                case NOISE, SHIFT, SHIFT_A, SHIFT_B, SHIFTED_NOISE ->
                        registerNormalNoise(node.noise, noises, layers);
                case BLENDED_NOISE -> registerBlended(node.blended, blended, layers);
                default -> {
                }
            }
        }
        // Every Y-invariant node is evaluated once per column and read back by
        // both later passes. Flat caches keep their own section because they
        // are computed by helpers at (x, 0, z).
        final Set<DensityGraph262.Node> invariant = yInvariantNodes(order);
        final Set<DensityGraph262.Node> frontier =
                Collections.newSetFromMap(new IdentityHashMap<>());
        for (DensityGraph262.Node node : order) {
            if (invariant.contains(node)) continue;
            for (DensityGraph262.Node dependency : LazyEmitter.dependencies(node)) {
                if (invariant.contains(dependency)
                        && dependency.kind != DensityGraph262.Kind.CONSTANT
                        && dependency.kind != DensityGraph262.Kind.FLAT_CACHE) {
                    frontier.add(dependency);
                }
            }
        }
        for (DensityGraph262.Node filler : fillers) {
            if (invariant.contains(filler)
                    && filler.kind != DensityGraph262.Kind.CONSTANT
                    && filler.kind != DensityGraph262.Kind.FLAT_CACHE) {
                frontier.add(filler);
            }
        }
        final List<DensityGraph262.Node> cached = order.stream().filter(frontier::contains).toList();
        if (cached.isEmpty() && flats.isEmpty()) {
            final Kernel corner = generateMultiLazy(List.of(fillers.toArray(
                    new DensityGraph262.Node[0])), 0);
            final byte[] cornerLayers = corner.layerBytes().length == 0
                    ? new byte[4] : corner.layerBytes();
            return new ColumnKernel(null, corner.glsl(), cornerLayers, 0, 0,
                    fillers.size(), corner.nodeCount(), corner.layerCount());
        }

        final int valuesPerColumn = cached.size() + flats.size();
        final byte[] bytes = layerBytes(layers);
        final byte[] layerData = bytes.length == 0 ? new byte[4] : bytes;
        final StringBuilder column = new StringBuilder(65_536);
        header(column, false);
        splineFunctions(column, order, ids);
        Map<DensityGraph262.Node, String> flatExternal = new IdentityHashMap<>();
        for (DensityGraph262.Node flat : flats) {
            final int id = ids.get(flat);
            column.append("float flat").append(id).append("(int x, int z);\n");
            flatExternal.put(flat, "flat" + id + "(x, z)");
        }
        for (DensityGraph262.Node flat : flats) {
            final int id = ids.get(flat);
            column.append("float flat").append(id).append("(int x, int z) {\n");
            column.append("  int y = 0;\n");
            column.append("  x &= ~3;\n  z &= ~3;\n");
            new LazyEmitter(column, order, ids, noises, blended,
                    List.of(flat.in.get(0)), flatExternal).emit();
            column.append("  return n").append(ids.get(flat.in.get(0))).append(";\n}\n");
        }
        column.append("void main() {\n");
        column.append("  uint i = gl_GlobalInvocationID.x;\n");
        column.append("  if (i >= uint(inBuf.pos[2])) return;\n");
        column.append("  uint p = 3u + i * uint(inBuf.pos[0]) * 3u;\n");
        column.append("  int x = int(inBuf.pos[p]);\n");
        column.append("  int z = int(inBuf.pos[p + 2u]);\n");
        column.append("  int base = int(inBuf.pos[1]) * ").append(fillers.size())
                .append(" + int(i) * ").append(valuesPerColumn).append(";\n");
        new LazyEmitter(column, order, ids, noises, blended, cached, flatExternal).emit();
        for (int c = 0; c < cached.size(); c++) {
            column.append("  outBuf.vals[base + ").append(c).append("u] = n")
                    .append(ids.get(cached.get(c))).append(";\n");
        }
        for (int f = 0; f < flats.size(); f++) {
            final DensityGraph262.Node flat = flats.get(f);
            column.append("  outBuf.vals[base + ").append(cached.size() + f)
                    .append("u] = flat").append(ids.get(flat)).append("(x, z);\n");
        }
        column.append("}\n");

        final StringBuilder corners = new StringBuilder(65_536);
        header(corners, false);
        splineFunctions(corners, order, ids);
        corners.append("void main() {\n");
        corners.append("  uint i = gl_GlobalInvocationID.x;\n");
        corners.append("  if (i >= uint(inBuf.pos[1])) return;\n");
        corners.append("  uint p = 3u + i * 3u;\n");
        corners.append("  int x = int(inBuf.pos[p]);\n");
        corners.append("  int y = int(inBuf.pos[p + 1u]);\n");
        corners.append("  int z = int(inBuf.pos[p + 2u]);\n");
        corners.append("  int cacheBase = int(inBuf.pos[1]) * ").append(fillers.size())
                .append(" + (int(i) / int(inBuf.pos[0])) * ").append(valuesPerColumn).append(";\n");
        Map<DensityGraph262.Node, String> external = new IdentityHashMap<>();
        for (int c = 0; c < cached.size(); c++) {
            external.put(cached.get(c), "outBuf.vals[cacheBase + " + c + "]");
        }
        for (int f = 0; f < flats.size(); f++) {
            external.put(flats.get(f),
                    "outBuf.vals[cacheBase + " + (cached.size() + f) + "]");
        }
        new LazyEmitter(corners, order, ids, noises, blended, fillers, external).emit();
        for (int r = 0; r < fillers.size(); r++) {
            corners.append("  outBuf.vals[i * ").append(fillers.size()).append("u + ")
                    .append(r).append("u] = n").append(ids.get(fillers.get(r))).append(";\n");
        }
        corners.append("}\n");
        return new ColumnKernel(column.toString(), corners.toString(),
                layerData, valuesPerColumn, cached.size(), fillers.size(),
                order.size(), layers.size());
    }

    /**
     * Fused upper-graph kernel for a banded scan. Pass 1 (the caller's
     * {@code generateMultiLazyUnbounded} kernel) evaluates the interpolation
     * inputs and the flat-cache values at every cell corner of a band; this
     * kernel replays the same per-block Y ramp the streaming kernel uses,
     * evaluates the nonlinear graph above the interpolation nodes and writes
     * one packed top-solid height per scanned column.
     *
     * <p>Parameter block (binding 2): {@code 0}=minBlockX, {@code 1}=minBlockZ,
     * {@code 2}=shader width (negative means row-major), {@code 3}=stride,
     * {@code 4}=yStart of the corner lattice, {@code 5}=band bottom,
     * {@code 6}=band top, {@code 7}=8, {@code 8}=levels, {@code 9}=rootCount,
     * {@code 10}=column count. Entries from {@code 11} map each compacted
     * column back to the original lattice. Every column in the corner buffer
     * has {@code rootCount} values per level: the interpolation filler roots
     * first, then the flat-cache values.
     *
     * <p>As in the streaming kernel, the density above the interpolation must
     * be arithmetic (no noise) and the lattice must sit on interpolation cell
     * corners; otherwise {@link #collectUpper} throws
     * {@link UnsupportedOperationException} and the caller keeps the streaming
     * path.</p>
     */
    static Kernel generateUpperScan(List<DensityGraph262.Node> interpolations,
                                    DensityGraph262.Node root,
                                    List<DensityGraph262.Node> flats,
                                    int flatBase, int valuesPerColumn) {
        List<DensityGraph262.Node> order = new ArrayList<>();
        Map<DensityGraph262.Node, Integer> ids = new IdentityHashMap<>();
        collectUpper(root, order, ids);
        Map<DensityGraph262.Node, String> bindings = new IdentityHashMap<>();
        for (int r = 0; r < interpolations.size(); r++) {
            bindings.put(interpolations.get(r), "v" + r);
        }
        for (int f = 0; f < flats.size(); f++) {
            // Column-cache layout: positions * rootCount corner values, then
            // valuesPerColumn entries per compacted column.
            bindings.put(flats.get(f),
                    "cornerBuf.vals[paramBuf.p[8] * paramBuf.p[10] * "
                            + interpolations.size() + " + int(i) * " + valuesPerColumn
                            + " + " + (flatBase + f) + "]");
        }

        StringBuilder s = new StringBuilder(16_384);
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
        splineFunctions(s, order, ids);
        s.append("float corner(int column, int level, int root) {\n");
        s.append("  return cornerBuf.vals[(column * paramBuf.p[8] + level) * paramBuf.p[9] + root];\n}\n");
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
        s.append("  int bottom = paramBuf.p[5];\n");
        s.append("  int top = paramBuf.p[6];\n");
        s.append("  int uncertain = int(0x80000000u);\n");
        s.append("  for (int y = top; y >= bottom; y--) {\n");
        s.append("    int rel = y - paramBuf.p[4];\n");
        s.append("    int level = rel / paramBuf.p[7];\n");
        s.append("    int k = rel - level * paramBuf.p[7];\n");
        for (int r = 0; r < interpolations.size(); r++) {
            s.append("    float v").append(r).append(" = corner(int(i), level, ").append(r).append(");\n");
            s.append("    if (k > 0) {\n");
            s.append("      float vn").append(r).append(" = corner(int(i), level + 1, ")
                    .append(r).append(");\n");
            s.append("      v").append(r).append(" = lerpf(fmul(float(k), 0.125), v")
                    .append(r).append(", vn").append(r).append(");\n");
            s.append("    }\n");
        }
        for (DensityGraph262.Node node : order) {
            emitNode(s, node, ids, Collections.emptyMap(), Collections.emptyMap(), bindings);
        }
        s.append("    float density = n").append(ids.get(root)).append(";\n");
        s.append("    if (abs(density) < 0.0001 || isnan(density) || isinf(density)) ")
                .append("uncertain = max(uncertain, y);\n");
        s.append("    if (density > 0.0) {\n");
        s.append("      uint risk = uncertain == int(0x80000000u) ? 0u : uint(uncertain - bottom + 1);\n");
        s.append("      heightBuf.heights[i] = uint(y - bottom + 2) | (risk << 16);\n");
        s.append("      return;\n    }\n");
        s.append("  }\n");
        s.append("  uint risk = uncertain == int(0x80000000u) ? 0u : uint(uncertain - bottom + 1);\n");
        s.append("  heightBuf.heights[i] = risk << 16;\n}\n");
        return new Kernel(s.toString(), new byte[0], 0, order.size(), order);
    }

    static List<DensityGraph262.Node> flatRoots(DensityGraph262.Node root) {
        List<DensityGraph262.Node> flats = new ArrayList<>();
        collectFlatRoots(root, flats, Collections.newSetFromMap(new IdentityHashMap<>()));
        return flats;
    }

    /** Places each DAG node once, at the common ancestor of its consumers' branch scopes. */
    private static final class LazyEmitter {
        private static final class Scope {
            final Scope parent;
            final int depth;
            final List<DensityGraph262.Node> nodes = new ArrayList<>();

            Scope(Scope parent) {
                this.parent = parent;
                this.depth = parent == null ? 0 : parent.depth + 1;
            }
        }

        private final StringBuilder s;
        private final List<DensityGraph262.Node> order;
        private final Map<DensityGraph262.Node, Integer> ids;
        private final Map<NormalNoise, NoiseInfo> noises;
        private final Map<DensityGraph262.BlendedRef, int[]> blended;
        private final Scope entry = new Scope(null);
        private final Map<DensityGraph262.Node, Scope> placement = new IdentityHashMap<>();
        private final Map<DensityGraph262.Node, List<Scope>> arms = new IdentityHashMap<>();
        private final Map<DensityGraph262.Node, String> external;
        private int depth = 1;

        LazyEmitter(StringBuilder s, List<DensityGraph262.Node> order,
                    Map<DensityGraph262.Node, Integer> ids, Map<NormalNoise, NoiseInfo> noises,
                    Map<DensityGraph262.BlendedRef, int[]> blended, List<DensityGraph262.Node> roots) {
            this(s, order, ids, noises, blended, roots, Collections.emptyMap());
        }

        LazyEmitter(StringBuilder s, List<DensityGraph262.Node> order,
                    Map<DensityGraph262.Node, Integer> ids, Map<NormalNoise, NoiseInfo> noises,
                    Map<DensityGraph262.BlendedRef, int[]> blended, List<DensityGraph262.Node> roots,
                    Map<DensityGraph262.Node, String> external) {
            this.s = s;
            this.order = order;
            this.ids = ids;
            this.noises = noises;
            this.blended = blended;
            this.external = external;
            for (DensityGraph262.Node root : roots) demand(root, entry);
            for (int i = order.size() - 1; i >= 0; i--) {
                DensityGraph262.Node node = order.get(i);
                Scope scope = placement.get(node);
                if (scope == null || external.containsKey(node)) continue;
                switch (node.kind) {
                    case RANGE_CHOICE, INTERVAL_SELECT -> {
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
                        for (DensityGraph262.Node dependency : dependencies(node)) {
                            demand(dependency, scope);
                        }
                    }
                }
            }
            for (DensityGraph262.Node node : order) {
                Scope scope = placement.get(node);
                if (scope != null) scope.nodes.add(node);
            }
        }

        void emit() {
            for (DensityGraph262.Node node : order) {
                if (placement.containsKey(node)) line("float " + value(node) + ";");
            }
            scope(entry);
        }

        private void scope(Scope scope) {
            for (DensityGraph262.Node node : scope.nodes) {
                String cached = external.get(node);
                if (cached != null) {
                    line(value(node) + " = " + cached + ";");
                    continue;
                }
                switch (node.kind) {
                    case RANGE_CHOICE -> {
                        String selector = value(node.in.get(0));
                        line("if (" + selector + " >= " + flt((float) node.numbers[0]) + " && "
                                + selector + " < " + flt((float) node.numbers[1]) + ") {");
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
                                    + " < " + flt((float) node.numbers[i]) + ") {");
                            arm(node, i);
                        }
                        line("} else {");
                        arm(node, node.numbers.length);
                        line("}");
                    }
                    case BLENDED_NOISE -> blended(node);
                    case INTERPOLATED, FLAT_CACHE ->
                            throw new UnsupportedOperationException(
                                    "leaf " + node.kind + " without a bound variable");
                    default -> expression(node);
                }
            }
        }

        private void arm(DensityGraph262.Node node, int arm) {
            depth++;
            scope(arms.get(node).get(arm));
            line(value(node) + " = " + value(node.in.get(arm + 1)) + ";");
            depth--;
        }

        private void expression(DensityGraph262.Node node) {
            StringBuilder expression = new StringBuilder();
            emitNode(expression, node, ids, noises, blended, null, false);
            for (String expressionLine : expression.toString().split("\n")) {
                line(expressionLine.stripLeading());
            }
        }

        private void blended(DensityGraph262.Node node) {
            final int[] ranges = blended.get(node.blended);
            final DensityGraph262.BlendedRef ref = node.blended;
            final String id = Integer.toString(ids.get(node));
            line("double limitX" + id + " = double(x) * " + dbl(ref.xzMultiplier()) + ";");
            line("double limitY" + id + " = double(y) * " + dbl(ref.yMultiplier()) + ";");
            line("double limitZ" + id + " = double(z) * " + dbl(ref.xzMultiplier()) + ";");
            line("double mainX" + id + " = limitX" + id + " / " + dbl(ref.xzFactor()) + ";");
            line("double mainY" + id + " = limitY" + id + " / " + dbl(ref.yFactor()) + ";");
            line("double mainZ" + id + " = limitZ" + id + " / " + dbl(ref.xzFactor()) + ";");
            line("double limitSmear" + id + " = " + dbl(ref.yMultiplier()) + " * "
                    + dbl(ref.smearScaleMultiplier()) + ";");
            line("double mainSmear" + id + " = limitSmear" + id + " / " + dbl(ref.yFactor()) + ";");
            line("float mainValue" + id + " = 0.0;");
            line("double pow" + id + " = 1.0;");
            line("for (uint o = 0u; o < 8u; o++) {");
            depth++;
            line("uint idx = " + ranges[2] + "u + o;");
            line("if (layerBuf.layers[idx].present != 0u) {");
            depth++;
            line("mainValue" + id + " = fadd(mainValue" + id + ", fdiv(perlinOctave(idx,"
                    + " mainX" + id + " * pow" + id + ", mainY" + id + " * pow" + id
                    + ", mainZ" + id + " * pow" + id + ", mainSmear" + id + " * pow" + id
                    + ", mainY" + id + " * pow" + id + "), float(pow" + id + ")));");
            depth--;
            line("}");
            line("pow" + id + " *= 0.5;");
            depth--;
            line("}");
            line("float factor" + id + " = float((double(mainValue" + id
                    + ") / 10.0 + 1.0) / 2.0);");
            line("bool isMax" + id + " = factor" + id + " >= 1.0;");
            line("bool isMin" + id + " = factor" + id + " <= 0.0;");
            line("float blendMin" + id + " = 0.0;");
            line("float blendMax" + id + " = 0.0;");
            line("pow" + id + " = 1.0;");
            line("for (uint o = 0u; o < 16u; o++) {");
            depth++;
            line("double wx = wrap(limitX" + id + " * pow" + id + ");");
            line("double wy = wrap(limitY" + id + " * pow" + id + ");");
            line("double wz = wrap(limitZ" + id + " * pow" + id + ");");
            line("double yScale = limitSmear" + id + " * pow" + id + ";");
            line("double yFudge = limitY" + id + " * pow" + id + ";");
            line("if (!isMax" + id + ") {");
            depth++;
            line("uint idx = " + ranges[0] + "u + o;");
            line("if (layerBuf.layers[idx].present != 0u) {");
            depth++;
            line("blendMin" + id + " = fadd(blendMin" + id
                    + ", fdiv(perlinOctave(idx, wx, wy, wz, yScale, yFudge), float(pow"
                    + id + ")));");
            depth--;
            line("}");
            depth--;
            line("}");
            line("if (!isMin" + id + ") {");
            depth++;
            line("uint idx = " + ranges[1] + "u + o;");
            line("if (layerBuf.layers[idx].present != 0u) {");
            depth++;
            line("blendMax" + id + " = fadd(blendMax" + id
                    + ", fdiv(perlinOctave(idx, wx, wy, wz, yScale, yFudge), float(pow"
                    + id + ")));");
            depth--;
            line("}");
            depth--;
            line("}");
            line("pow" + id + " *= 0.5;");
            depth--;
            line("}");
            line(value(node) + " = fdiv(clampedLerp(factor" + id + ", blendMin" + id
                    + " / 512.0, blendMax" + id + " / 512.0), 128.0);");
        }

        private void demand(DensityGraph262.Node node, Scope scope) {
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

        private String value(DensityGraph262.Node node) {
            return "n" + ids.get(node);
        }

        private void line(String line) {
            s.append("  ".repeat(depth)).append(line).append('\n');
        }

        private static List<DensityGraph262.Node> dependencies(DensityGraph262.Node node) {
            if (node.kind != DensityGraph262.Kind.SPLINE) return node.in;
            List<DensityGraph262.Node> dependencies = new ArrayList<>(node.in);
            dependencies.addAll(splineCoordinates(node.spline));
            return dependencies;
        }
    }

    private static void collect(DensityGraph262.Node node, List<DensityGraph262.Node> order,
                                Map<DensityGraph262.Node, Integer> ids) {
        if (ids.containsKey(node)) {
            return;
        }
        for (DensityGraph262.Node child : node.in) {
            collect(child, order, ids);
        }
        if (node.kind == DensityGraph262.Kind.SPLINE) {
            collectSpline(node.spline, order, ids);
        }
        ids.put(node, order.size());
        order.add(node);
    }

    private static void collectSpline(DensityGraph262.SplineTree tree,
                                      List<DensityGraph262.Node> order,
                                      Map<DensityGraph262.Node, Integer> ids) {
        if (tree instanceof DensityGraph262.SplineMultipoint multipoint) {
            collect(multipoint.coordinate(), order, ids);
            for (DensityGraph262.SplineTree value : multipoint.values()) {
                collectSpline(value, order, ids);
            }
        }
    }

    // ------------------------------------------------------------------
    // Noise layer extraction.
    // ------------------------------------------------------------------

    private static void registerNormalNoise(NormalNoise noise, Map<NormalNoise, NoiseInfo> noises,
                                            List<LayerData> layers) {
        if (noise == null || noises.containsKey(noise)) {
            return;
        }
        final List<PerlinNoise> halves = perlinHalves(noise);
        final int baseA = layers.size();
        final int countA = extractOctaves(halves.get(0), layers);
        final int baseB = layers.size();
        final int countB = extractOctaves(halves.get(1), layers);
        noises.put(noise, new NoiseInfo(baseA, countA, baseB, countB,
                (float) normalNoiseValueFactor(halves.get(0))));
    }

    private static List<PerlinNoise> perlinHalves(NormalNoise noise) {
        List<PerlinNoise> halves = new ArrayList<>(2);
        for (Field field : instanceFields(noise.getClass())) {
            if (field.getType() == PerlinNoise.class) {
                try {
                    halves.add((PerlinNoise) field.get(noise));
                } catch (IllegalAccessException e) {
                    throw new IllegalStateException("cannot read NormalNoise half", e);
                }
            }
        }
        if (halves.size() != 2) {
            throw new IllegalStateException("unexpected NormalNoise layout");
        }
        return halves;
    }

    private static int extractOctaves(PerlinNoise noise, List<LayerData> layers) {
        final ImprovedNoise[] levels = (ImprovedNoise[]) fieldValue(noise, ImprovedNoise[].class);
        final Integer firstOctave = (Integer) fieldValue(noise, int.class);
        final it.unimi.dsi.fastutil.doubles.DoubleList amplitudes =
                (it.unimi.dsi.fastutil.doubles.DoubleList)
                        fieldValue(noise, it.unimi.dsi.fastutil.doubles.DoubleList.class);
        if (levels == null || firstOctave == null || amplitudes == null) {
            throw new IllegalStateException("unexpected PerlinNoise layout");
        }
        if (amplitudes.size() != levels.length) {
            throw new IllegalStateException("amplitude list does not match noise levels");
        }
        final int size = levels.length;
        final int zeroOctaveIndex = -firstOctave;
        double factor = Math.pow(2.0, -zeroOctaveIndex);
        double valueFactor = Math.pow(2.0, size - 1) / (Math.pow(2.0, size) - 1.0);
        for (int i = 0; i < size; i++) {
            final ImprovedNoise level = levels[i];
            // Java: value += amplitude * noiseValue * valueFactor; the two
            // constants are folded into one float coefficient.
            final float amplitude = (float) (amplitudes.getDouble(i) * valueFactor);
            if (level != null) {
                layers.add(new LayerData(level.xo, level.yo, level.zo, factor,
                        valueFactor, amplitude, true, perms(level)));
            } else {
                layers.add(new LayerData(0.0, 0.0, 0.0, factor, valueFactor, amplitude,
                        false, new int[256]));
            }
            factor *= 2.0;
            valueFactor /= 2.0;
        }
        return size;
    }

    /** {@code NormalNoise} deviation factor, recomputed from the amplitudes. */
    private static double normalNoiseValueFactor(PerlinNoise noise) {
        final it.unimi.dsi.fastutil.doubles.DoubleList amplitudes =
                (it.unimi.dsi.fastutil.doubles.DoubleList)
                        fieldValue(noise, it.unimi.dsi.fastutil.doubles.DoubleList.class);
        if (amplitudes == null) {
            throw new IllegalStateException("no amplitude list in PerlinNoise");
        }
        int min = Integer.MAX_VALUE;
        int max = Integer.MIN_VALUE;
        for (int i = 0; i < amplitudes.size(); i++) {
            if (amplitudes.getDouble(i) != 0.0) {
                min = Math.min(min, i);
                max = Math.max(max, i);
            }
        }
        if (min == Integer.MAX_VALUE) {
            return 0.0;
        }
        final double deviation = 0.1 * (1.0 + 1.0 / (double) (max - min + 1));
        return 0.16666666666666666 / deviation;
    }

    private static void registerBlended(DensityGraph262.BlendedRef ref,
                                        Map<DensityGraph262.BlendedRef, int[]> map,
                                        List<LayerData> layers) {
        if (map.containsKey(ref)) {
            return;
        }
        int[] ranges = new int[3];
        ranges[0] = layers.size();
        extractBlendedOctaves(ref.minLimit(), 16, layers);
        ranges[1] = layers.size();
        extractBlendedOctaves(ref.maxLimit(), 16, layers);
        ranges[2] = layers.size();
        extractBlendedOctaves(ref.main(), 8, layers);
        map.put(ref, ranges);
    }

    private static void extractBlendedOctaves(PerlinNoise noise, int octaves, List<LayerData> layers) {
        final ImprovedNoise[] levels = (ImprovedNoise[]) fieldValue(noise, ImprovedNoise[].class);
        if (levels == null || levels.length < octaves) {
            throw new IllegalStateException("unexpected blended noise octave count");
        }
        // getOctaveNoise(i) returns levels[length - 1 - i].
        for (int i = 0; i < octaves; i++) {
            final ImprovedNoise level = levels[levels.length - 1 - i];
            if (level != null) {
                layers.add(new LayerData(level.xo, level.yo, level.zo, 1.0, 1.0, 1.0f,
                        true, perms(level)));
            } else {
                layers.add(new LayerData(0.0, 0.0, 0.0, 1.0, 1.0, 1.0f, false, new int[256]));
            }
        }
    }

    private static Object fieldValue(Object owner, Class<?> type) {
        for (Field field : instanceFields(owner.getClass())) {
            if (type.isAssignableFrom(field.getType())) {
                try {
                    return field.get(owner);
                } catch (IllegalAccessException e) {
                    throw new IllegalStateException("cannot read " + type, e);
                }
            }
        }
        return null;
    }

    private static int[] perms(ImprovedNoise noise) {
        for (Field field : instanceFields(noise.getClass())) {
            if (field.getType() == byte[].class) {
                try {
                    byte[] bytes = (byte[]) field.get(noise);
                    int[] result = new int[256];
                    for (int i = 0; i < 256; i++) {
                        result[i] = bytes[i] & 0xFF;
                    }
                    return result;
                } catch (IllegalAccessException e) {
                    throw new IllegalStateException("cannot read permutation table", e);
                }
            }
        }
        throw new IllegalStateException("no permutation table in ImprovedNoise");
    }

    private static List<Field> instanceFields(Class<?> type) {
        List<Field> result = new ArrayList<>();
        for (Field field : type.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) {
                continue;
            }
            field.setAccessible(true);
            result.add(field);
        }
        return result;
    }

    private static byte[] layerBytes(List<LayerData> layers) {
        ByteBuffer buffer = ByteBuffer.allocate(layers.size() * LAYER_BYTES)
                .order(ByteOrder.LITTLE_ENDIAN);
        for (LayerData layer : layers) {
            buffer.putDouble(layer.ox());
            buffer.putDouble(layer.oy());
            buffer.putDouble(layer.oz());
            buffer.putDouble(layer.factor());
            buffer.putDouble(layer.valueFactor());
            buffer.putFloat(layer.amplitude());
            buffer.putInt(layer.present() ? 1 : 0);
            buffer.putInt(0);
            for (int perm : layer.perms()) {
                buffer.putInt(perm);
            }
            buffer.putInt(0);
        }
        return buffer.array();
    }

    // ------------------------------------------------------------------
    // Shader emission.
    // ------------------------------------------------------------------

    private static void header(StringBuilder s) {
        header(s, true);
    }

    private static void header(StringBuilder s, boolean integerOutput) {
        s.append("#version 450\n");
        s.append("layout(local_size_x = 64) in;\n");
        s.append("layout(std430, binding = 0) buffer In { double pos[]; } inBuf;\n");
        s.append("layout(std430, binding = 1) buffer Out { ")
                .append(integerOutput ? "uint" : "float").append(" vals[]; } outBuf;\n");
        s.append("struct Layer {\n");
        s.append("  double ox; double oy; double oz; double freq; double valueFactor;\n");
        s.append("  float amp; uint present; uint pad;\n");
        s.append("  uint perms[256];\n");
        s.append("};\n");
        s.append("layout(std430, binding = 2) readonly buffer LayerBuf { Layer layers[]; } layerBuf;\n");
        s.append("const ivec3 GRAD[16] = ivec3[16](\n");
        s.append("  ivec3(1,1,0), ivec3(-1,1,0), ivec3(1,-1,0), ivec3(-1,-1,0),\n");
        s.append("  ivec3(1,0,1), ivec3(-1,0,1), ivec3(1,0,-1), ivec3(-1,0,-1),\n");
        s.append("  ivec3(0,1,1), ivec3(0,-1,1), ivec3(0,1,-1), ivec3(0,-1,-1),\n");
        s.append("  ivec3(1,1,0), ivec3(0,-1,1), ivec3(-1,1,0), ivec3(0,-1,-1)\n");
        s.append(");\n");
        s.append("precise float fmul(float a, float b) { precise float r = a * b; return r; }\n");
        s.append("precise float fadd(float a, float b) { precise float r = a + b; return r; }\n");
        s.append("precise float fsub(float a, float b) { precise float r = a - b; return r; }\n");
        s.append("precise float fdiv(float a, float b) { precise float r = a / b; return r; }\n");
        s.append("float lerpf(float a, float b, float c) { return fadd(b, fmul(a, fsub(c, b))); }\n");
        s.append("float clampf(float v, float lo, float hi) { return v < lo ? lo : min(v, hi); }\n");
        s.append("float clampedLerp(float a, float b, float c) { return a < 0.0 ? b : (a > 1.0 ? c : lerpf(a, b, c)); }\n");
        s.append("float smoothstepf(float x) {\n");
        s.append("  return fmul(fmul(fmul(x, x), x), fadd(fmul(x, fadd(fmul(x, 6.0), -15.0)), 10.0));\n");
        s.append("}\n");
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
        s.append("uint permAt(uint idx, int v) { return layerBuf.layers[idx].perms[uint(v) & 255u]; }\n");
        s.append("ivec3 gradAt(uint hash) { return GRAD[int(hash & 15u)]; }\n");
        s.append("float gradDot(uint hash, float x, float y, float z) {\n");
        s.append("  ivec3 g = gradAt(hash);\n");
        s.append("  return fadd(fadd(fmul(float(g.x), x), fmul(float(g.y), y)), fmul(float(g.z), z));\n");
        s.append("}\n");
        s.append("float perlinOctave(uint idx, double px, double py, double pz,\n");
        s.append("    double yScale, double yFudge) {\n");
        s.append("  double f = layerBuf.layers[idx].freq;\n");
        s.append("  double x = wrap(px * f) + layerBuf.layers[idx].ox;\n");
        s.append("  int fx = int(floor(x));\n");
        s.append("  float rx = float(x - double(fx));\n");
        s.append("  double y = wrap(py * f) + layerBuf.layers[idx].oy;\n");
        s.append("  int fy = int(floor(y));\n");
        s.append("  double relYd = y - double(fy);\n");
        s.append("  float ry = float(relYd);\n");
        s.append("  double z = wrap(pz * f) + layerBuf.layers[idx].oz;\n");
        s.append("  int fz = int(floor(z));\n");
        s.append("  float rz = float(z - double(fz));\n");
        s.append("  float fudged = ry;\n");
        s.append("  if (yScale != 0.0) {\n");
        s.append("    double fyScale = yScale * f;\n");
        s.append("    double fyFudge = yFudge * f;\n");
        s.append("    double limit = (fyFudge >= 0.0 && fyFudge < relYd) ? fyFudge : relYd;\n");
        s.append("    double yFudged = floor(limit / fyScale + 0.0000001) * fyScale;\n");
        s.append("    fudged = float(relYd - yFudged);\n");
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
        s.append("float perlinSum(uint base, uint count, double px, double py, double pz,\n");
        s.append("    double yScale, double yFudge) {\n");
        s.append("  float v = 0.0;\n");
        s.append("  for (uint i = 0u; i < count; i++) {\n");
        s.append("    uint idx = base + i;\n");
        s.append("    if (layerBuf.layers[idx].present == 0u) continue;\n");
        s.append("    v = fadd(v, fmul(layerBuf.layers[idx].amp,\n");
        s.append("        perlinOctave(idx, px, py, pz, yScale, yFudge)));\n");
        s.append("  }\n");
        s.append("  return v;\n");
        s.append("}\n");
        s.append("float normalNoise(uint baseA, uint countA, uint baseB, uint countB,\n");
        s.append("    float valueFactor, double xzScale, double yScale, int bx, int by, int bz) {\n");
        s.append("  double x = double(bx) * xzScale;\n");
        s.append("  double y = double(by) * yScale;\n");
        s.append("  double z = double(bz) * xzScale;\n");
        s.append("  float a = perlinSum(baseA, countA, x, y, z, 0.0, 0.0);\n");
        s.append("  float b = perlinSum(baseB, countB, x * ").append(dbl(NOISE_OFFSET))
                .append(", y * ").append(dbl(NOISE_OFFSET)).append(", z * ")
                .append(dbl(NOISE_OFFSET)).append(", 0.0, 0.0);\n");
        s.append("  return fmul(fadd(a, b), valueFactor);\n");
        s.append("}\n");
        s.append("float normalNoisePoint(uint baseA, uint countA, uint baseB, uint countB,\n");
        s.append("    float valueFactor, double x, double y, double z) {\n");
        s.append("  float a = perlinSum(baseA, countA, x, y, z, 0.0, 0.0);\n");
        s.append("  float b = perlinSum(baseB, countB, x * ").append(dbl(NOISE_OFFSET))
                .append(", y * ").append(dbl(NOISE_OFFSET)).append(", z * ")
                .append(dbl(NOISE_OFFSET)).append(", 0.0, 0.0);\n");
        s.append("  return fmul(fadd(a, b), valueFactor);\n");
        s.append("}\n");
        // ShiftB evaluates getValue(z*0.25, x*0.25, 0): the second coordinate
        // is x, the third is zero.
        s.append("float normalNoiseSwapped(uint baseA, uint countA, uint baseB, uint countB,\n");
        s.append("    float valueFactor, double xzScale, int bx, int bz) {\n");
        s.append("  double px = double(bz) * xzScale;\n");
        s.append("  double py = double(bx) * xzScale;\n");
        s.append("  float a = perlinSum(baseA, countA, px, py, 0.0, 0.0, 0.0);\n");
        s.append("  float b = perlinSum(baseB, countB, px * ").append(dbl(NOISE_OFFSET))
                .append(", py * ").append(dbl(NOISE_OFFSET)).append(", 0.0, 0.0, 0.0);\n");
        s.append("  return fmul(fadd(a, b), valueFactor);\n");
        s.append("}\n");
        s.append("float linearExtend(float splineInput, float location, float value, float derivative) {\n");
        s.append("  return derivative == 0.0 ? value : fadd(value, fmul(derivative, fsub(splineInput, location)));\n");
        s.append("}\n");
    }

    private static void splineFunctions(StringBuilder s, List<DensityGraph262.Node> order,
                                        Map<DensityGraph262.Node, Integer> ids) {
        for (DensityGraph262.Node node : order) {
            if (node.kind != DensityGraph262.Kind.SPLINE
                    || node.spline instanceof DensityGraph262.SplineConstant) {
                continue;
            }
            final int id = ids.get(node);
            final List<DensityGraph262.SplineMultipoint> parts = new ArrayList<>();
            final Map<DensityGraph262.SplineMultipoint, Integer> partIndex = new IdentityHashMap<>();
            collectParts(node.spline, parts, partIndex);
            final List<DensityGraph262.Node> coordinates = splineCoordinates(node.spline);
            final Map<DensityGraph262.Node, Integer> coordinateIndex = new IdentityHashMap<>();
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
                final DensityGraph262.SplineMultipoint part = parts.get(p);
                final float[] locations = part.locations();
                final float[] derivatives = part.derivatives();
                final DensityGraph262.SplineTree[] values = part.values();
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

    private static String splineValue(DensityGraph262.SplineTree value, int id,
                                      Map<DensityGraph262.SplineMultipoint, Integer> partIndex,
                                      String args) {
        if (value instanceof DensityGraph262.SplineConstant constant) {
            return flt(constant.value());
        }
        return "spline" + id + "_p" + partIndex.get((DensityGraph262.SplineMultipoint) value)
                + "(" + args + ")";
    }

    private static void collectParts(DensityGraph262.SplineTree tree,
                                     List<DensityGraph262.SplineMultipoint> parts,
                                     Map<DensityGraph262.SplineMultipoint, Integer> index) {
        if (tree instanceof DensityGraph262.SplineMultipoint multipoint) {
            index.put(multipoint, parts.size());
            parts.add(multipoint);
            for (DensityGraph262.SplineTree value : multipoint.values()) {
                collectParts(value, parts, index);
            }
        }
    }

    private static List<DensityGraph262.Node> splineCoordinates(DensityGraph262.SplineTree tree) {
        List<DensityGraph262.Node> result = new ArrayList<>();
        Set<DensityGraph262.Node> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        collectCoordinates(tree, result, seen);
        return result;
    }

    private static void collectCoordinates(DensityGraph262.SplineTree tree,
                                           List<DensityGraph262.Node> out,
                                           Set<DensityGraph262.Node> seen) {
        if (tree instanceof DensityGraph262.SplineMultipoint multipoint) {
            if (seen.add(multipoint.coordinate())) {
                out.add(multipoint.coordinate());
            }
            for (DensityGraph262.SplineTree value : multipoint.values()) {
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

    private static void emitNode(StringBuilder s, DensityGraph262.Node node,
                                 Map<DensityGraph262.Node, Integer> ids,
                                 Map<NormalNoise, NoiseInfo> noises,
                                 Map<DensityGraph262.BlendedRef, int[]> blended,
                                 Map<DensityGraph262.Node, String> external) {
        emitNode(s, node, ids, noises, blended, external, true);
    }

    private static void emitNode(StringBuilder s, DensityGraph262.Node node,
                                 Map<DensityGraph262.Node, Integer> ids,
                                 Map<NormalNoise, NoiseInfo> noises,
                                 Map<DensityGraph262.BlendedRef, int[]> blended,
                                 Map<DensityGraph262.Node, String> external, boolean declare) {
        int id = ids.get(node);
        String out = (declare ? "float n" : "n") + id;
        switch (node.kind) {
            case CONSTANT ->
                    s.append("  ").append(out).append(" = ").append(flt((float) node.numbers[0])).append(";\n");
            case IDENTITY ->
                    s.append("  ").append(out).append(" = n")
                            .append(ids.get(node.in.get(0))).append(";\n");
            case INTERPOLATED, FLAT_CACHE -> {
                String var = external == null ? null : external.get(node);
                if (var == null) {
                    throw new UnsupportedOperationException(
                            "leaf " + node.kind + " without a bound variable");
                }
                s.append("  ").append(out).append(" = ").append(var).append(";\n");
            }
            case AP2 -> {
                int a = ids.get(node.in.get(0));
                int b = ids.get(node.in.get(1));
                String function = switch (node.mode) {
                    case "add" -> "fadd";
                    case "mul" -> "fmul";
                    case "min" -> "min";
                    case "max" -> "max";
                    default -> throw new IllegalStateException("AP2 mode " + node.mode);
                };
                s.append("  ").append(out).append(" = ").append(function)
                        .append("(n").append(a).append(", n").append(b).append(");\n");
            }
            case CLAMP -> s.append("  ").append(out).append(" = clampf(n")
                    .append(ids.get(node.in.get(0))).append(", ").append(flt((float) node.numbers[0]))
                    .append(", ").append(flt((float) node.numbers[1])).append(");\n");
            case MAPPED -> {
                int in = ids.get(node.in.get(0));
                switch (node.mode) {
                    case "abs" -> s.append("  ").append(out).append(" = abs(n")
                            .append(in).append(");\n");
                    case "square" -> s.append("  ").append(out).append(" = fmul(n")
                            .append(in).append(", n").append(in).append(");\n");
                    case "cube" -> s.append("  ").append(out).append(" = fmul(fmul(n")
                            .append(in).append(", n").append(in).append("), n").append(in).append(");\n");
                    case "half_negative" -> s.append("  ").append(out).append(" = n").append(in)
                            .append(" > 0.0 ? n").append(in).append(" : fmul(n").append(in)
                            .append(", 0.5);\n");
                    case "quarter_negative" -> s.append("  ").append(out).append(" = n").append(in)
                            .append(" > 0.0 ? n").append(in).append(" : fmul(n").append(in)
                            .append(", 0.25);\n");
                    case "invert" -> s.append("  ").append(out).append(" = fdiv(1.0, n")
                            .append(in).append(");\n");
                    case "squeeze" -> {
                        s.append("  float c").append(id).append(" = clampf(n").append(in)
                                .append(", -1.0, 1.0);\n");
                        s.append("  ").append(out).append(" = fsub(fdiv(c").append(id)
                                .append(", 2.0), fdiv(fmul(fmul(c").append(id).append(", c")
                                .append(id).append("), c").append(id).append("), 24.0));\n");
                    }
                    default -> throw new IllegalStateException("mapped mode " + node.mode);
                }
            }
            case RANGE_CHOICE -> s.append("  ").append(out).append(" = (n")
                    .append(ids.get(node.in.get(0))).append(" >= ").append(flt((float) node.numbers[0]))
                    .append(" && n").append(ids.get(node.in.get(0))).append(" < ")
                    .append(flt((float) node.numbers[1]))
                    .append(") ? n").append(ids.get(node.in.get(1))).append(" : n")
                    .append(ids.get(node.in.get(2))).append(";\n");
            case INTERVAL_SELECT -> {
                int input = ids.get(node.in.get(0));
                String tail = "n" + ids.get(node.in.get(node.in.size() - 1));
                for (int i = node.numbers.length - 1; i >= 0; i--) {
                    tail = "(n" + input + " < " + flt((float) node.numbers[i]) + ") ? n"
                            + ids.get(node.in.get(i + 1)) + " : (" + tail + ")";
                }
                s.append("  ").append(out).append(" = ").append(tail).append(";\n");
            }
            case Y_GRADIENT -> {
                s.append("  float g").append(id).append(" = clampf(fdiv(fsub(float(y), ")
                        .append(flt((float) node.numbers[0])).append("), fsub(")
                        .append(flt((float) node.numbers[1])).append(", ")
                        .append(flt((float) node.numbers[0])).append(")), 0.0, 1.0);\n");
                s.append("  ").append(out).append(" = lerpf(g").append(id).append(", ")
                        .append(flt((float) node.numbers[2])).append(", ")
                        .append(flt((float) node.numbers[3])).append(");\n");
            }
            case NOISE -> {
                NoiseInfo info = noises.get(node.noise);
                if (info == null) {
                    s.append("  ").append(out).append(" = 0.0;\n");
                } else if (!node.shifted) {
                    s.append("  ").append(out).append(" = normalNoise(")
                            .append(info.baseA()).append("u, ").append(info.countA()).append("u, ")
                            .append(info.baseB()).append("u, ").append(info.countB()).append("u, ")
                            .append(flt(info.valueFactor())).append(", ").append(dbl(node.d0))
                            .append(", ").append(dbl(node.d1)).append(", x, y, z);\n");
                } else {
                    s.append("  double sx").append(id).append(" = double(x) * ").append(dbl(node.d0))
                            .append(" + double(n").append(ids.get(node.in.get(0))).append(");\n");
                    s.append("  double sy").append(id).append(" = double(y) * ").append(dbl(node.d1))
                            .append(" + double(n").append(ids.get(node.in.get(1))).append(");\n");
                    s.append("  double sz").append(id).append(" = double(z) * ").append(dbl(node.d0))
                            .append(" + double(n").append(ids.get(node.in.get(2))).append(");\n");
                    s.append("  ").append(out).append(" = normalNoisePoint(")
                            .append(info.baseA()).append("u, ").append(info.countA()).append("u, ")
                            .append(info.baseB()).append("u, ").append(info.countB()).append("u, ")
                            .append(flt(info.valueFactor())).append(", sx").append(id)
                            .append(", sy").append(id).append(", sz").append(id).append(");\n");
                }
            }
            case SHIFT -> {
                NoiseInfo info = noises.get(node.noise);
                if (info == null) {
                    s.append("  ").append(out).append(" = 0.0;\n");
                } else {
                    s.append("  ").append(out).append(" = fmul(4.0, normalNoise(")
                            .append(info.baseA()).append("u, ").append(info.countA()).append("u, ")
                            .append(info.baseB()).append("u, ").append(info.countB()).append("u, ")
                            .append(flt(info.valueFactor()))
                            .append(", 0.25, 0.25, x, y, z));\n");
                }
            }
            case SHIFT_A -> {
                NoiseInfo info = noises.get(node.noise);
                if (info == null) {
                    s.append("  ").append(out).append(" = 0.0;\n");
                } else {
                    s.append("  ").append(out).append(" = fmul(4.0, normalNoise(")
                            .append(info.baseA()).append("u, ").append(info.countA()).append("u, ")
                            .append(info.baseB()).append("u, ").append(info.countB()).append("u, ")
                            .append(flt(info.valueFactor()))
                            .append(", 0.25, 0.0, x, y, z));\n");
                }
            }
            case SHIFT_B -> {
                NoiseInfo info = noises.get(node.noise);
                if (info == null) {
                    s.append("  ").append(out).append(" = 0.0;\n");
                } else {
                    s.append("  ").append(out).append(" = fmul(4.0, normalNoiseSwapped(")
                            .append(info.baseA()).append("u, ").append(info.countA()).append("u, ")
                            .append(info.baseB()).append("u, ").append(info.countB()).append("u, ")
                            .append(flt(info.valueFactor())).append(", 0.25, x, z));\n");
                }
            }
            case SHIFTED_NOISE -> {
                NoiseInfo info = noises.get(node.noise);
                if (info == null) {
                    s.append("  ").append(out).append(" = 0.0;\n");
                } else {
                    s.append("  double sx").append(id).append(" = double(x) * ").append(dbl(node.d0))
                            .append(" + double(n").append(ids.get(node.in.get(0))).append(");\n");
                    s.append("  double sy").append(id).append(" = double(y) * ").append(dbl(node.d1))
                            .append(" + double(n").append(ids.get(node.in.get(1))).append(");\n");
                    s.append("  double sz").append(id).append(" = double(z) * ").append(dbl(node.d0))
                            .append(" + double(n").append(ids.get(node.in.get(2))).append(");\n");
                    s.append("  ").append(out).append(" = normalNoisePoint(")
                            .append(info.baseA()).append("u, ").append(info.countA()).append("u, ")
                            .append(info.baseB()).append("u, ").append(info.countB()).append("u, ")
                            .append(flt(info.valueFactor())).append(", sx").append(id)
                            .append(", sy").append(id).append(", sz").append(id).append(");\n");
                }
            }
            case SPLINE -> {
                if (node.spline instanceof DensityGraph262.SplineConstant constant) {
                    s.append("  ").append(out).append(" = ").append(flt(constant.value())).append(";\n");
                } else {
                    List<DensityGraph262.Node> coordinates = splineCoordinates(node.spline);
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
            case BLENDED_NOISE -> {
                int[] ranges = blended.get(node.blended);
                s.append("  ").append(out).append(" = blendedNoise(")
                        .append(ranges[0]).append("u, ").append(ranges[1]).append("u, ")
                        .append(ranges[2]).append("u);\n");
            }
            default -> throw new IllegalStateException("unhandled node " + node.kind);
        }
    }

    private static String dbl(double value) {
        return Double.toString(value) + "lf";
    }

    private static String flt(float value) {
        return "uintBitsToFloat(0x" + Integer.toHexString(Float.floatToRawIntBits(value)) + "u)";
    }
}
