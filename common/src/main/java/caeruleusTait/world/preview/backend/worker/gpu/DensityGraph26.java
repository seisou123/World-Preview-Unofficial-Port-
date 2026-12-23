// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker.gpu;

import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.resources.ResourceKey;
import net.minecraft.util.CubicSpline;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunctions;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.generator.ConstantFunction;
import net.minecraft.world.level.levelgen.densityfunction.generator.GradientFunction;
import net.minecraft.world.level.levelgen.densityfunction.generator.NoiseFunction;
import net.minecraft.world.level.levelgen.densityfunction.generator.ShiftNoiseFunction;
import net.minecraft.world.level.levelgen.densityfunction.generator.SimpleDensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.BinaryFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.BlendDensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.CacheFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.ClampFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.FindTopSurfaceFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.IntervalSelectFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.LerpFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.RangeChoiceFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.SliceFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.SplineFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.UnaryFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.upscale.UpscaleFunction;
import net.minecraft.world.level.levelgen.synth.BlendedNoise;
import net.minecraft.world.level.levelgen.synth.Noise;
import net.minecraft.world.level.levelgen.synth.NormalNoise;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Explicit op graph for compiled density sampling. Noise objects come from
 * {@link RandomState#getOrCreateNoise(ResourceKey)}; bulk noise leaves use
 * vanilla's own {@code Noise.addToVolume} with a one-point volume. A separate
 * point mode preserves the sampler's point arithmetic for climate and surface
 * estimates.
 *
 * <p>This class is the CPU side of the GPU work: the GLSL generator walks the
 * same node graph, and {@code DensityGraphEquivalenceTest} compares this
 * evaluator against the real compiled sampler at cell corners.</p>
 */
public final class DensityGraph26 {

    private static final SamplerContext CONTEXT = SamplerContext.EMPTY_UNCACHED;

    enum Kind {
        CONSTANT,
        IDENTITY,
        ADD, SUB, MUL, DIV, MIN, MAX,
        ABS, SQUARE, CUBE, HALF_NEGATIVE, QUARTER_NEGATIVE, SQUEEZE,
        CLAMP, RANGE_CHOICE, LERP, INTERVAL_SELECT, SPLINE, SLICE,
        NOISE, SHIFT, SHIFT_A, SHIFT_B, GRADIENT, BLENDED_NOISE,
        INTERPOLATED, FIND_TOP_SURFACE
    }

    static final class Node {
        int id = -1;
        /** Set by the GPU scanner for outer interpolation nodes; -1 otherwise. */
        int gpuRootIndex = -1;
        Kind kind;
        final List<Node> in = new ArrayList<>(3);
        float f0;
        float f1;
        int i0;
        int i1;
        int i2;
        int i3;
        float[] numbers;
        SplineTree spline;
        Noise noise;
        boolean shifted;
        /** Noise.get point arithmetic inside FindTopSurface's compiled sampler. */
        boolean pointSampling;
        double d0;
        double d1;
        Noise minNoise;
        Noise maxNoise;
        Noise mainNoise;
        double bXz;
        double bY;
        double bXzMain;
        double bYMain;
    }

    sealed interface SplineTree permits SplineConstant, SplineMultipoint {
    }

    record SplineConstant(float value) implements SplineTree {
    }

    record SplineMultipoint(Node coordinate, float[] locations, float[] derivatives,
                                    SplineTree[] values) implements SplineTree {
    }

    private final Node root;
    private final List<Node> nodes;

    interface CornerProvider {
        boolean provides(Node node);

        float value(Node node, int x, int y, int z);
    }

    private static final ThreadLocal<CornerProvider> ACTIVE_PROVIDER = new ThreadLocal<>();

    private DensityGraph26(Node root, List<Node> nodes) {
        this.root = root;
        this.nodes = nodes;
    }

    List<Node> nodes() {
        return this.nodes;
    }

    static float evalWithProvider(Node node, int x, int y, int z, CornerProvider provider) {
        CornerProvider previous = pushProvider(provider);
        try {
            return evalNode(node, x, y, z);
        } finally {
            popProvider(previous);
        }
    }

    /**
     * Installs a corner provider for the current thread and returns the
     * previous one. Callers that evaluate many blocks (the height scan) hoist
     * this out of the inner loop; {@link #evalWithProvider} is the one-shot
     * convenience wrapper.
     */
    static CornerProvider pushProvider(CornerProvider provider) {
        CornerProvider previous = ACTIVE_PROVIDER.get();
        ACTIVE_PROVIDER.set(provider);
        return previous;
    }

    static void popProvider(CornerProvider previous) {
        if (previous == null) {
            ACTIVE_PROVIDER.remove();
        } else {
            ACTIVE_PROVIDER.set(previous);
        }
    }

    Node root() {
        return this.root;
    }

    public static DensityGraph26 build(RandomState state, DensityFunction function) {
        Builder builder = new Builder(state);
        Node root = builder.build(function);
        return new DensityGraph26(root, builder.nodes);
    }

    /** Point semantics, including FindTopSurface's strictly-positive cell search. */
    static DensityGraph26 buildPoint(RandomState state, DensityFunction function) {
        Builder builder = new Builder(state);
        Node root = builder.build(function, true);
        return new DensityGraph26(root, builder.nodes);
    }

    /** Evaluates as if the sampler's {@code sampleVolume} path were used. */
    public float eval(int x, int y, int z) {
        return evalNode(root, x, y, z);
    }

    private static final class Builder {
        private final RandomState state;
        private final Map<DensityFunction, Node> built = new IdentityHashMap<>();
        private final Map<DensityFunction, Node> pointBuilt = new IdentityHashMap<>();
        private final List<Node> nodes = new ArrayList<>();
        private boolean pointMode;
        private PositionalRandomFactory randomFactory;

        private Builder(RandomState state) {
            this.state = state;
        }

        private Node build(DensityFunction function, boolean point) {
            final boolean previous = pointMode;
            pointMode = point;
            try {
                return build(function);
            } finally {
                pointMode = previous;
            }
        }

        private Node build(DensityFunction function) {
            if (function instanceof DensityFunctions.HolderHolder holderHolder) {
                return build(holderHolder.function().value());
            }
            final Map<DensityFunction, Node> nodeCache = pointMode ? pointBuilt : built;
            Node existing = nodeCache.get(function);
            if (existing != null) return existing;
            Node node = new Node();
            node.pointSampling = pointMode;
            nodeCache.put(function, node);
            nodes.add(node);

            if (function instanceof ConstantFunction constant) {
                node.kind = Kind.CONSTANT;
                node.f0 = constant.value();
            } else if (function instanceof BinaryFunction binary) {
                node.kind = switch (binary.type()) {
                    case ADD -> Kind.ADD;
                    case SUB -> Kind.SUB;
                    case MUL -> Kind.MUL;
                    case DIV -> Kind.DIV;
                    case MIN -> Kind.MIN;
                    case MAX -> Kind.MAX;
                };
                node.in.add(build(binary.left()));
                node.in.add(build(binary.right()));
            } else if (function instanceof UnaryFunction unary) {
                node.kind = switch (unary.type()) {
                    case ABS -> Kind.ABS;
                    case SQUARE -> Kind.SQUARE;
                    case CUBE -> Kind.CUBE;
                    case HALF_NEGATIVE -> Kind.HALF_NEGATIVE;
                    case QUARTER_NEGATIVE -> Kind.QUARTER_NEGATIVE;
                    case SQUEEZE -> Kind.SQUEEZE;
                    default -> throw new IllegalStateException("unhandled unary " + unary.type());
                };
                node.in.add(build(unary.input()));
            } else if (function instanceof ClampFunction clamp) {
                node.kind = Kind.CLAMP;
                node.f0 = clamp.min();
                node.f1 = clamp.max();
                node.in.add(build(clamp.input()));
            } else if (function instanceof RangeChoiceFunction choice) {
                node.kind = Kind.RANGE_CHOICE;
                node.f0 = choice.minInclusive();
                node.f1 = choice.maxExclusive();
                node.in.add(build(choice.input()));
                node.in.add(build(choice.whenInRange()));
                node.in.add(build(choice.whenOutOfRange()));
            } else if (function instanceof LerpFunction lerp) {
                node.kind = Kind.LERP;
                node.in.add(build(lerp.alpha()));
                node.in.add(build(lerp.first()));
                node.in.add(build(lerp.second()));
            } else if (function instanceof IntervalSelectFunction select) {
                node.kind = Kind.INTERVAL_SELECT;
                node.numbers = select.thresholds().toFloatArray();
                node.in.add(build(select.input()));
                for (DensityFunction candidate : select.functions()) {
                    node.in.add(build(candidate));
                }
            } else if (function instanceof SplineFunction spline) {
                node.kind = Kind.SPLINE;
                node.spline = buildSpline(spline.spline());
            } else if (function instanceof SliceFunction slice) {
                node.kind = Kind.SLICE;
                node.i0 = switch (slice.axis()) {
                    case X -> 0;
                    case Y -> 1;
                    case Z -> 2;
                };
                node.i1 = slice.coordinate();
                node.in.add(build(slice.input()));
            } else if (function instanceof NoiseFunction noiseFunction) {
                node.kind = Kind.NOISE;
                node.noise = resolveNoise(noiseFunction.noise());
                node.d0 = noiseFunction.xzScale();
                node.d1 = noiseFunction.yScale();
                node.shifted = !(noiseFunction.shiftX().equals(DensityFunctions.zero())
                        && noiseFunction.shiftY().equals(DensityFunctions.zero())
                        && noiseFunction.shiftZ().equals(DensityFunctions.zero()));
                node.in.add(build(noiseFunction.shiftX()));
                node.in.add(build(noiseFunction.shiftY()));
                node.in.add(build(noiseFunction.shiftZ()));
            } else if (function instanceof ShiftNoiseFunction.Shift shift) {
                node.kind = Kind.SHIFT;
                node.noise = resolveNoise(shift.offsetNoise());
            } else if (function instanceof ShiftNoiseFunction.ShiftA shiftA) {
                node.kind = Kind.SHIFT_A;
                node.noise = resolveNoise(shiftA.offsetNoise());
            } else if (function instanceof ShiftNoiseFunction.ShiftB shiftB) {
                node.kind = Kind.SHIFT_B;
                node.noise = resolveNoise(shiftB.offsetNoise());
            } else if (function instanceof GradientFunction gradient) {
                node.kind = Kind.GRADIENT;
                if (gradient.tiling() != net.minecraft.world.level.levelgen.densityfunction.TilingMode.CLAMP_TO_EDGE) {
                    throw new IllegalStateException("unhandled gradient tiling " + gradient.tiling());
                }
                node.i0 = switch (gradient.axis()) {
                    case X -> 0;
                    case Y -> 1;
                    case Z -> 2;
                };
                int fromCoordinate = resolveCoordinate(gradient.fromCoordinate());
                int toCoordinate = resolveCoordinate(gradient.toCoordinate());
                if (fromCoordinate == toCoordinate) {
                    toCoordinate++;
                }
                int coordinateRange = toCoordinate - fromCoordinate;
                node.i1 = Math.min(fromCoordinate, toCoordinate);
                node.i2 = Math.max(fromCoordinate, toCoordinate);
                node.i3 = fromCoordinate;
                node.f0 = gradient.fromValue();
                node.f1 = (gradient.toValue() - gradient.fromValue()) / coordinateRange;
            } else if (function instanceof BlendedNoise blended) {
                node.kind = Kind.BLENDED_NOISE;
                BlendedNoise.FbmSet fbm = blended.createFbmSet(blendedRandom());                node.minNoise = fbm.minLimitNoise();
                node.maxNoise = fbm.maxLimitNoise();
                node.mainNoise = fbm.mainNoise();
                node.bXz = 684.412 * blended.xzScale();
                node.bY = 684.412 * blended.yScale();
                node.bXzMain = node.bXz / blended.xzFactor();
                node.bYMain = node.bY / blended.yFactor();
            } else if (function instanceof UpscaleFunction upscale) {
                final var linear = UpscaleFunction.Mode.INTERPOLATE_LINEAR;
                if (upscale.x().mode() != linear || upscale.y().mode() != linear || upscale.z().mode() != linear
                        || upscale.x().cellSize() != upscale.z().cellSize()) {
                    throw new UnsupportedOperationException("unsupported upscale axes " + upscale.x() + "/" + upscale.y() + "/" + upscale.z());
                }
                node.kind = Kind.INTERPOLATED;
                node.i0 = upscale.x().cellSize();
                node.i1 = upscale.y().cellSize();
                // Point sampling uses a bulk corner volume off the vertices.
                node.in.add(build(upscale.input(), false));
                if (pointMode) node.in.add(build(upscale.input(), true));
            } else if (function instanceof FindTopSurfaceFunction surface) {
                node.kind = Kind.FIND_TOP_SURFACE;
                node.i0 = surface.lowerBound();
                node.i1 = surface.cellHeight();
                node.in.add(build(surface.density(), true));
                node.in.add(build(surface.upperBound()));
            } else if (function instanceof CacheFunction cache) {
                node.kind = Kind.IDENTITY;
                node.in.add(build(cache.input()));
            } else if (function instanceof BlendDensityFunction blend) {
                node.kind = Kind.IDENTITY;
                node.in.add(build(blend.input()));
            } else if (function instanceof SimpleDensityFunction simple) {
                node.kind = Kind.CONSTANT;
                node.f0 = switch (simple) {
                    case BLEND_ALPHA -> 1.0F;
                    case BLEND_OFFSET, BEARDIFIER -> 0.0F;
                };
            } else {
                throw new IllegalStateException("unhandled density function " + function.getClass());
            }
            return node;
        }

        private SplineTree buildSpline(CubicSpline<SplineFunction.Coordinate> spline) {
            if (spline instanceof CubicSpline.Constant<?> constant) {
                return new SplineConstant(((CubicSpline.Constant<SplineFunction.Coordinate>) constant).value());
            }
            CubicSpline.Multipoint<?> multipoint = (CubicSpline.Multipoint<?>) spline;
            Node coordinate = build(((SplineFunction.Coordinate) multipoint.coordinate()).function());
            @SuppressWarnings("unchecked")
            List<CubicSpline<SplineFunction.Coordinate>> values =
                    (List<CubicSpline<SplineFunction.Coordinate>>) (List<?>) multipoint.values();
            SplineTree[] children = new SplineTree[values.size()];
            for (int i = 0; i < values.size(); i++) {
                children[i] = buildSpline(values.get(i));
            }
            return new SplineMultipoint(coordinate, multipoint.locations(), multipoint.derivatives(), children);
        }

        private int resolveCoordinate(GradientFunction.Coordinate coordinate) {
            return switch (coordinate) {
                case GradientFunction.Coordinate.Absolute absolute -> absolute.coordinate();
                case GradientFunction.Coordinate.YAnchor anchor -> anchor.anchor().resolveY(state.verticalAnchors());
                default -> throw new UnsupportedOperationException("unknown gradient coordinate " + coordinate);
            };
        }

        private Noise resolveNoise(Holder<NormalNoise> holder) {
            ResourceKey<NormalNoise> key = holder.unwrapKey()
                    .orElseThrow(() -> new IllegalStateException("noise holder without a key"));
            return state.getOrCreateNoise(key);
        }

        private RandomSource blendedRandom() {
            if (randomFactory == null) {
                try {
                    Field field = null;
                    for (Field candidate : RandomState.class.getDeclaredFields()) {
                        if (!Modifier.isStatic(candidate.getModifiers())
                                && candidate.getType() == PositionalRandomFactory.class) {
                            field = candidate;
                            break;
                        }
                    }
                    if (field == null) {
                        throw new IllegalStateException("no PositionalRandomFactory field in RandomState");
                    }
                    field.setAccessible(true);
                    randomFactory = (PositionalRandomFactory) field.get(state);
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException("cannot read RandomState positional factory", e);
                }
            }
            return randomFactory.fromHashOf(BlendedNoise.NOISE_SEED);
        }
    }

    static float evalNode(Node node, int x, int y, int z) {
        switch (node.kind) {
            case CONSTANT:
                return node.f0;
            case IDENTITY:
                return evalNode(node.in.get(0), x, y, z);
            case ADD:
                return evalNode(node.in.get(0), x, y, z) + evalNode(node.in.get(1), x, y, z);
            case SUB:
                return evalNode(node.in.get(0), x, y, z) - evalNode(node.in.get(1), x, y, z);
            case MUL:
                return evalNode(node.in.get(0), x, y, z) * evalNode(node.in.get(1), x, y, z);
            case DIV:
                return evalNode(node.in.get(0), x, y, z) / evalNode(node.in.get(1), x, y, z);
            case MIN:
                return Math.min(evalNode(node.in.get(0), x, y, z), evalNode(node.in.get(1), x, y, z));
            case MAX:
                return Math.max(evalNode(node.in.get(0), x, y, z), evalNode(node.in.get(1), x, y, z));
            case ABS:
                return Math.abs(evalNode(node.in.get(0), x, y, z));
            case SQUARE: {
                float value = evalNode(node.in.get(0), x, y, z);
                return value * value;
            }
            case CUBE: {
                float value = evalNode(node.in.get(0), x, y, z);
                return value * value * value;
            }
            case HALF_NEGATIVE: {
                float value = evalNode(node.in.get(0), x, y, z);
                return value > 0.0F ? value : value * 0.5F;
            }
            case QUARTER_NEGATIVE: {
                float value = evalNode(node.in.get(0), x, y, z);
                return value > 0.0F ? value : value * 0.25F;
            }
            case SQUEEZE: {
                float value = Math.clamp(evalNode(node.in.get(0), x, y, z), -1.0F, 1.0F);
                return value / 2.0F - Mth.cube(value) / 24.0F;
            }
            case CLAMP:
                return Math.clamp(evalNode(node.in.get(0), x, y, z), node.f0, node.f1);
            case RANGE_CHOICE: {
                float value = evalNode(node.in.get(0), x, y, z);
                return value >= node.f0 && value < node.f1
                        ? evalNode(node.in.get(1), x, y, z)
                        : evalNode(node.in.get(2), x, y, z);
            }
            case LERP: {
                float alpha = evalNode(node.in.get(0), x, y, z);
                if (alpha == 0.0F) {
                    return evalNode(node.in.get(1), x, y, z);
                }
                if (alpha == 1.0F) {
                    return evalNode(node.in.get(2), x, y, z);
                }
                return Mth.lerp(alpha, evalNode(node.in.get(1), x, y, z), evalNode(node.in.get(2), x, y, z));
            }
            case INTERVAL_SELECT: {
                float value = evalNode(node.in.get(0), x, y, z);
                for (int i = 0; i < node.numbers.length; i++) {
                    if (value < node.numbers[i]) {
                        return evalNode(node.in.get(i + 1), x, y, z);
                    }
                }
                return evalNode(node.in.get(node.in.size() - 1), x, y, z);
            }
            case SPLINE:
                return evalSpline(node.spline, x, y, z);
            case SLICE:
                return evalNode(node.in.get(0), node.i0 == 0 ? node.i1 : x,
                        node.i0 == 1 ? node.i1 : y, node.i0 == 2 ? node.i1 : z);
            case NOISE:
                return evalNoise(node, x, y, z);
            case SHIFT:
                return node.pointSampling ? 4.0F * node.noise.get(x * 0.25, y * 0.25, z * 0.25)
                        : 4.0F * bulkNoise(node.noise, 0.25, 0.25, 1.0F, x, y, z);
            case SHIFT_A:
                return node.pointSampling ? 4.0F * node.noise.get(x * 0.25, 0.0, z * 0.25)
                        : 4.0F * bulkNoise(node.noise, 0.25, 0.0, 1.0F, x, y, z);
            case SHIFT_B:
                return node.pointSampling ? 4.0F * node.noise.get(z * 0.25, x * 0.25, 0.0)
                        : bulkNoise(node.noise, 0.25, 0.25, 4.0F, z, x, 0);
            case GRADIENT: {
                int coordinate = switch (node.i0) {
                    case 0 -> x;
                    case 1 -> y;
                    default -> z;
                };
                int relative = Math.clamp(coordinate, node.i1, node.i2) - node.i3;
                return node.f0 + relative * node.f1;
            }
            case BLENDED_NOISE: {
                float min = bulkNoise(node.minNoise, node.bXz, node.bY, 1.0F, x, y, z);
                float max = bulkNoise(node.maxNoise, node.bXz, node.bY, 1.0F, x, y, z);
                float main = bulkNoise(node.mainNoise, node.bXzMain, node.bYMain, 1.0F, x, y, z);
                float alpha = Math.clamp(main + 0.5F, 0.0F, 1.0F);
                if (alpha == 0.0F) {
                    return min;
                }
                if (alpha == 1.0F) {
                    return max;
                }
                return Mth.lerp(alpha, min, max);
            }
            case FIND_TOP_SURFACE: {
                final float upper = evalNode(node.in.get(1), x, 0, z);
                final int top = Mth.floor(upper / node.i1) * node.i1;
                if (top <= node.i0) return node.i0;
                for (int yy = top; yy >= node.i0; yy -= node.i1) {
                    if (evalNode(node.in.get(0), x, yy, z) > 0.0F) return yy;
                }
                return node.i0;
            }
            case INTERPOLATED:
                return evalInterpolated(node, x, y, z);
            default:
                throw new IllegalStateException("unhandled node " + node.kind);
        }
    }

    private static float evalNoise(Node node, int x, int y, int z) {
        if (!node.shifted) {
            return node.pointSampling ? node.noise.get(x * node.d0, y * node.d1, z * node.d0)
                    : bulkNoise(node.noise, node.d0, node.d1, 1.0F, x, y, z);
        }
        double noiseX = x * node.d0 + evalNode(node.in.get(0), x, y, z);
        double noiseY = y * node.d1 + evalNode(node.in.get(1), x, y, z);
        double noiseZ = z * node.d0 + evalNode(node.in.get(2), x, y, z);
        return node.noise.get(noiseX, noiseY, noiseZ);
    }

    private static float evalInterpolated(Node node, int x, int y, int z) {
        CornerProvider provider = ACTIVE_PROVIDER.get();
        if (provider != null && provider.provides(node)) {
            return provider.value(node, x, y, z);
        }
        final int cellXz = node.i0;
        final int cellY = node.i1;
        final int xIn = Math.floorMod(x, cellXz);
        final int yIn = Math.floorMod(y, cellY);
        final int zIn = Math.floorMod(z, cellXz);
        final Node input = node.in.get(0);
        if (xIn == 0 && yIn == 0 && zIn == 0) {
            return evalNode(node.pointSampling ? node.in.get(1) : input, x, y, z);
        }
        final int x0 = x - xIn;
        final int y0 = y - yIn;
        final int z0 = z - zIn;
        if (!node.pointSampling) {
            // The no-provider CPU graph is a one-point volume. Aligned axes
            // are copied by the vanilla bulk sampler, not interpolated.
            final float lo = bulkXZ(input, x0, y0, z0, xIn, zIn, cellXz, yIn == 0);
            return yIn == 0 ? lo : bulkLinear(lo,
                    bulkXZ(input, x0, y0 + cellY, z0, xIn, zIn, cellXz, false), yIn, cellY);
        }
        final float ax = (float) xIn / cellXz;
        final float ay = (float) yIn / cellY;
        final float az = (float) zIn / cellXz;
        return weightedLinear(ay,
                weightedXZ(input, x0, y0, z0, ax, az, cellXz),
                weightedXZ(input, x0, y0 + cellY, z0, ax, az, cellXz));
    }

    private static float weightedXZ(Node input, int x, int y, int z, float ax, float az, int cell) {
        return weightedLinear(az,
                weightedLinear(ax, evalNode(input, x, y, z), evalNode(input, x + cell, y, z)),
                weightedLinear(ax, evalNode(input, x, y, z + cell), evalNode(input, x + cell, y, z + cell)));
    }

    private static float bulkXZ(Node input, int x, int y, int z, int dx, int dz, int cell, boolean copyY) {
        final float lo = bulkX(input, x, y, z, dx, cell);
        if (dz == 0) return lo;
        final float hi = bulkX(input, x, y, z + cell, dx, cell);
        return copyY ? bulkLinear(lo, hi, dz, cell) : weightedLinear((float) dz / cell, lo, hi);
    }

    private static float bulkX(Node input, int x, int y, int z, int dx, int cell) {
        final float lo = evalNode(input, x, y, z);
        return dx == 0 ? lo : weightedLinear((float) dx / cell, lo, evalNode(input, x + cell, y, z));
    }

    static float weightedLinear(float alpha, float lo, float hi) {
        return lo * (1.0F - alpha) + hi * alpha;
    }

    static float bulkLinear(float lo, float hi, int offset, int cell) {
        return lo + ((hi - lo) * (1.0F / cell)) * offset;
    }

    private static float evalSpline(SplineTree tree, int x, int y, int z) {
        if (tree instanceof SplineConstant constant) {
            return constant.value();
        }
        SplineMultipoint multipoint = (SplineMultipoint) tree;
        float input = evalNode(multipoint.coordinate(), x, y, z);
        float[] locations = multipoint.locations();
        int start = Mth.binarySearch(0, locations.length, i -> input < locations[i]) - 1;
        int last = locations.length - 1;
        if (start < 0) {
            return linearExtend(input, locations[0], evalSpline(multipoint.values()[0], x, y, z),
                    multipoint.derivatives()[0]);
        }
        if (start == last) {
            return linearExtend(input, locations[last], evalSpline(multipoint.values()[last], x, y, z),
                    multipoint.derivatives()[last]);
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

    private static float linearExtend(float input, float location, float value, float derivative) {
        return derivative == 0.0F ? value : value + derivative * (input - location);
    }

    /**
     * One-point {@code Noise.addToVolume}: vanilla's own leaf arithmetic, including
     * the per-layer {@code xzScale * frequency} association used by the bulk path.
     */
    static float bulkNoise(Noise noise, double xzScale, double yScale, float amplitude,
                                   int x, int y, int z) {
        DensityVolume volume = new DensityVolume(1, 1, 1, x, y, z, 1, 1, 1);
        try (ScopedDensityBuffer buffer = CONTEXT.acquireBuffer(volume)) {
            buffer.fill(0.0F);
            noise.addToVolume(buffer, volume, xzScale, yScale, amplitude);
            return buffer.get(0);
        }
    }
}
