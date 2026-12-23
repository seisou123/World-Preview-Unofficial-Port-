// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker.gpu;

import caeruleusTait.world.preview.WorldPreview;
import caeruleusTait.world.preview.backend.worker.SampleUtils;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/**
 * GPU-accelerated exact height scan for 1.21.1.
 *
 * <p>1.21.1 evaluates the final density per block through {@code NoiseChunk}'s
 * cell caches, but the value is still {@code Mth.lerp3} over the eight corners
 * of every {@code interpolated} node. The scanner therefore evaluates the
 * interpolation fillers at lattice points once per cell boundary, replays the
 * Y ramp per block, evaluates the graph above the interpolation and writes the
 * top solid height per column. Flat caches are evaluated once per column at
 * y=0, exactly like vanilla's quart-lattice fill.</p>
 *
 * <p>Large units scan one column per invocation; small units split a column's
 * cells across 4, 8 or 32 lanes. Any unsupported node, missing device, shader
 * failure or device loss returns {@code null} so the caller keeps the original
 * {@code NoiseChunk} path. The "GPU acceleration" setting is read by
 * {@link GpuPolicy} when a pass starts; {@code -Dworldpreview.gpuStreamingScan=false}
 * keeps the CPU scan.</p>
 */
public final class GpuHeightScan implements AutoCloseable {
    private static final boolean STREAMING = Boolean.parseBoolean(
            System.getProperty("worldpreview.gpuStreamingScan", "true"));
    private static final int MAX_LANE_STREAMING_COLUMNS = 1024;
    private static final int LANE8_COLUMNS = 256;
    private static final int LANE32_COLUMNS = 64;
    private static final BooleanSupplier NEVER_CANCELED = () -> false;

    private final GpuCompute gpu;
    private final DensityGraph.Node root;
    private final List<DensityGraph.Node> interpolations;
    private final GlslGenerator.Kernel streamingKernel;
    private final LaneKernel streamingLane32 = new LaneKernel(32);
    private final LaneKernel streamingLane8 = new LaneKernel(8);
    private final LaneKernel streamingLane4 = new LaneKernel(4);
    private volatile boolean failed;
    private volatile boolean gridFailed;
    private volatile GlslGenerator.Kernel cornerGridKernel;
    private volatile GlslGenerator.Kernel cornerReductionKernel;
    private volatile int cornerRootCount;
    private DensityFunction surfaceFunction;
    private NoiseSettings surfaceNoise;
    private volatile GpuSurfaceSampler surfaceSampler;
    private boolean surfaceSamplerTried;

    /** Diagnostics for the most recent scan on this scanner. */
    volatile long lastGpuNanos;
    volatile int lastStreamingLanes;
    volatile int lastCorrectedColumns;

    GpuHeightScan(GpuCompute gpu, DensityGraph.Node root,
                  List<DensityGraph.Node> interpolations,
                  GlslGenerator.Kernel streamingKernel) {
        this.gpu = gpu;
        this.root = root;
        this.interpolations = interpolations;
        this.streamingKernel = streamingKernel;
    }

    /** Whether creation ran, independently of a later policy change or unsupported result. */
    public record Creation(boolean attempted, GpuHeightScan scanner) {
    }

    public static GpuHeightScan create(SampleUtils sampleUtils) {
        return tryCreate(sampleUtils).scanner();
    }

    public static Creation tryCreate(SampleUtils sampleUtils) {
        if (sampleUtils == null) {
            return new Creation(false, null);
        }
        return tryCreate(() -> {
            // Production: cold kernels build in the background while units keep the CPU path.
            final GlCompute gpu = GlCompute.createOrNull();
            if (gpu != null) {
                gpu.buildInBackground(true);
            }
            // Do not queue unused variants ahead of the first requested lane on a cold device.
            return create(sampleUtils.randomState(), sampleUtils.noiseGeneratorSettings(), gpu, STREAMING);
        });
    }

    /** Device-free seam for the final policy gate; a skipped factory must remain retryable. */
    static Creation tryCreate(java.util.function.Supplier<GpuHeightScan> factory) {
        if (!GpuPolicy.enabled() || Thread.currentThread().isInterrupted()) {
            return new Creation(false, null);
        }
        try {
            final GpuHeightScan scanner = factory.get();
            return new Creation(scanner != null || !Thread.currentThread().isInterrupted(), scanner);
        } catch (CancellationException canceled) {
            // Includes a busy device: this request did not establish an unsupported graph.
            return new Creation(false, null);
        }
    }

    static GpuHeightScan create(RandomState randomState, NoiseGeneratorSettings settings) {
        return create(randomState, settings, GlCompute.createOrNull(), STREAMING);
    }

    static GpuHeightScan create(RandomState randomState, NoiseGeneratorSettings settings,
                                   boolean streaming) {
        return create(randomState, settings, GlCompute.createOrNull(), streaming);
    }

    /** Test entry point: runs the scanner on an already-created device. */
    static GpuHeightScan create(RandomState randomState, NoiseGeneratorSettings settings,
                                   GpuCompute gpu, boolean streaming) {
        try {
            if (randomState == null || settings == null) {
                return null;
            }
            if (gpu == null) {
                WorldPreview.LOGGER.info("[GPU] height scan disabled: no compute device");
                return null;
            }
            if (!gpu.supportsFloat64()) {
                WorldPreview.LOGGER.info("[GPU] height scan disabled: device lacks shaderFloat64");
                gpu.close();
                return null;
            }
            final DensityGraph graph = DensityGraph.build(
                    randomState.router().finalDensity(), settings.noiseSettings());
            if (!graph.gpuRenderable()) {
                WorldPreview.LOGGER.info(
                        "[GPU] height scan disabled: unsupported density graph (blended noise or cell layout)");
                gpu.close();
                return null;
            }
            final List<DensityGraph.Node> outermost = outermostInterpolations(graph);
            if (outermost.isEmpty()) {
                WorldPreview.LOGGER.info("[GPU] height scan disabled: no interpolation nodes");
                gpu.close();
                return null;
            }
            final int cellXz = outermost.get(0).cellXz;
            final int cellY = outermost.get(0).cellY;
            for (DensityGraph.Node node : outermost) {
                if (node.cellXz != cellXz || node.cellY != cellY) {
                    WorldPreview.LOGGER.info(
                            "[GPU] height scan disabled: mixed interpolation cell sizes");
                    gpu.close();
                    return null;
                }
            }
            if (cellXz != 4 || cellY != 8) {
                WorldPreview.LOGGER.info(
                        "[GPU] height scan disabled: unsupported interpolation cell {}x{}",
                        cellXz, cellY);
                gpu.close();
                return null;
            }
            for (int i = 0; i < outermost.size(); i++) {
                outermost.get(i).gpuRootIndex = i;
            }
            GlslGenerator.Kernel streamingKernel = null;
            if (streaming) {
                try {
                    streamingKernel = GlslGenerator.generateStreamingScan(outermost, graph.root());
                } catch (RuntimeException e) {
                    WorldPreview.LOGGER.info("[GPU] streaming scan unavailable: {}", e.toString());
                }
            }
            if (streamingKernel == null) {
                WorldPreview.LOGGER.info("[GPU] height scan disabled: no usable kernel");
                gpu.close();
                return null;
            }
            WorldPreview.LOGGER.info(
                    "[GPU] height scan ready on {}: roots={}, nodes={}, layers={}, streaming={} (lanes=1/4/8/32, on demand)",
                    gpu.deviceName(), outermost.size(), streamingKernel.nodeCount(),
                    streamingKernel.layerCount(), "gpu");
            final GpuHeightScan scanner = new GpuHeightScan(gpu, graph.root(), outermost, streamingKernel);
            scanner.surfaceFunction = randomState.router().initialDensityWithoutJaggedness();
            scanner.surfaceNoise = settings.noiseSettings();
            return scanner;
        } catch (Throwable t) {
            WorldPreview.LOGGER.warn("[GPU] height scan unavailable, falling back to CPU: {}", t.toString());
            if (gpu != null) {
                try {
                    gpu.close();
                } catch (Throwable ignored) {
                    // best effort
                }
            }
            return null;
        }
    }

    /**
     * Returns top-solid heights (block + 1) for the lattice, or {@code null}
     * when the GPU path is unavailable/failed and the caller must use the CPU
     * scan. Result order is {@code ix * ptsPerAxis + iz}.
     */
    public int[] tryTopSolidHeights(int minBlockX, int minBlockZ, int ptsPerAxis,
                                    int stride, int minY, int maxY) {
        return tryTopSolidHeights(minBlockX, minBlockZ, ptsPerAxis, stride,
                minY, maxY, NEVER_CANCELED);
    }

    public int[] tryTopSolidHeights(int minBlockX, int minBlockZ, int ptsPerAxis,
                                    int stride, int minY, int maxY,
                                    BooleanSupplier isCanceled) {
        return tryHeights(minBlockX, minBlockZ, ptsPerAxis, ptsPerAxis, stride,
                minY, maxY, false, isCanceled);
    }

    /** Row-major rectangular grid, for terrain exports sharing the preview device. */
    public int[] tryTopSolidHeightGrid(int minBlockX, int minBlockZ, int width, int height,
                                      int stride, int minY, int maxY,
                                      BooleanSupplier isCanceled) {
        if ((minBlockX & 3) == 0 && (minBlockZ & 3) == 0 && stride % 4 == 0) {
            return tryHeights(minBlockX, minBlockZ, width, height, stride,
                    minY, maxY, true, isCanceled);
        }
        return tryCornerGrid(minBlockX, minBlockZ, width, height, stride,
                minY, maxY, isCanceled);
    }

    /** Row-major legacy bound grid; shares this scanner's device and never owns another context. */
    public float[] trySurfaceEstimateGrid(int minX, int minZ, int width, int height, int stride,
                                          BooleanSupplier isCanceled) {
        if (failed || !GpuPolicy.enabled() || isCanceled.getAsBoolean() || surfaceFunction == null) return null;
        final GpuSurfaceSampler sampler;
        synchronized (this) {
            if (!GpuPolicy.enabled() || isCanceled.getAsBoolean()) return null;
            if (!surfaceSamplerTried) {
                surfaceSampler = GpuSurfaceSampler.create(gpu, surfaceFunction, surfaceNoise);
                surfaceSamplerTried = true;
            }
            sampler = surfaceSampler;
        }
        return sampler == null ? null : sampler.tryGrid(minX, minZ, width, height, stride, isCanceled);
    }

    private int[] tryCornerGrid(int minX, int minZ, int width, int height, int stride,
                                 int minY, int maxY, BooleanSupplier isCanceled) {
        if (failed || gridFailed || !GpuPolicy.enabled() || isCanceled.getAsBoolean()
                || width <= 0 || height <= 0 || stride <= 0
                || (long) maxY - minY > 65533
                || (long) minX + (long) (width - 1) * stride > Integer.MAX_VALUE - 4L
                || (long) minZ + (long) (height - 1) * stride > Integer.MAX_VALUE - 4L) {
            return null;
        }
        try {
            final int columns = Math.multiplyExact(width, height);
            if (minY > maxY) {
                int[] empty = new int[columns];
                java.util.Arrays.fill(empty, Integer.MIN_VALUE);
                return empty;
            }
            final Axis xs = cornerAxis(minX, width, stride);
            final Axis zs = cornerAxis(minZ, height, stride);
            final int baseY = minY & ~7;
            final int levels = ((maxY & ~7) - baseY) / 8 + 2;
            final int positions = Math.multiplyExact(Math.multiplyExact(
                    xs.coordinates.length, zs.coordinates.length), levels);
            synchronized (this) {
                if (cornerGridKernel == null) {
                    final List<DensityGraph.Node> flats = GlslGenerator.flatRoots(root);
                    final List<DensityGraph.Node> roots = new ArrayList<>();
                    for (DensityGraph.Node node : interpolations) roots.add(node.in.get(0));
                    roots.addAll(flats);
                    cornerRootCount = roots.size();
                    cornerGridKernel = GlslGenerator.generateCornerGrid(roots);
                    cornerReductionKernel = GlslGenerator.generateCornerReduction(
                            interpolations, root, flats);
                }
            }
            final int values = Math.multiplyExact(positions, cornerRootCount);
            if (!gpu.isReady(cornerGridKernel.glsl(), cornerReductionKernel.glsl())) {
                return null;
            }
            if (values > 16_777_216) return null;
            final double[] input = new double[5 + xs.coordinates.length + zs.coordinates.length];
            input[0] = positions;
            input[1] = levels;
            input[2] = xs.coordinates.length;
            input[3] = zs.coordinates.length;
            input[4] = baseY;
            int offset = 5;
            for (int x : xs.coordinates) input[offset++] = x;
            for (int z : zs.coordinates) input[offset++] = z;
            // The reduction reads its spline tables behind the column indices of the parameter block.
            final ByteBuffer tableBytes = ByteBuffer.wrap(cornerReductionKernel.layerBytes())
                    .order(ByteOrder.LITTLE_ENDIAN);
            final int[] splineTables = new int[tableBytes.remaining() / Integer.BYTES];
            tableBytes.asIntBuffer().get(splineTables);
            final int[] params = new int[GlslGenerator.REDUCTION_HEADER + width + height
                    + splineTables.length];
            params[0] = minX;
            params[1] = minZ;
            params[2] = width;
            params[3] = stride;
            params[4] = minY;
            params[5] = maxY;
            params[6] = xs.coordinates.length;
            params[7] = zs.coordinates.length;
            params[8] = levels;
            params[9] = cornerRootCount;
            params[10] = columns;
            params[11] = baseY;
            params[12] = GlslGenerator.REDUCTION_HEADER + width + height;
            System.arraycopy(xs.lowerIndices, 0, params, GlslGenerator.REDUCTION_HEADER, width);
            System.arraycopy(zs.lowerIndices, 0, params, GlslGenerator.REDUCTION_HEADER + width, height);
            System.arraycopy(splineTables, 0, params, params[12], splineTables.length);
            final long start = System.nanoTime();
            final int[] result = gpu.dispatchHeightGrid(cornerGridKernel.glsl(),
                    cornerReductionKernel.glsl(), input, positions, values,
                    cornerGridKernel.layerBytes(), params, isCanceled);
            lastGpuNanos = System.nanoTime() - start;
            lastStreamingLanes = 0;
            lastCorrectedColumns = 0;
            return correctHeights(result, minX, minZ, width, stride,
                    minY, maxY, true, isCanceled);
        } catch (CancellationException e) {
            return null;
        } catch (Throwable t) {
            gridFailed = true;
            WorldPreview.LOGGER.warn("[GPU] corner grid unavailable, falling back to CPU: {}", t.toString());
            return null;
        }
    }

    private record Axis(int[] coordinates, int[] lowerIndices) {
    }

    private static Axis cornerAxis(int origin, int count, int stride) {
        final int[] all = new int[Math.multiplyExact(count, 2)];
        for (int i = 0; i < count; i++) {
            final int lower = (origin + i * stride) & ~3;
            all[i * 2] = lower;
            all[i * 2 + 1] = lower + 4;
        }
        java.util.Arrays.sort(all);
        int size = 0;
        for (int coordinate : all) {
            if (size == 0 || coordinate != all[size - 1]) all[size++] = coordinate;
        }
        final int[] coordinates = java.util.Arrays.copyOf(all, size);
        final int[] indices = new int[count];
        for (int i = 0; i < count; i++) {
            indices[i] = java.util.Arrays.binarySearch(coordinates, (origin + i * stride) & ~3);
        }
        return new Axis(coordinates, indices);
    }

    /** Measured policy: reserve the 32-lane kernel for at most 64 columns. */
    static int selectStreamingLanes(int columns) {
        if (columns <= 0) throw new IllegalArgumentException("columns must be positive");
        if (columns <= LANE32_COLUMNS) return 32;
        if (columns <= LANE8_COLUMNS) return 8;
        return columns <= MAX_LANE_STREAMING_COLUMNS ? 4 : 1;
    }

    /** Each variant owns its lazy source and permanent failure state independently. */
    private final class LaneKernel {
        private final int lanes;
        private GlslGenerator.Kernel kernel;
        private boolean failed;

        LaneKernel(int lanes) {
            this.lanes = lanes;
        }

        synchronized GlslGenerator.Kernel get() {
            if (failed) return null;
            if (kernel == null) {
                kernel = GlslGenerator.generateStreamingLaneScan(interpolations, root, lanes);
            }
            return kernel;
        }

        synchronized void disable() {
            failed = true;
            kernel = null;
        }
    }

    private LaneKernel laneKernel(int lanes) {
        return switch (lanes) {
            case 32 -> streamingLane32;
            case 8 -> streamingLane8;
            case 4 -> streamingLane4;
            default -> throw new IllegalArgumentException("unsupported lane count " + lanes);
        };
    }

    private int[] tryHeights(int minBlockX, int minBlockZ, int width, int height,
                             int stride, int minY, int maxY, boolean rowMajor,
                             BooleanSupplier isCanceled) {
        if (failed || !GpuPolicy.enabled() || isCanceled.getAsBoolean()) {
            return null;
        }
        try {
            lastGpuNanos = 0;
            lastStreamingLanes = 0;
            lastCorrectedColumns = 0;
            if (width <= 0 || height <= 0 || stride <= 0 || stride % 4 != 0
                    || (minBlockX & 3) != 0 || (minBlockZ & 3) != 0
                    || (long) minBlockX + (long) (width - 1) * stride > Integer.MAX_VALUE
                    || (long) minBlockZ + (long) (height - 1) * stride > Integer.MAX_VALUE
                    || (long) maxY - minY > 65533) {
                return null;
            }
            final int columns = Math.multiplyExact(width, height);
            if (minY > maxY) {
                final int[] heights = new int[columns];
                java.util.Arrays.fill(heights, Integer.MIN_VALUE);
                return heights;
            }
            final double[] params = {minBlockX, minBlockZ, width, stride, minY, maxY,
                    columns, rowMajor ? 1 : 0};
            for (int laneCount = selectStreamingLanes(columns); laneCount > 1;
                 laneCount = laneCount == 32 ? 8 : 1) {
                final LaneKernel variant = laneKernel(laneCount);
                try {
                    final GlslGenerator.Kernel lanesKernel = variant.get();
                    if (lanesKernel == null) continue;
                    // Only queue the requested variant. An unbuilt/busy kernel is not a failure:
                    // keep this unit on the CPU rather than flooding the cold shader builder.
                    if (!gpu.isReady(lanesKernel.glsl())) return null;
                    final long start = System.nanoTime();
                    final int[] heights = gpu.dispatchStreamingLanes(lanesKernel.glsl(),
                            params, columns, laneCount, lanesKernel.layerBytes(), isCanceled);
                    lastGpuNanos = System.nanoTime() - start;
                    lastStreamingLanes = laneCount;
                    return correctHeights(heights, minBlockX, minBlockZ, width, stride,
                            minY, maxY, rowMajor, isCanceled);
                } catch (CancellationException e) {
                    // Includes transient shader OOM/build/device busy; retry the same lane later.
                    throw e;
                } catch (Throwable t) {
                    if (!gpu.isAvailable()) throw t;
                    variant.disable();
                    WorldPreview.LOGGER.warn(
                            "[GPU] {}-lane scan failed, trying fallback: {}", laneCount, t.toString());
                }
            }
            try {
                if (!gpu.isReady(streamingKernel.glsl())) {
                    return null;
                }
                final long start = System.nanoTime();
                final int[] heights = gpu.dispatchStreaming(streamingKernel.glsl(), params,
                        columns, streamingKernel.layerBytes(), isCanceled);
                lastGpuNanos = System.nanoTime() - start;
                lastStreamingLanes = 1;
                return correctHeights(heights, minBlockX, minBlockZ, width, stride,
                        minY, maxY, rowMajor, isCanceled);
            } catch (CancellationException e) {
                throw e;
            } catch (Throwable t) {
                if (!gpu.isAvailable()) throw t;
                WorldPreview.LOGGER.warn(
                        "[GPU] streaming scan failed, falling back to CPU: {}", t.toString());
                failed = true;
                return null;
            }
        } catch (CancellationException e) {
            return null;
        } catch (Throwable t) {
            failed = true;
            WorldPreview.LOGGER.warn("[GPU] height scan failed, reverting to CPU: {}", t.toString());
            return null;
        }
    }

    private int[] correctHeights(int[] heights, int minX, int minZ, int width, int stride,
                                  int minY, int maxY, boolean rowMajor,
                                  BooleanSupplier isCanceled) {
        for (int i = 0; i < heights.length; i++) {
            final int packed = heights[i];
            final int hitOffset = packed & 0xffff;
            final int riskOffset = packed >>> 16;
            if (riskOffset == 0) {
                heights[i] = hitOffset == 0 ? Integer.MIN_VALUE : minY + hitOffset - 1;
                continue;
            }
            if (isCanceled.getAsBoolean()) {
                return null;
            }
            final int x = minX + (rowMajor ? i % width : i / width) * stride;
            final int z = minZ + (rowMajor ? i / width : i % width) * stride;
            final ColumnEvaluator evaluator = new ColumnEvaluator(root, interpolations, x, z);
            int exact = Integer.MIN_VALUE;
            final int top = Math.min(maxY, Math.max(minY + riskOffset - 1,
                    hitOffset == 0 ? minY : minY + hitOffset - 2));
            for (int y = top; y >= minY; y--) {
                if ((y & 7) == 0 && isCanceled.getAsBoolean()) {
                    return null;
                }
                if (evaluator.density(y) > 0.0) {
                    exact = y + 1;
                    break;
                }
            }
            heights[i] = exact;
            lastCorrectedColumns++;
        }
        return isCanceled.getAsBoolean() ? null : heights;
    }

    /** Per-correction column: reuse each eight-corner cell across its eight blocks. */
    private static final class ColumnEvaluator {
        private final int x;
        private final int z;
        private final DensityGraph.Node upper;
        private final List<DensityGraph.Node> interpolations;
        private final List<DensityGraph.Node> values = new ArrayList<>();
        private final double[][] corners;
        private final DensityGraph.Evaluator fillerEvaluator = new DensityGraph.Evaluator();
        private final DensityGraph.Evaluator upperEvaluator = new DensityGraph.Evaluator();
        private int cellBase = Integer.MIN_VALUE;

        ColumnEvaluator(DensityGraph.Node root, List<DensityGraph.Node> interpolations,
                        int x, int z) {
            this.x = x;
            this.z = z;
            this.interpolations = interpolations;
            this.corners = new double[interpolations.size()][8];
            final Map<DensityGraph.Node, DensityGraph.Node> replacements = new IdentityHashMap<>();
            for (DensityGraph.Node interpolation : interpolations) {
                final DensityGraph.Node value = constant(0.0);
                replacements.put(interpolation, value);
                values.add(value);
            }
            for (DensityGraph.Node flat : GlslGenerator.flatRoots(root)) {
                replacements.put(flat, constant(DensityGraph.evalNode(flat, x, 0, z)));
            }
            this.upper = copy(root, replacements);
        }

        double density(int y) {
            final int base = y & ~7;
            if (base != cellBase) {
                final int x0 = x & ~3;
                final int z0 = z & ~3;
                for (int i = 0; i < interpolations.size(); i++) {
                    final DensityGraph.Node input = interpolations.get(i).in.get(0);
                    final double[] c = corners[i];
                    for (int corner = 0; corner < 8; corner++) {
                        final int usedCorner = corner & ((x & 3) == 0 ? ~1 : -1)
                                & ((z & 3) == 0 ? ~4 : -1);
                        if (usedCorner != corner) {
                            c[corner] = c[usedCorner];
                        } else {
                            c[corner] = fillerEvaluator.eval(input,
                                    x0 + ((corner & 1) == 0 ? 0 : 4),
                                    base + ((corner & 2) == 0 ? 0 : 8),
                                    z0 + ((corner & 4) == 0 ? 0 : 4));
                        }
                    }
                }
                cellBase = base;
            }
            for (int i = 0; i < interpolations.size(); i++) {
                final double[] c = corners[i];
                values.get(i).numbers[0] = net.minecraft.util.Mth.lerp3(
                        (x & 3) * 0.25, (y & 7) * 0.125, (z & 3) * 0.25,
                        c[0], c[1], c[2], c[3], c[4], c[5], c[6], c[7]);
            }
            return upperEvaluator.eval(upper, x, y, z);
        }

        private static DensityGraph.Node constant(double value) {
            final DensityGraph.Node node = new DensityGraph.Node();
            node.kind = DensityGraph.Kind.CONSTANT;
            node.numbers = new double[]{value};
            return node;
        }

        private static DensityGraph.Node copy(DensityGraph.Node source,
                Map<DensityGraph.Node, DensityGraph.Node> copies) {
            final DensityGraph.Node known = copies.get(source);
            if (known != null) return known;
            final DensityGraph.Node node = new DensityGraph.Node();
            copies.put(source, node);
            node.kind = source.kind;
            node.mode = source.mode;
            node.numbers = source.numbers;
            node.noise = source.noise;
            node.d0 = source.d0;
            node.d1 = source.d1;
            node.shifted = source.shifted;
            node.rarity = source.rarity;
            node.rarityTable = source.rarityTable;
            node.cellXz = source.cellXz;
            node.cellY = source.cellY;
            node.blended = source.blended;
            for (DensityGraph.Node child : source.in) node.in.add(copy(child, copies));
            node.spline = copySpline(source.spline, copies);
            return node;
        }

        private static DensityGraph.SplineTree copySpline(DensityGraph.SplineTree source,
                Map<DensityGraph.Node, DensityGraph.Node> copies) {
            if (!(source instanceof DensityGraph.SplineMultipoint multi)) return source;
            final DensityGraph.SplineTree[] values = new DensityGraph.SplineTree[multi.values().length];
            for (int i = 0; i < values.length; i++) values[i] = copySpline(multi.values()[i], copies);
            return new DensityGraph.SplineMultipoint(copy(multi.coordinate(), copies),
                    multi.locations(), multi.derivatives(), values);
        }
    }

    boolean hasStreamingScan() {
        return streamingKernel != null;
    }

    @Override
    public void close() {
        failed = true;
        try {
            gpu.close();
        } catch (Throwable t) {
            WorldPreview.LOGGER.warn("[GPU] close failed: {}", t.toString());
        }
    }

    static List<DensityGraph.Node> outermostInterpolations(DensityGraph graph) {
        final List<DensityGraph.Node> all = new ArrayList<>();
        for (DensityGraph.Node node : graph.nodes()) {
            if (node.kind == DensityGraph.Kind.INTERPOLATED) {
                all.add(node);
            }
        }
        final List<DensityGraph.Node> outermost = new ArrayList<>();
        for (DensityGraph.Node candidate : all) {
            boolean nested = false;
            for (DensityGraph.Node other : all) {
                if (other != candidate && contains(other.in.get(0), candidate,
                        Collections.newSetFromMap(new IdentityHashMap<>()))) {
                    nested = true;
                    break;
                }
            }
            if (!nested) {
                outermost.add(candidate);
            }
        }
        return outermost;
    }

    private static boolean contains(DensityGraph.Node root, DensityGraph.Node target,
                                    Set<DensityGraph.Node> seen) {
        if (root == target) {
            return true;
        }
        if (!seen.add(root)) {
            return false;
        }
        for (DensityGraph.Node child : root.in) {
            if (contains(child, target, seen)) {
                return true;
            }
        }
        if (root.kind == DensityGraph.Kind.SPLINE) {
            return containsSpline(root.spline, target, seen);
        }
        return false;
    }

    private static boolean containsSpline(DensityGraph.SplineTree tree,
                                          DensityGraph.Node target,
                                          Set<DensityGraph.Node> seen) {
        if (tree instanceof DensityGraph.SplineMultipoint multipoint) {
            if (contains(multipoint.coordinate(), target, seen)) {
                return true;
            }
            for (DensityGraph.SplineTree value : multipoint.values()) {
                if (containsSpline(value, target, seen)) {
                    return true;
                }
            }
        }
        return false;
    }
}
