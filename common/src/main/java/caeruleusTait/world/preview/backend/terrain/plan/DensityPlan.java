// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.terrain.plan;

import it.unimi.dsi.fastutil.doubles.Double2DoubleFunction;
import it.unimi.dsi.fastutil.doubles.DoubleList;
import net.minecraft.core.Holder;
import net.minecraft.util.KeyDispatchDataCodec;
import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.synth.ImprovedNoise;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.IntToDoubleFunction;

/**
 * A flat, inspectable plan of a vanilla density-function graph.
 *
 * <p>This is the reference layer for a future GPU density evaluator. It walks
 * the graph once, turns the supported node types into <b>explicit ops</b>
 * (kind, child slots, numeric parameters), and records each node's cache
 * marker. Nodes whose type is not translated stay as {@link OpKind#HOST} and
 * fall back to the vanilla {@code compute()} call, so the plan always matches
 * vanilla while the op coverage grows.</p>
 *
 * <p>The build uses {@code mapAll}: every rebuilt node is replaced by a proxy,
 * so nodes left as HOST still run vanilla's formulas with their children
 * routed through the plan. Structural equality dedupe collapses the shared
 * subtree into a DAG (the overworld graph is 124-215 nodes, not the 5.7k
 * visits {@code mapAll} makes).</p>
 *
 * <p>Interpolation: an {@code Interpolated} marker samples its base value at
 * the eight corners of the noise cell containing the query position and
 * interpolates with {@link Mth#lerp3}. The geometry comes from the dimension's
 * {@code NoiseSettings}. The plan is single-threaded.</p>
 */
public final class DensityPlan {

    /** Cell geometry of the interpolated density grid. */
    public record Geometry(int cellWidth, int cellHeight, int minY, boolean interpolate) {
        public Geometry {
            if (cellWidth <= 0 || cellHeight <= 0) {
                throw new IllegalArgumentException("cell size must be positive");
            }
        }
    }

    /** Explicit operation kinds; {@code HOST} keeps the vanilla compute path. */
    public enum OpKind {
        CONSTANT, IDENTITY, AP2, CLAMP, MAPPED, MUL_OR_ADD, RANGE_CHOICE,
        Y_GRADIENT, NOISE, SHIFT, SHIFTED_NOISE, WEIRD_SCALED, SPLINE,
        INTERVAL_SELECT, BLENDED_NOISE, HOST
    }

    /** One explicit operation: child nodes plus constant parameters. */
    public static final class Op {
        public final OpKind kind;
        public final String mode;
        public final Object ref;
        public final double[] numbers;
        public final Node[] inputs;

        private Op(OpKind kind, String mode, Object ref, double[] numbers, Node... inputs) {
            this.kind = kind;
            this.mode = mode;
            this.ref = ref;
            this.numbers = numbers == null ? new double[0] : numbers;
            this.inputs = inputs == null ? new Node[0] : inputs;
        }

        @Override
        public String toString() {
            return kind + (mode == null ? "" : "[" + mode + "]");
        }
    }

    private record WeirdRef(DensityFunction.NoiseHolder noise, Double2DoubleFunction mapper) {
    }

    /** The three octave stacks of a legacy {@code BlendedNoise}. */
    private record BlendedRef(PerlinNoise minLimit, PerlinNoise maxLimit, PerlinNoise main) {
    }

    /**
     * Static form of a vanilla {@code CubicSpline}: locations, derivatives and
     * nested values, with each multipoint's coordinate kept as an input slot.
     * Nested splines may use different coordinates, so every multipoint owns an
     * input index; equal coordinates are deduplicated later by the scheduler.
     *
     * <p>The math is deliberately float-for-float the vanilla one: the spline
     * stores floats and both {@code Mth.lerp} and the interval search run in
     * float, so widening to double would not reproduce the last bits.</p>
     */
    private static final class SplineTree {
        private final boolean constant;
        private final float value;
        private final int inputIndex;
        private final float[] locations;
        private final float[] derivatives;
        private final SplineTree[] values;

        private SplineTree(float value) {
            this.constant = true;
            this.value = value;
            this.inputIndex = -1;
            this.locations = null;
            this.derivatives = null;
            this.values = null;
        }

        private SplineTree(int inputIndex, float[] locations, float[] derivatives, SplineTree[] values) {
            this.constant = false;
            this.value = 0.0F;
            this.inputIndex = inputIndex;
            this.locations = locations;
            this.derivatives = derivatives;
            this.values = values;
        }
    }

    private final Geometry geometry;
    private final List<Node> allNodes = new ArrayList<>();
    private final Map<DensityFunction, Node> proxyToNode = new IdentityHashMap<>();
    private final Map<DensityFunction, Node> rebuiltToNode = new java.util.HashMap<>();
    private final FunctionContextImpl context = new FunctionContextImpl();
    private Node root;

    private DensityPlan(Geometry geometry) {
        this.geometry = geometry;
    }

    /**
     * Builds a plan for {@code root}. {@code interpolate=false} is useful to
     * validate the graph extraction against a direct {@code compute()} call.
     */
    public static DensityPlan of(DensityFunction root, Geometry geometry) {
        final DensityPlan plan = new DensityPlan(geometry);
        final DensityFunction proxy = root.mapAll(plan::rebuild);
        plan.root = plan.proxyToNode.get(proxy);
        if (plan.root == null) {
            throw new IllegalStateException("mapAll did not return a plan proxy");
        }
        plan.collectEdges();
        plan.buildOps();
        return plan;
    }

    /** Evaluates the planned root at a block position. */
    public double sample(int x, int y, int z) {
        return root.eval(x, y, z);
    }

    public Node root() {
        return root;
    }

    public Geometry geometry() {
        return geometry;
    }

    public int nodeCount() {
        return allNodes.size();
    }

    /** All planned nodes, for the dump and the op cross-check. */
    public List<Node> nodes() {
        return List.copyOf(allNodes);
    }

    /** Node count per rebuilt source class, for the plan dump. */
    public Map<String, Integer> nodeCensus() {
        final Map<String, Integer> census = new TreeMap<>();
        for (Node node : allNodes) {
            census.merge(node.source().getClass().getSimpleName(), 1, Integer::sum);
        }
        return census;
    }

    /** Marker count per marker type; absent markers are omitted. */
    public Map<String, Integer> markerCensus() {
        final Map<String, Integer> census = new TreeMap<>();
        for (Node node : allNodes) {
            if (node.marker() != null) {
                census.merge(node.marker(), 1, Integer::sum);
            }
        }
        return census;
    }

    /** Op count per explicit kind (HOST included), for the IR dump. */
    public Map<String, Integer> opCensus() {
        final Map<String, Integer> census = new TreeMap<>();
        for (Node node : allNodes) {
            census.merge(node.op() == null ? "NONE" : node.op().kind.name(), 1, Integer::sum);
        }
        return census;
    }

    private DensityFunction rebuild(DensityFunction rebuilt) {
        // mapAll rebuilds shared subgraphs into separate objects; a structural
        // equality lookup restores the DAG (the graph shares most of its
        // subtree through Holder wrappers).
        final Node existing = rebuiltToNode.get(rebuilt);
        if (existing != null) {
            return existing.proxy();
        }
        final Node node = new Node(rebuilt);
        if (rebuilt instanceof DensityFunctions.MarkerOrMarked marked) {
            node.marker = String.valueOf(marked.type());
        }
        allNodes.add(node);
        proxyToNode.put(node.proxy(), node);
        rebuiltToNode.put(rebuilt, node);
        return node.proxy();
    }

    /**
     * Best-effort child edges for the plan dump. Reads the rebuilt node's
     * direct fields and resolves any plan proxies among them. Spline
     * coordinates live inside a {@code CubicSpline} and are added by
     * {@link #splineOp} instead; any that the dump misses do not affect
     * evaluation, which routes through the op inputs regardless.
     */
    private void collectEdges() {
        for (Node node : allNodes) {
            for (Field field : node.source.getClass().getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                try {
                    field.setAccessible(true);
                    addEdge(node, field.get(node.source));
                } catch (ReflectiveOperationException | RuntimeException ignored) {
                    // Best-effort only.
                }
            }
        }
    }

    private void addEdge(Node parent, Object value) {
        if (value instanceof DensityFunction df) {
            final Node child = proxyToNode.get(df);
            if (child != null && !parent.children.contains(child)) {
                parent.children.add(child);
            }
        } else if (value instanceof Holder<?> holder) {
            addEdge(parent, holder.value());
        } else if (value instanceof List<?> list) {
            for (Object entry : list) {
                addEdge(parent, entry);
            }
        }
    }

    private void buildOps() {
        // createOp may discover raw children that mapAll skipped (some node
        // types do not apply the visitor to themselves), so the list can grow
        // while it is walked.
        for (int i = 0; i < allNodes.size(); i++) {
            final Node node = allNodes.get(i);
            if (node.op == null) {
                node.op = createOp(node);
            }
        }
    }

    private Op createOp(Node node) {
        final DensityFunction src = node.source;
        if (src instanceof DensityFunctions.MarkerOrMarked marked) {
            return new Op(OpKind.IDENTITY, null, null, null, nodeFor(marked.wrapped()));
        }
        try {
            return switch (src.getClass().getSimpleName()) {
                case "Constant" -> new Op(OpKind.CONSTANT, null, null, new double[]{number(src, "value")});
                // Empty-balender constants: the preview height pass never
                // attaches a Blender, so these are exactly 1 and 0.
                case "BlendAlpha" -> new Op(OpKind.CONSTANT, null, null, new double[]{1.0});
                case "BlendOffset" -> new Op(OpKind.CONSTANT, null, null, new double[]{0.0});
                // With an empty Blender this wrapper is the identity; the
                // preview height pass never attaches one.
                case "BlendDensity" -> new Op(OpKind.IDENTITY, null, null, null,
                        child(field(src, "input")));
                case "Ap2" -> new Op(OpKind.AP2, enumName(src, "type"), null, null,
                        child(field(src, "argument1")), child(field(src, "argument2")));
                case "Clamp" -> new Op(OpKind.CLAMP, null, null,
                        new double[]{number(src, "minValue"), number(src, "maxValue")},
                        child(field(src, "input")));
                case "Mapped" -> new Op(OpKind.MAPPED, enumName(src, "type"), null, null,
                        child(field(src, "input")));
                case "MulOrAdd" -> new Op(OpKind.MUL_OR_ADD, enumName(src, "specificType"), null,
                        new double[]{number(src, "argument")}, child(field(src, "input")));
                case "RangeChoice" -> new Op(OpKind.RANGE_CHOICE, null, null,
                        new double[]{number(src, "minInclusive"), number(src, "maxExclusive")},
                        child(field(src, "input")), child(field(src, "whenInRange")),
                        child(field(src, "whenOutOfRange")));
                case "YClampedGradient" -> new Op(OpKind.Y_GRADIENT, null, null,
                        new double[]{number(src, "fromY"), number(src, "toY"),
                                number(src, "fromValue"), number(src, "toValue")});
                case "Noise" -> new Op(OpKind.NOISE, null, field(src, "noise"),
                        new double[]{number(src, "xzScale"), number(src, "yScale")});
                case "Shift", "ShiftA", "ShiftB" -> new Op(OpKind.SHIFT,
                        src.getClass().getSimpleName(), field(src, "offsetNoise"), null);
                case "ShiftedNoise" -> new Op(OpKind.SHIFTED_NOISE, null, field(src, "noise"),
                        new double[]{number(src, "xzScale"), number(src, "yScale")},
                        child(field(src, "shiftX")), child(field(src, "shiftY")),
                        child(field(src, "shiftZ")));
                case "WeirdScaledSampler" -> new Op(OpKind.WEIRD_SCALED, null,
                        new WeirdRef((DensityFunction.NoiseHolder) field(src, "noise"),
                                (Double2DoubleFunction) field(field(src, "rarityValueMapper"), "mapper")),
                        null, child(field(src, "input")));
                case "Spline" -> splineOp(node, field(src, "spline"));
                case "IntervalSelect" -> {
                    // 26.2 only: one input function plus thresholds that select
                    // among the remaining input slots (the last is the fallback).
                    final List<?> functions = (List<?>) field(src, "functions");
                    final DoubleList thresholds = (DoubleList) field(src, "thresholds");
                    final double[] numbers = new double[thresholds.size()];
                    for (int i = 0; i < numbers.length; i++) {
                        numbers[i] = thresholds.getDouble(i);
                    }
                    final Node[] inputs = new Node[functions.size() + 1];
                    inputs[0] = child(field(src, "input"));
                    for (int i = 0; i < functions.size(); i++) {
                        inputs[i + 1] = child(functions.get(i));
                    }
                    yield new Op(OpKind.INTERVAL_SELECT, null, null, numbers, inputs);
                }
                case "BlendedNoise" -> new Op(OpKind.BLENDED_NOISE, null,
                        new BlendedRef((PerlinNoise) field(src, "minLimitNoise"),
                                (PerlinNoise) field(src, "maxLimitNoise"),
                                (PerlinNoise) field(src, "mainNoise")),
                        new double[]{number(src, "xzMultiplier"), number(src, "yMultiplier"),
                                number(src, "xzFactor"), number(src, "yFactor"),
                                number(src, "smearScaleMultiplier")});
                case "HolderHolder" -> new Op(OpKind.IDENTITY, null, null, null,
                        child(field(src, "function")));
                default -> hostOp();
            };
        } catch (RuntimeException e) {
            // Unsupported field layout (new node type or version drift):
            // keep the vanilla compute path for this node.
            return hostOp();
        }
    }

    private static Op hostOp() {
        return new Op(OpKind.HOST, null, null, null);
    }

    /**
     * Translates a vanilla {@code CubicSpline} into the flat op form. The
     * coordinate wrappers differ across versions (a plain
     * {@code DensityFunction} in 26.2, a {@code Holder<DensityFunction>} in
     * 1.21.11/26.1.2), but {@link #child(Object)} accepts both.
     */
    private Op splineOp(Node owner, Object spline) {
        final List<Node> inputs = new ArrayList<>();
        final SplineTree tree = splineTree(spline, inputs, owner);
        return new Op(OpKind.SPLINE, null, tree, null, inputs.toArray(new Node[0]));
    }

    private SplineTree splineTree(Object spline, List<Node> inputs, Node owner) {
        // CubicSpline is sealed: Constant or Multipoint in every version.
        if ("Constant".equals(spline.getClass().getSimpleName())) {
            final Object value = field(spline, "value");
            return new SplineTree(((Number) value).floatValue());
        }
        final Object coordinate = field(spline, "coordinate");
        final Node input = child(field(coordinate, "function"));
        if (!owner.children.contains(input)) {
            owner.children.add(input);
        }
        final int inputIndex = inputs.size();
        inputs.add(input);
        final float[] locations = (float[]) field(spline, "locations");
        final float[] derivatives = (float[]) field(spline, "derivatives");
        final List<?> nested = (List<?>) field(spline, "values");
        final SplineTree[] values = new SplineTree[nested.size()];
        for (int i = 0; i < values.length; i++) {
            values[i] = splineTree(nested.get(i), inputs, owner);
        }
        return new SplineTree(inputIndex, locations, derivatives, values);
    }

    /**
     * Vanilla {@code CubicSpline.Multipoint.apply}: float interval search,
     * cubic Hermite segment, linear extension outside the point range.
     */
    private static float evalSpline(SplineTree tree, int x, int y, int z,
                                     IntToDoubleFunction input) {
        if (tree.constant) {
            return tree.value;
        }
        final float coordinate = (float) input.applyAsDouble(tree.inputIndex);
        final float[] locations = tree.locations;
        final int start = Mth.binarySearch(0, locations.length, i -> coordinate < locations[i]) - 1;
        final int lastIndex = locations.length - 1;
        if (start < 0) {
            return linearExtend(coordinate, locations, evalSpline(tree.values[0], x, y, z, input),
                    tree.derivatives, 0);
        }
        if (start == lastIndex) {
            return linearExtend(coordinate, locations,
                    evalSpline(tree.values[lastIndex], x, y, z, input),
                    tree.derivatives, lastIndex);
        }
        final float x1 = locations[start];
        final float x2 = locations[start + 1];
        final float t = (coordinate - x1) / (x2 - x1);
        final float y1 = evalSpline(tree.values[start], x, y, z, input);
        final float y2 = evalSpline(tree.values[start + 1], x, y, z, input);
        final float a = tree.derivatives[start] * (x2 - x1) - (y2 - y1);
        final float b = -tree.derivatives[start + 1] * (x2 - x1) + (y2 - y1);
        return Mth.lerp(t, y1, y2) + t * (1.0F - t) * Mth.lerp(t, a, b);
    }

    private static float linearExtend(float input, float[] locations, float value,
                                      float[] derivatives, int index) {
        final float derivative = derivatives[index];
        return derivative == 0.0F ? value : value + derivative * (input - locations[index]);
    }

    /**
     * The legacy {@code BlendedNoise} formula, operation-for-operation. The
     * octave stacks stay vanilla {@link PerlinNoise}/{@link ImprovedNoise}
     * objects, exactly like the {@link OpKind#NOISE} op keeps the vanilla
     * {@code NormalNoise}; the arithmetic around them is now in the IR.
     */
    private static double evalBlendedNoise(Op o, int x, int y, int z) {
        final BlendedRef ref = (BlendedRef) o.ref;
        final double xzMultiplier = o.numbers[0];
        final double yMultiplier = o.numbers[1];
        final double xzFactor = o.numbers[2];
        final double yFactor = o.numbers[3];
        final double smearScaleMultiplier = o.numbers[4];
        final double limitX = x * xzMultiplier;
        final double limitY = y * yMultiplier;
        final double limitZ = z * xzMultiplier;
        final double mainX = limitX / xzFactor;
        final double mainY = limitY / yFactor;
        final double mainZ = limitZ / xzFactor;
        final double limitSmear = yMultiplier * smearScaleMultiplier;
        final double mainSmear = limitSmear / yFactor;
        double blendMin = 0.0;
        double blendMax = 0.0;
        double mainNoiseValue = 0.0;
        double pow = 1.0;

        for (int i = 0; i < 8; i++) {
            final ImprovedNoise noise = ref.main().getOctaveNoise(i);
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
                final ImprovedNoise minNoise = ref.minLimit().getOctaveNoise(i);
                if (minNoise != null) {
                    blendMin += minNoise.noise(wx, wy, wz, yScalePow, limitY * pow) / pow;
                }
            }
            if (!isMin) {
                final ImprovedNoise maxNoise = ref.maxLimit().getOctaveNoise(i);
                if (maxNoise != null) {
                    blendMax += maxNoise.noise(wx, wy, wz, yScalePow, limitY * pow) / pow;
                }
            }
            pow /= 2.0;
        }

        return Mth.clampedLerp(factor, blendMin / 512.0, blendMax / 512.0) / 128.0;
    }

    /**
     * Shared op formula, parameterized by an input-value reader so the
     * plan's recursive evaluator and the flat schedule use identical
     * arithmetic. {@code HOST} has no slot form and is rejected here; the
     * recursive evaluator handles it before this call.
     */
    public static double evalOp(Op o, int x, int y, int z, IntToDoubleFunction input) {
        switch (o.kind) {
            case CONSTANT:
                return o.numbers[0];
            case IDENTITY:
                return input.applyAsDouble(0);
            case AP2: {
                final double a = input.applyAsDouble(0);
                return switch (o.mode) {
                    case "ADD" -> a + input.applyAsDouble(1);
                    case "MUL" -> a == 0.0 ? 0.0 : a * input.applyAsDouble(1);
                    case "MIN" -> a < o.inputs[1].source().minValue()
                            ? a : Math.min(a, input.applyAsDouble(1));
                    case "MAX" -> a > o.inputs[1].source().maxValue()
                            ? a : Math.max(a, input.applyAsDouble(1));
                    default -> throw new IllegalStateException("AP2 mode " + o.mode);
                };
            }
            case CLAMP:
                return Mth.clamp(input.applyAsDouble(0), o.numbers[0], o.numbers[1]);
            case MAPPED: {
                final double a = input.applyAsDouble(0);
                return switch (o.mode) {
                    case "ABS" -> Math.abs(a);
                    case "SQUARE" -> a * a;
                    case "CUBE" -> a * a * a;
                    case "HALF_NEGATIVE" -> a > 0.0 ? a : a * 0.5;
                    case "QUARTER_NEGATIVE" -> a > 0.0 ? a : a * 0.25;
                    case "INVERT" -> 1.0 / a;
                    case "SQUEEZE" -> {
                        final double e = Mth.clamp(a, -1.0, 1.0);
                        yield e / 2.0 - e * e * e / 24.0;
                    }
                    default -> throw new IllegalStateException("Mapped mode " + o.mode);
                };
            }
            case MUL_OR_ADD: {
                final double a = input.applyAsDouble(0);
                return "MUL".equals(o.mode) ? a * o.numbers[0] : a + o.numbers[0];
            }
            case RANGE_CHOICE: {
                final double a = input.applyAsDouble(0);
                return a >= o.numbers[0] && a < o.numbers[1]
                        ? input.applyAsDouble(1) : input.applyAsDouble(2);
            }
            case Y_GRADIENT:
                return Mth.clampedMap(y, o.numbers[0], o.numbers[1], o.numbers[2], o.numbers[3]);
            case NOISE: {
                final DensityFunction.NoiseHolder noise = (DensityFunction.NoiseHolder) o.ref;
                return noise.getValue(x * o.numbers[0], y * o.numbers[1], z * o.numbers[0]);
            }
            case SHIFT: {
                final DensityFunction.NoiseHolder noise = (DensityFunction.NoiseHolder) o.ref;
                return switch (o.mode) {
                    case "Shift" -> noise.getValue(x * 0.25, y * 0.25, z * 0.25) * 4.0;
                    case "ShiftA" -> noise.getValue(x * 0.25, 0.0, z * 0.25) * 4.0;
                    case "ShiftB" -> noise.getValue(z * 0.25, x * 0.25, 0.0) * 4.0;
                    default -> throw new IllegalStateException("Shift mode " + o.mode);
                };
            }
            case SHIFTED_NOISE: {
                final DensityFunction.NoiseHolder noise = (DensityFunction.NoiseHolder) o.ref;
                return noise.getValue(
                        x * o.numbers[0] + input.applyAsDouble(0),
                        y * o.numbers[1] + input.applyAsDouble(1),
                        z * o.numbers[0] + input.applyAsDouble(2));
            }
            case WEIRD_SCALED: {
                final WeirdRef ref = (WeirdRef) o.ref;
                final double e = ref.mapper().get(input.applyAsDouble(0));
                return e * Math.abs(ref.noise().getValue(x / e, y / e, z / e));
            }
            case SPLINE:
                return evalSpline((SplineTree) o.ref, x, y, z, input);
            case INTERVAL_SELECT: {
                final double a = input.applyAsDouble(0);
                for (int i = 0; i < o.numbers.length; i++) {
                    if (a < o.numbers[i]) {
                        return input.applyAsDouble(i + 1);
                    }
                }
                return input.applyAsDouble(o.inputs.length - 1);
            }
            case BLENDED_NOISE:
                return evalBlendedNoise(o, x, y, z);
            case HOST:
            default:
                throw new IllegalStateException("HOST op cannot be evaluated from slots");
        }
    }


    private static Object field(Object target, String name) {
        try {
            final Field f = target.getClass().getDeclaredField(name);
            f.setAccessible(true);
            return f.get(target);
        } catch (ReflectiveOperationException | RuntimeException e) {
            throw new IllegalStateException("no field " + name + " on "
                    + target.getClass().getSimpleName(), e);
        }
    }

    private static double number(Object target, String name) {
        final Object value = field(target, name);
        if (!(value instanceof Number number)) {
            throw new IllegalStateException(name + " is not numeric");
        }
        return number.doubleValue();
    }

    private static String enumName(Object target, String name) {
        final Object value = field(target, name);
        if (value == null) {
            throw new IllegalStateException(name + " is null");
        }
        return String.valueOf(value);
    }

    private Node child(Object value) {
        if (value instanceof DensityFunction df) {
            return nodeFor(df);
        }
        if (value instanceof Holder<?> holder
                && holder.value() instanceof DensityFunction df) {
            return nodeFor(df);
        }
        throw new IllegalStateException("child is not a density function: " + value);
    }

    /**
     * Resolves a child density function to a plan node, planning it on demand
     * when {@code mapAll} skipped it (several vanilla nodes do not apply the
     * visitor to themselves, so their rebuilt copies are not proxies).
     */
    private Node nodeFor(DensityFunction df) {
        Node node = proxyToNode.get(df);
        if (node == null) {
            node = rebuiltToNode.get(df);
        }
        if (node == null) {
            node = new Node(df);
            allNodes.add(node);
            proxyToNode.put(node.proxy(), node);
            rebuiltToNode.put(df, node);
        }
        return node;
    }

    private final class FunctionContextImpl implements DensityFunction.FunctionContext {
        private int x;
        private int y;
        private int z;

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
    }

    /**
     * One planned density node. The cache fields are per node; evaluation is
     * single-threaded.
     */
    public final class Node {
        private final DensityFunction source;
        private String marker;
        private Op op;
        private final List<Node> children = new ArrayList<>();
        private DensityFunction proxy;

        private boolean valid3;
        private int lastX;
        private int lastY;
        private int lastZ;
        private boolean valid2;
        private int last2X;
        private int last2Z;
        private double cached;

        private Node(DensityFunction source) {
            this.source = source;
        }

        public DensityFunction source() {
            return source;
        }

        public String marker() {
            return marker;
        }

        public Op op() {
            return op;
        }

        public List<Node> children() {
            return children;
        }

        /** Evaluates this node at a block position. */
        public double eval(int x, int y, int z) {
            final String type = marker;
            if (type == null) {
                return baseValue(x, y, z);
            }
            switch (type) {
                case "Interpolated" -> {
                    if (geometry.interpolate()) {
                        return interpolated(x, y, z);
                    }
                    return baseValue(x, y, z);
                }
                case "CacheOnce" -> {
                    if (valid3 && x == lastX && y == lastY && z == lastZ) {
                        return cached;
                    }
                    final double value = baseValue(x, y, z);
                    lastX = x;
                    lastY = y;
                    lastZ = z;
                    valid3 = true;
                    return cached = value;
                }
                case "Cache2D", "FlatCache" -> {
                    if (valid2 && x == last2X && z == last2Z) {
                        return cached;
                    }
                    final double value = baseValue(x, y, z);
                    last2X = x;
                    last2Z = z;
                    valid2 = true;
                    return cached = value;
                }
                default -> {
                    // BlendDensity is identity with an empty Blender; every
                    // other marker is a value-transparent wrapper.
                    return baseValue(x, y, z);
                }
            }
        }

        /** Non-interpolated value of this node (marker semantics bypassed). */
        public double evalPlain(int x, int y, int z) {
            return baseValue(x, y, z);
        }

        /** Vanilla compute() path, used to cross-check the explicit op. */
        public double evalHost(int x, int y, int z) {
            return computePlain(x, y, z);
        }

        private double baseValue(int x, int y, int z) {
            return op == null ? computePlain(x, y, z) : evalOp(x, y, z);
        }

        private double evalOp(int x, int y, int z) {
            if (op.kind == OpKind.HOST) {
                return computePlain(x, y, z);
            }
            return DensityPlan.evalOp(op, x, y, z, i -> op.inputs[i].eval(x, y, z));
        }

        private double computePlain(int x, int y, int z) {
            final int oldX = context.x;
            final int oldY = context.y;
            final int oldZ = context.z;
            context.x = x;
            context.y = y;
            context.z = z;
            try {
                return source.compute(context);
            } finally {
                context.x = oldX;
                context.y = oldY;
                context.z = oldZ;
            }
        }

        private DensityFunction proxy() {
            if (proxy == null) {
                proxy = new ChildProxy(this);
            }
            return proxy;
        }

        private double interpolated(int x, int y, int z) {
            final int cw = geometry.cellWidth();
            final int ch = geometry.cellHeight();
            final int x0 = Math.floorDiv(x, cw) * cw;
            final int z0 = Math.floorDiv(z, cw) * cw;
            final int y0 = Math.floorDiv(y - geometry.minY(), ch) * ch + geometry.minY();
            final int x1 = x0 + cw;
            final int y1 = y0 + ch;
            final int z1 = z0 + cw;
            final double fx = (x - x0) / (double) cw;
            final double fy = (y - y0) / (double) ch;
            final double fz = (z - z0) / (double) cw;
            final double v000 = baseValue(x0, y0, z0);
            final double v100 = baseValue(x1, y0, z0);
            final double v010 = baseValue(x0, y1, z0);
            final double v110 = baseValue(x1, y1, z0);
            final double v001 = baseValue(x0, y0, z1);
            final double v101 = baseValue(x1, y0, z1);
            final double v011 = baseValue(x0, y1, z1);
            final double v111 = baseValue(x1, y1, z1);
            return Mth.lerp3(fx, fy, fz, v000, v100, v010, v110, v001, v101, v011, v111);
        }
    }

    /**
     * Proxy handed to a rebuilt vanilla node in place of one of its children.
     * Both map methods are implemented so the same source compiles against
     * 26.2 ({@code mapChildren}) and the older {@code mapAll}-only API.
     */
    private static final class ChildProxy implements DensityFunction {
        private final Node node;

        private ChildProxy(Node node) {
            this.node = node;
        }

        @Override
        public double compute(FunctionContext ctx) {
            return node.eval(ctx.blockX(), ctx.blockY(), ctx.blockZ());
        }

        @Override
        public void fillArray(double[] array, ContextProvider provider) {
            throw new UnsupportedOperationException("DensityPlan proxies are compute-only");
        }

        public DensityFunction mapAll(Visitor visitor) {
            return this;
        }

        public DensityFunction mapChildren(Visitor visitor) {
            return this;
        }

        @Override
        public double minValue() {
            return node.source().minValue();
        }

        @Override
        public double maxValue() {
            return node.source().maxValue();
        }

        @Override
        public KeyDispatchDataCodec<? extends DensityFunction> codec() {
            return node.source().codec();
        }
    }
}
