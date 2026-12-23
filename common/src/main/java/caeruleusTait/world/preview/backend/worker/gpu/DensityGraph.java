// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker.gpu;

import it.unimi.dsi.fastutil.doubles.DoubleList;
import net.minecraft.util.CubicSpline;
import net.minecraft.util.Mth;
import net.minecraft.util.StringRepresentable;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.synth.BlendedNoise;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Explicit op graph for 1.20.1's density functions.
 *
 * <p>1.20.1 keeps the pre-refactor {@code DensityFunction} tree: most node
 * records are package-private, so this builder classifies nodes by their public
 * behaviour and by the ordered field layout of the class (mapping-independent),
 * never by field or class names. The evaluator mirrors vanilla's arithmetic op
 * for op: {@code Mth.lerp3} interpolation on the 4/8 cell lattice,
 * {@code CubicSpline} float math, and {@code NormalNoise} octave sums through
 * {@code NoiseHolder.getValue}.</p>
 *
 * <p>This class is the CPU side of the GPU work: the GLSL generator walks the
 * same node graph and the tests compare {@link #evalNode} against the
 * {@code NoiseChunk} height path bit for bit.</p>
 */
final class DensityGraph {

    enum Kind {
        CONSTANT,
        IDENTITY,
        AP2,
        CLAMP,
        MAPPED,
        RANGE_CHOICE,
        Y_GRADIENT,
        NOISE,
        SHIFT,
        SHIFT_A,
        SHIFT_B,
        SHIFTED_NOISE,
        WEIRD_SCALED,
        SPLINE,
        INTERVAL_SELECT,
        BLENDED_NOISE,
        INTERPOLATED,
        FLAT_CACHE,
        FIND_TOP_SURFACE
    }

    static final class Node {
        int id = -1;
        /** Set by the GPU scanner for outer interpolation nodes; -1 otherwise. */
        int gpuRootIndex = -1;
        Kind kind;
        String mode;
        final List<Node> in = new ArrayList<>(3);
        double[] numbers = new double[0];
        NormalNoise noise;
        double d0;
        double d1;
        boolean shifted;
        SplineTree spline;
        int cellXz;
        int cellY;
        BlendedRef blended;

        @Override
        public String toString() {
            return kind + (mode == null ? "" : "[" + mode + "]") + "#" + System.identityHashCode(this);
        }
    }

    sealed interface SplineTree permits SplineConstant, SplineMultipoint {
    }

    record SplineConstant(float value) implements SplineTree {
    }

    record SplineMultipoint(Node coordinate, float[] locations, float[] derivatives,
                            SplineTree[] values) implements SplineTree {
    }

    /** Legacy {@code BlendedNoise} octave stacks plus its five scalars. */
    record BlendedRef(PerlinNoise minLimit, PerlinNoise maxLimit, PerlinNoise main,
                      double xzMultiplier, double yMultiplier, double xzFactor,
                      double yFactor, double smearScaleMultiplier) {
    }

    private final Node root;
    private final List<Node> nodes;
    private final boolean gpuRenderable;

    private DensityGraph(Node root, List<Node> nodes, boolean gpuRenderable) {
        this.root = root;
        this.nodes = nodes;
        this.gpuRenderable = gpuRenderable;
    }

    Node root() {
        return root;
    }

    List<Node> nodes() {
        return nodes;
    }

    /**
     * True when every node can be expressed by the Vulkan kernels: only
     * {@code findTopSurface} and non-4/8 interpolation cells disable the path.
     * The scan still disables itself if the upper graph turns out to contain
     * unsupported leaves.
     */
    boolean gpuRenderable() {
        return gpuRenderable;
    }

    static DensityGraph build(DensityFunction function, NoiseSettings settings) {
        return build(function, settings, false);
    }

    /** Plain compute() semantics: cache/interpolation markers delegate to their input. */
    static DensityGraph buildPoint(DensityFunction function, NoiseSettings settings) {
        return build(function, settings, true);
    }

    /** NoiseChunk point context, retaining FlatCache's quart/Y=0 semantics. */
    static DensityGraph buildLegacySurface(DensityFunction function, NoiseSettings settings) {
        Builder builder = new Builder(settings, true, true);
        Node root = builder.build(function);
        return new DensityGraph(root, builder.nodes, builder.gpuRenderable);
    }

    private static DensityGraph build(DensityFunction function, NoiseSettings settings, boolean point) {
        Builder builder = new Builder(settings, point);
        Node root = builder.build(function);
        return new DensityGraph(root, builder.nodes, builder.gpuRenderable);
    }

    /** Evaluates a node exactly like vanilla's per-block {@code compute}. */
    static double evalNode(Node node, int x, int y, int z) {
        return new Evaluator().eval(node, x, y, z);
    }

    /** Request-local memoization; a shared DAG node is evaluated once per coordinate. */
    static final class Evaluator {
        private final Map<Node, Sample> samples = new IdentityHashMap<>();

        double eval(Node node, int x, int y, int z) {
            Sample sample = samples.get(node);
            if (sample != null && sample.valid && sample.x == x && sample.y == y && sample.z == z) {
                return sample.value;
            }
            if (sample == null) {
                sample = new Sample();
                samples.put(node, sample);
            }
            final double value = compute(node, x, y, z);
            sample.x = x;
            sample.y = y;
            sample.z = z;
            sample.value = value;
            sample.valid = true;
            return value;
        }

        private static final class Sample {
            int x, y, z;
            double value;
            boolean valid;
        }

        private double compute(Node node, int x, int y, int z) {
            switch (node.kind) {
                case CONSTANT:
                    return node.numbers.length == 0 ? 0.0 : node.numbers[0];
                case IDENTITY:
                    return eval(node.in.get(0), x, y, z);
                case AP2: {
                    final double a = eval(node.in.get(0), x, y, z);
                    return switch (node.mode) {
                        case "add" -> a + eval(node.in.get(1), x, y, z);
                        case "mul" -> a == 0.0 ? 0.0 : a * eval(node.in.get(1), x, y, z);
                        // MulOrAdd folds a constant argument into plain arithmetic
                        // without Ap2's zero shortcut.
                        case "mul_plain" -> a * eval(node.in.get(1), x, y, z);
                        // Vanilla's min/max short-circuit on the second operand's
                        // static bound; plain min/max is the same value.
                        case "min" -> Math.min(a, eval(node.in.get(1), x, y, z));
                        case "max" -> Math.max(a, eval(node.in.get(1), x, y, z));
                        default -> throw new IllegalStateException("AP2 mode " + node.mode);
                    };
                }
                case CLAMP:
                    return Mth.clamp(eval(node.in.get(0), x, y, z), node.numbers[0], node.numbers[1]);
                case MAPPED: {
                    final double a = eval(node.in.get(0), x, y, z);
                    return switch (node.mode) {
                        case "abs" -> Math.abs(a);
                        case "square" -> a * a;
                        case "cube" -> a * a * a;
                        case "half_negative" -> a > 0.0 ? a : a * 0.5;
                        case "quarter_negative" -> a > 0.0 ? a : a * 0.25;
                        case "invert" -> 1.0 / a;
                        case "squeeze" -> {
                            final double e = Mth.clamp(a, -1.0, 1.0);
                            yield e / 2.0 - e * e * e / 24.0;
                        }
                        default -> throw new IllegalStateException("mapped mode " + node.mode);
                    };
                }
                case RANGE_CHOICE: {
                    final double a = eval(node.in.get(0), x, y, z);
                    return a >= node.numbers[0] && a < node.numbers[1]
                            ? eval(node.in.get(1), x, y, z)
                            : eval(node.in.get(2), x, y, z);
                }
                case Y_GRADIENT:
                    return Mth.clampedMap(y, node.numbers[0], node.numbers[1],
                            node.numbers[2], node.numbers[3]);
                case NOISE:
                    if (node.noise == null) {
                        return 0.0;
                    }
                    if (node.shifted) {
                        final double nx = x * node.d0 + eval(node.in.get(0), x, y, z);
                        final double ny = y * node.d1 + eval(node.in.get(1), x, y, z);
                        final double nz = z * node.d0 + eval(node.in.get(2), x, y, z);
                        return node.noise.getValue(nx, ny, nz);
                    }
                    return node.noise.getValue(x * node.d0, y * node.d1, z * node.d0);
                case SHIFT:
                    return node.noise.getValue(x * 0.25, y * 0.25, z * 0.25) * 4.0;
                case SHIFT_A:
                    return node.noise.getValue(x * 0.25, 0.0, z * 0.25) * 4.0;
                case SHIFT_B:
                    return node.noise.getValue(z * 0.25, x * 0.25, 0.0) * 4.0;
                case SHIFTED_NOISE:
                    if (node.noise == null) {
                        return 0.0;
                    }
                    return node.noise.getValue(
                            x * node.d0 + eval(node.in.get(0), x, y, z),
                            y * node.d1 + eval(node.in.get(1), x, y, z),
                            z * node.d0 + eval(node.in.get(2), x, y, z));
                case WEIRD_SCALED: {
                    if (node.noise == null) {
                        return 0.0;
                    }
                    // 1.20.1's weird_scaled_sampler: the input picks a rarity
                    // divisor, then the noise is sampled at block/rarity.
                    final double value = eval(node.in.get(0), x, y, z);
                    final double rarity = "type_2".equals(node.mode)
                            ? rarity2D(value) : rarity3D(value);
                    return rarity * Math.abs(node.noise.getValue(
                            x / rarity, y / rarity, z / rarity));
                }
                case SPLINE:
                    return evalSpline(node.spline, x, y, z);
                case INTERVAL_SELECT: {
                    final double a = eval(node.in.get(0), x, y, z);
                    for (int i = 0; i < node.numbers.length; i++) {
                        if (a < node.numbers[i]) {
                            return eval(node.in.get(i + 1), x, y, z);
                        }
                    }
                    return eval(node.in.get(node.in.size() - 1), x, y, z);
                }
                case BLENDED_NOISE:
                    return evalBlended(node.blended, x, y, z);
                case INTERPOLATED:
                    return evalInterpolated(node, x, y, z);
                case FLAT_CACHE:
                    return eval(node.in.get(0),
                            x - Math.floorMod(x, node.cellXz), 0,
                            z - Math.floorMod(z, node.cellXz));
                case FIND_TOP_SURFACE: {
                    final int lower = (int) node.numbers[0];
                    final int cell = (int) node.numbers[1];
                    final int top = Mth.floor(eval(node.in.get(1), x, y, z) / cell) * cell;
                    if (top <= lower) return lower;
                    for (int sampleY = top; sampleY >= lower; sampleY -= cell) {
                        if (eval(node.in.get(0), x, sampleY, z) > 0.0) return sampleY;
                    }
                    return lower;
                }
                default:
                    throw new IllegalStateException("unhandled node " + node.kind);
            }
        }

        private double evalInterpolated(Node node, int x, int y, int z) {
            final int cellXz = node.cellXz;
            final int cellY = node.cellY;
            final int xIn = Math.floorMod(x, cellXz);
            final int yIn = Math.floorMod(y, cellY);
            final int zIn = Math.floorMod(z, cellXz);
            final Node input = node.in.get(0);
            if (xIn == 0 && yIn == 0 && zIn == 0) {
                return eval(input, x, y, z);
            }
            final int x0 = x - xIn;
            final int y0 = y - yIn;
            final int z0 = z - zIn;
            final double fx = (double) xIn / (double) cellXz;
            final double fy = (double) yIn / (double) cellY;
            final double fz = (double) zIn / (double) cellXz;
            // 1.20.1's NoiseInterpolator.compute calls Mth.lerp3, i.e. x inner,
            // y middle, z outer. The order is load-bearing for float equality.
            return Mth.lerp3(fx, fy, fz,
                    eval(input, x0, y0, z0),
                    eval(input, x0 + cellXz, y0, z0),
                    eval(input, x0, y0 + cellY, z0),
                    eval(input, x0 + cellXz, y0 + cellY, z0),
                    eval(input, x0, y0, z0 + cellXz),
                    eval(input, x0 + cellXz, y0, z0 + cellXz),
                    eval(input, x0, y0 + cellY, z0 + cellXz),
                    eval(input, x0 + cellXz, y0 + cellY, z0 + cellXz));
        }

        private float evalSpline(SplineTree tree, int x, int y, int z) {
            if (tree instanceof SplineConstant constant) {
                return constant.value();
            }
            SplineMultipoint multipoint = (SplineMultipoint) tree;
            float input = (float) eval(multipoint.coordinate(), x, y, z);
            float[] locations = multipoint.locations();
            int start = Mth.binarySearch(0, locations.length, i -> input < locations[i]) - 1;
            int last = locations.length - 1;
            if (start < 0) {
                return linearExtend(input, locations[0],
                        evalSpline(multipoint.values()[0], x, y, z), multipoint.derivatives()[0]);
            }
            if (start == last) {
                return linearExtend(input, locations[last],
                        evalSpline(multipoint.values()[last], x, y, z), multipoint.derivatives()[last]);
            }
            float x1 = locations[start];
            float x2 = locations[start + 1];
            float t = (input - x1) / (x2 - x1);
            float y1 = evalSpline(multipoint.values()[start], x, y, z);
            float y2 = evalSpline(multipoint.values()[start + 1], x, y, z);
            float d1 = multipoint.derivatives()[start];
            float d2 = multipoint.derivatives()[start + 1];
            float a = d1 * (x2 - x1) - (y2 - y1);
            float b = -d2 * (x2 - x1) + (y2 - y1);
            return Mth.lerp(t, y1, y2) + t * (1.0F - t) * Mth.lerp(t, a, b);
        }

    }

    private static float linearExtend(float input, float location, float value, float derivative) {
        return derivative == 0.0F ? value : value + derivative * (input - location);
    }

    private static double evalBlended(BlendedRef ref, int x, int y, int z) {
        final double limitX = x * ref.xzMultiplier();
        final double limitY = y * ref.yMultiplier();
        final double limitZ = z * ref.xzMultiplier();
        final double mainX = limitX / ref.xzFactor();
        final double mainY = limitY / ref.yFactor();
        final double mainZ = limitZ / ref.xzFactor();
        final double limitSmear = ref.yMultiplier() * ref.smearScaleMultiplier();
        final double mainSmear = limitSmear / ref.yFactor();
        double blendMin = 0.0;
        double blendMax = 0.0;
        double mainNoiseValue = 0.0;
        double pow = 1.0;

        for (int i = 0; i < 8; i++) {
            final PerlinNoise octave = ref.main();
            final var noise = octave.getOctaveNoise(i);
            if (noise != null) {
                mainNoiseValue += noise.noise(
                        PerlinNoise.wrap(mainX * pow), PerlinNoise.wrap(mainY * pow),
                        PerlinNoise.wrap(mainZ * pow), mainSmear * pow, mainY * pow) / pow;
            }
            pow /= 2.0;
        }

        final double factor = (mainNoiseValue / 10.0 + 1.0) / 2.0;
        final boolean isMax = factor >= 1.0;
        final boolean isMin = factor <= 0.0;
        pow = 1.0;

        for (int i = 0; i < 16; i++) {
            final double wx = PerlinNoise.wrap(limitX * pow);
            final double wy = PerlinNoise.wrap(limitY * pow);
            final double wz = PerlinNoise.wrap(limitZ * pow);
            final double yScalePow = limitSmear * pow;
            if (!isMax) {
                final var minNoise = ref.minLimit().getOctaveNoise(i);
                if (minNoise != null) {
                    blendMin += minNoise.noise(wx, wy, wz, yScalePow, limitY * pow) / pow;
                }
            }
            if (!isMin) {
                final var maxNoise = ref.maxLimit().getOctaveNoise(i);
                if (maxNoise != null) {
                    blendMax += maxNoise.noise(wx, wy, wz, yScalePow, limitY * pow) / pow;
                }
            }
            pow /= 2.0;
        }

        // 1.20.1's Mth.clampedLerp takes (start, end, delta).
        return Mth.clampedLerp(blendMin / 512.0, blendMax / 512.0, factor) / 128.0;
    }

    /** 1.20.1's {@code WeirdScaledSampler} rarity for {@code type_1}. */
    private static double rarity3D(double value) {
        if (value < -0.5) return 0.75;
        if (value < 0.0) return 1.0;
        if (value < 0.5) return 1.5;
        return 2.0;
    }

    /** 1.20.1's {@code WeirdScaledSampler} rarity for {@code type_2}. */
    private static double rarity2D(double value) {
        if (value < -0.75) return 0.5;
        if (value < -0.5) return 0.75;
        if (value < 0.5) return 1.0;
        if (value < 0.75) return 2.0;
        return 3.0;
    }

    // ------------------------------------------------------------------
    // Builder: classification by public behaviour and field layout.
    // ------------------------------------------------------------------

    private static final class Builder {
        private final NoiseSettings settings;
        private final Map<DensityFunction, Node> built = new IdentityHashMap<>();
        private final List<Node> nodes = new ArrayList<>();
        private boolean gpuRenderable = true;

        private final boolean point;
        private final boolean legacySurface;

        private Builder(NoiseSettings settings, boolean point) {
            this(settings, point, false);
        }

        private Builder(NoiseSettings settings, boolean point, boolean legacySurface) {
            this.settings = settings;
            this.point = point;
            this.legacySurface = legacySurface;
        }

        private Node build(DensityFunction function) {
            Node existing = built.get(function);
            if (existing != null) {
                return existing;
            }
            Node node = new Node();
            built.put(function, node);
            nodes.add(node);

            if (function instanceof DensityFunctions.MarkerOrMarked marked) {
                if (point) {
                    String type = ((StringRepresentable) marked.type()).getSerializedName();
                    node.kind = legacySurface && type.equals("flat_cache") ? Kind.FLAT_CACHE : Kind.IDENTITY;
                    if (node.kind == Kind.FLAT_CACHE) node.cellXz = 4;
                    node.in.add(build(marked.wrapped()));
                    return node;
                }
                // Marker.Type is package-private; the public interface is enough.
                String type = ((StringRepresentable) marked.type()).getSerializedName();
                switch (type) {
                    case "interpolated" -> {
                        node.kind = Kind.INTERPOLATED;
                        node.cellXz = settings.getCellWidth();
                        node.cellY = settings.getCellHeight();
                        node.in.add(build(marked.wrapped()));
                        if (node.cellXz != 4 || node.cellY != 8) {
                            gpuRenderable = false;
                        }
                    }
                    case "flat_cache" -> {
                        node.kind = Kind.FLAT_CACHE;
                        node.cellXz = 4;
                        node.in.add(build(marked.wrapped()));
                    }
                    case "cache_2d" -> {
                        node.kind = Kind.IDENTITY;
                        Node child = build(marked.wrapped());
                        if (!isYInvariant(child)) {
                            gpuRenderable = false;
                        }
                        node.in.add(child);
                    }
                    case "cache_once", "cache_all_in_cell", "blend_density" -> {
                        node.kind = Kind.IDENTITY;
                        node.in.add(build(marked.wrapped()));
                    }
                    default -> {
                        node.kind = Kind.IDENTITY;
                        node.in.add(build(marked.wrapped()));
                    }
                }
                return node;
            }
            if (function instanceof DensityFunctions.HolderHolder holderHolder) {
                node.kind = Kind.IDENTITY;
                node.in.add(build(holderHolder.function().value()));
                return node;
            }
            if (function instanceof DensityFunctions.Spline spline) {
                node.kind = Kind.SPLINE;
                node.spline = buildSpline(spline.spline());
                return node;
            }
            if (function instanceof BlendedNoise blended) {
                node.kind = Kind.BLENDED_NOISE;
                node.blended = blendedRef(blended);
                return node;
            }
            if (function == DensityFunctions.BeardifierMarker.INSTANCE) {
                node.kind = Kind.CONSTANT;
                node.numbers = new double[]{0.0};
                return node;
            }
            if (function.getClass() == BLEND_ALPHA_CLASS) {
                node.kind = Kind.CONSTANT;
                node.numbers = new double[]{1.0};
                return node;
            }
            if (function.getClass() == BLEND_OFFSET_CLASS) {
                node.kind = Kind.CONSTANT;
                node.numbers = new double[]{0.0};
                return node;
            }
            if (function.getClass() == BLEND_DENSITY_CLASS) {
                // 1.20.1 keeps BlendDensity as a record (shape F) rather than a
                // marker. Previews run with Blender.empty(), whose blendDensity
                // returns the input value unchanged.
                node.kind = Kind.IDENTITY;
                node.in.add(build(child(instanceFields(function.getClass()).get(0), function)));
                return node;
            }

            List<Field> fields = instanceFields(function.getClass());
            String shape = shape(fields);
            switch (shape) {
                case "D" -> {
                    node.kind = Kind.CONSTANT;
                    node.numbers = new double[]{function.minValue()};
                }
                case "FDD" -> {
                    node.kind = Kind.CLAMP;
                    node.numbers = new double[]{function.minValue(), function.maxValue()};
                    node.in.add(build(child(fields.get(0), function)));
                }
                case "EFDD" -> {
                    node.kind = Kind.MAPPED;
                    node.mode = serializedName(fields.get(0), function);
                    node.in.add(build(child(fields.get(1), function)));
                }
                case "FDDFF" -> {
                    node.kind = Kind.RANGE_CHOICE;
                    node.numbers = new double[]{dbl(fields.get(1), function), dbl(fields.get(2), function)};
                    node.in.add(build(child(fields.get(0), function)));
                    node.in.add(build(child(fields.get(3), function)));
                    node.in.add(build(child(fields.get(4), function)));
                }
                case "IIDD" -> {
                    node.kind = Kind.Y_GRADIENT;
                    node.numbers = new double[]{
                            intVal(fields.get(0), function), intVal(fields.get(1), function),
                            dbl(fields.get(2), function), dbl(fields.get(3), function)};
                }
                case "NDD" -> {
                    node.kind = Kind.NOISE;
                    DensityFunction.NoiseHolder holder =
                            (DensityFunction.NoiseHolder) childObject(fields.get(0), function);
                    node.noise = holder.noise();
                    node.d0 = dbl(fields.get(1), function);
                    node.d1 = dbl(fields.get(2), function);
                    node.numbers = new double[]{node.d0, node.d1};
                }
                case "FNE" -> {
                    // WeirdScaledSampler: input, noise holder, rarity mapper enum.
                    node.kind = Kind.WEIRD_SCALED;
                    node.in.add(build(child(fields.get(0), function)));
                    DensityFunction.NoiseHolder holder =
                            (DensityFunction.NoiseHolder) childObject(fields.get(1), function);
                    node.noise = holder.noise();
                    node.mode = serializedName(fields.get(2), function);
                }
                case "N" -> {
                    DensityFunction.NoiseHolder holder =
                            (DensityFunction.NoiseHolder) childObject(fields.get(0), function);
                    node.noise = holder.noise();
                    node.kind = shiftKind(function, holder);
                    if (node.kind == null) {
                        throw new IllegalStateException("cannot classify shift node");
                    }
                }
                case "FFFDDN" -> {
                    node.kind = Kind.SHIFTED_NOISE;
                    node.in.add(build(child(fields.get(0), function)));
                    node.in.add(build(child(fields.get(1), function)));
                    node.in.add(build(child(fields.get(2), function)));
                    node.d0 = dbl(fields.get(3), function);
                    node.d1 = dbl(fields.get(4), function);
                    DensityFunction.NoiseHolder holder =
                            (DensityFunction.NoiseHolder) childObject(fields.get(5), function);
                    node.noise = holder.noise();
                    node.numbers = new double[]{node.d0, node.d1};
                }
                case "FPL" -> {
                    node.kind = Kind.INTERVAL_SELECT;
                    node.in.add(build(child(fields.get(0), function)));
                    DoubleList thresholds = (DoubleList) childObject(fields.get(1), function);
                    node.numbers = new double[thresholds.size()];
                    for (int i = 0; i < node.numbers.length; i++) {
                        node.numbers[i] = thresholds.getDouble(i);
                    }
                    @SuppressWarnings("unchecked")
                    List<DensityFunction> functions = (List<DensityFunction>) childObject(fields.get(2), function);
                    for (DensityFunction candidate : functions) {
                        node.in.add(build(candidate));
                    }
                }
                case "EFFDD" -> {
                    // 1.20.1's TwoArgumentSimpleFunction interface is package-private;
                    // Ap2's record layout is the mapping-independent handle. The first
                    // field is the ADD/MUL/MIN/MAX enum (StringRepresentable).
                    node.kind = Kind.AP2;
                    node.mode = serializedName(fields.get(0), function);
                    node.in.add(build(child(fields.get(1), function)));
                    node.in.add(build(child(fields.get(2), function)));
                }
                case "EFDDD" -> {
                    // MulOrAdd: (MUL|ADD), input, min, max, folded constant argument.
                    // The type enum is package-private and neither StringRepresentable
                    // nor name()-stable, so compare the enum constants by identity
                    // against instances built by the public factories.
                    node.kind = Kind.AP2;
                    final Node input = build(child(fields.get(1), function));
                    node.in.add(input);
                    node.in.add(constantNode(dbl(fields.get(4), function)));
                    node.mode = mulOrAddMode(childObject(fields.get(0), function));
                }
                case "FFII" -> {
                    node.kind = Kind.FIND_TOP_SURFACE;
                    node.in.add(build(child(fields.get(0), function)));
                    node.in.add(build(child(fields.get(1), function)));
                    node.numbers = new double[]{
                            intVal(fields.get(2), function), intVal(fields.get(3), function)};
                    if (!point) gpuRenderable = false;
                }
                default -> throw new IllegalStateException(
                        "unhandled density function " + function.getClass() + " shape " + shape);
            }
            return node;
        }

        private Node constantNode(double value) {
            final Node node = new Node();
            node.kind = Kind.CONSTANT;
            node.numbers = new double[]{value};
            nodes.add(node);
            return node;
        }

        /**
         * MulOrAdd folds {@code add(constant, x)} into a record without the
         * public type enum. Probe the node against both candidate formulas at
         * fixed points; the input node is already built, so its value is exact.
         */
        /**
         * MulOrAdd folds {@code add(constant, x)} into a record without the
         * public type enum. The enum constants are singletons, so a probe built
         * through the public factory classifies the mode by identity, which is
         * independent of mappings and of the cache markers inside the input.
         */
        private static String mulOrAddMode(Object specificType) {
            if (specificType == MUL_OR_ADD_ADD) {
                return "add";
            }
            if (specificType == MUL_OR_ADD_MUL) {
                return "mul_plain";
            }
            throw new IllegalStateException("cannot classify MulOrAdd node");
        }

        private SplineTree buildSpline(
                CubicSpline<DensityFunctions.Spline.Point, DensityFunctions.Spline.Coordinate> spline) {
            if (spline instanceof CubicSpline.Constant<?, ?> constant) {
                return new SplineConstant(((CubicSpline.Constant<DensityFunctions.Spline.Point,
                        DensityFunctions.Spline.Coordinate>) constant).value());
            }
            CubicSpline.Multipoint<?, ?> multipoint = (CubicSpline.Multipoint<?, ?>) spline;
            // 1.20.1 stores the spline coordinate input behind a Holder.
            Node coordinate = build(((DensityFunctions.Spline.Coordinate) multipoint.coordinate())
                    .function().value());
            @SuppressWarnings("unchecked")
            List<CubicSpline<DensityFunctions.Spline.Point, DensityFunctions.Spline.Coordinate>> values =
                    (List<CubicSpline<DensityFunctions.Spline.Point, DensityFunctions.Spline.Coordinate>>)
                            (List<?>) multipoint.values();
            SplineTree[] children = new SplineTree[values.size()];
            for (int i = 0; i < values.size(); i++) {
                children[i] = buildSpline(values.get(i));
            }
            return new SplineMultipoint(coordinate, multipoint.locations(), multipoint.derivatives(), children);
        }

        private BlendedRef blendedRef(BlendedNoise blended) {
            List<PerlinNoise> noises = new ArrayList<>(3);
            List<Double> doubles = new ArrayList<>(5);
            for (Field field : instanceFields(blended.getClass())) {
                try {
                    if (field.getType() == PerlinNoise.class) {
                        noises.add((PerlinNoise) field.get(blended));
                    } else if (field.getType() == double.class && doubles.size() < 5) {
                        doubles.add(field.getDouble(blended));
                    }
                } catch (IllegalAccessException e) {
                    throw new IllegalStateException("cannot read BlendedNoise", e);
                }
            }
            if (noises.size() != 3 || doubles.size() != 5) {
                throw new IllegalStateException("unexpected BlendedNoise layout");
            }
            return new BlendedRef(noises.get(0), noises.get(1), noises.get(2),
                    doubles.get(0), doubles.get(1), doubles.get(2), doubles.get(3), doubles.get(4));
        }

        /**
         * Shift/ShiftA/ShiftB share one field layout. Their {@code compute}
         * differs only in which axis feeds y=0, so classify by evaluating the
         * node and the three candidate formulas at two probe positions.
         */
        private Kind shiftKind(DensityFunction function, DensityFunction.NoiseHolder holder) {
            Kind decided = null;
            for (int[] p : new int[][]{{1, 2, 3}, {-5, 7, 11}}) {
                double actual = function.compute(context(p[0], p[1], p[2]));
                double[] values = {
                        holder.getValue(p[0] * 0.25, p[1] * 0.25, p[2] * 0.25) * 4.0,
                        holder.getValue(p[0] * 0.25, 0.0, p[2] * 0.25) * 4.0,
                        holder.getValue(p[2] * 0.25, p[0] * 0.25, 0.0) * 4.0};
                Kind match = null;
                int matches = 0;
                for (int i = 0; i < values.length; i++) {
                    if (actual == values[i]) {
                        matches++;
                        match = i == 0 ? Kind.SHIFT : (i == 1 ? Kind.SHIFT_A : Kind.SHIFT_B);
                    }
                }
                if (matches != 1) {
                    throw new IllegalStateException("ambiguous shift node (matches=" + matches + ")");
                }
                if (decided != null && decided != match) {
                    throw new IllegalStateException("inconsistent shift classification");
                }
                decided = match;
            }
            return decided;
        }
    }

    static boolean isYInvariant(Node node) {
        switch (node.kind) {
            case Y_GRADIENT, INTERPOLATED, BLENDED_NOISE, FIND_TOP_SURFACE -> {
                return false;
            }
            case SHIFT -> {
                return false;
            }
            case WEIRD_SCALED -> {
                return false;
            }
            case NOISE -> {
                if (node.d1 != 0.0) {
                    return false;
                }
            }
            default -> {
            }
        }
        for (Node child : node.in) {
            if (!isYInvariant(child)) {
                return false;
            }
        }
        return true;
    }

    /** True when {@code leaf} is one of the noise kinds that need a layer range. */
    static boolean isNoiseLeaf(Node node) {
        return switch (node.kind) {
            case NOISE, SHIFT, SHIFT_A, SHIFT_B, SHIFTED_NOISE, WEIRD_SCALED -> true;
            default -> false;
        };
    }

    // ------------------------------------------------------------------
    // Reflection helpers: field order and types only, never names.
    // ------------------------------------------------------------------

    private static final Class<?> BLEND_ALPHA_CLASS = DensityFunctions.blendAlpha().getClass();
    private static final Class<?> BLEND_OFFSET_CLASS = DensityFunctions.blendOffset().getClass();
    private static final Class<?> BLEND_DENSITY_CLASS =
            DensityFunctions.blendDensity(DensityFunctions.zero()).getClass();
    /**
     * {@code MulOrAdd.Type} singletons, obtained through the public factories so
     * each node's type can be compared by identity.
     */
    private static final Object MUL_OR_ADD_ADD = mulOrAddType(
            DensityFunctions.add(DensityFunctions.constant(0.0), DensityFunctions.zero()));
    private static final Object MUL_OR_ADD_MUL = mulOrAddType(
            DensityFunctions.mul(DensityFunctions.constant(0.0), DensityFunctions.zero()));

    private static Object mulOrAddType(DensityFunction function) {
        try {
            Field field = instanceFields(function.getClass()).get(0);
            return field.get(function);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("cannot read MulOrAdd type", e);
        }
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

    private static String shape(List<Field> fields) {
        StringBuilder shape = new StringBuilder(fields.size());
        for (Field field : fields) {
            Class<?> type = field.getType();
            if (type == double.class) {
                shape.append('D');
            } else if (type == int.class) {
                shape.append('I');
            } else if (type == DensityFunction.class) {
                shape.append('F');
            } else if (type == DensityFunction.NoiseHolder.class) {
                shape.append('N');
            } else if (type == DoubleList.class) {
                shape.append('P');
            } else if (type == List.class) {
                shape.append('L');
            } else if (type.isEnum()) {
                shape.append('E');
            } else {
                shape.append('?');
            }
        }
        return shape.toString();
    }

    private static Object childObject(Field field, Object owner) {
        try {
            return field.get(owner);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("cannot read field " + field.getType(), e);
        }
    }

    private static DensityFunction child(Field field, Object owner) {
        Object value = childObject(field, owner);
        if (value instanceof DensityFunction function) {
            return function;
        }
        throw new IllegalStateException("field is not a density function: " + value);
    }

    private static double dbl(Field field, Object owner) {
        try {
            return field.getDouble(owner);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("cannot read double field", e);
        }
    }

    private static int intVal(Field field, Object owner) {
        try {
            return field.getInt(owner);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("cannot read int field", e);
        }
    }

    private static String serializedName(Field field, Object owner) {
        Object value = childObject(field, owner);
        if (value instanceof StringRepresentable representable) {
            return representable.getSerializedName();
        }
        throw new IllegalStateException("field is not a StringRepresentable: " + value);
    }

    private static DensityFunction.FunctionContext context(int x, int y, int z) {
        return new DensityFunction.FunctionContext() {
            @Override
            public int blockX() {
                return x;
            }

            @Override
            public int blockY() {
                return y;
            }

            @Override
            public int blockZ() {
                return z;
            }
        };
    }
}
