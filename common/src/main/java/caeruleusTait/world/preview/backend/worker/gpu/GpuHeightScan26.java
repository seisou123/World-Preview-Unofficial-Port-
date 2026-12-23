// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker.gpu;

import caeruleusTait.world.preview.WorldPreview;
import caeruleusTait.world.preview.backend.export.NoiseHeightSampler26;
import caeruleusTait.world.preview.backend.worker.SampleUtils;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.DensityBufferPool;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/**
 * GPU-accelerated exact height scan for 26.3.
 *
 * <p>The density graph is split at its interpolation nodes and evaluated in two
 * fused Vulkan kernels. Pass 1 evaluates the interpolation inputs at every cell
 * corner of the scan lattice. Pass 2 walks each column top-down, performs the
 * same per-block interpolation ramp as vanilla's bulk path, evaluates the
 * (small) nonlinear graph above the interpolation and writes the top solid
 * height per column. Interpolating the final density directly would be wrong:
 * operators such as {@code squeeze} above the interpolation are nonlinear.</p>
 *
 * <p>Large units scan Y in bands and remove resolved columns before the next
 * band. Each band shares one command buffer and keeps intermediate values on
 * the device; only the resulting heights are read back. Large corner batches
 * first evaluate Y-invariant subgraphs once per column and reuse their values
 * in the corner kernel. Smaller batches avoid this extra pass.</p>
 *
 * <p>If the upper graph contains a node the scan kernel cannot express (noise,
 * splines), or its kernel fails at runtime, the upper graph falls back to the
 * CPU while pass 1 stays on the GPU. Every other failure (no Vulkan device,
 * unsupported density function, shader compilation, device loss) makes the
 * caller fall back to {@code BulkDensityScan}. The "GPU acceleration" setting
 * and {@code -Dworldpreview.gpuHeightScan} are resolved by {@link GpuPolicy};
 * every pass checks it when it starts.
 * {@code -Dworldpreview.gpuUpperGraph=false} forces the CPU upper graph.
 * {@code -Dworldpreview.gpuHeightBandCells=0} disables Y banding, and
 * {@code -Dworldpreview.gpuLazyBranches=false} restores eager corner evaluation.
 * {@code -Dworldpreview.gpuColumnCache=false} disables the column prepass.
 * Large units can fuse corner evaluation and scanning in one invocation per
 * column; {@code -Dworldpreview.gpuStreamingScan=false} keeps the staged path.</p>
 */
public final class GpuHeightScan26 implements AutoCloseable {
    private static final int BAND_CELLS = Math.clamp(
            Integer.getInteger("worldpreview.gpuHeightBandCells", 12), 0, 64);
    private static final int MIN_BANDED_COLUMNS = 2048;

    private final VulkanGpu gpu;
    private final DensityGraph26 graph;
    private final List<DensityGraph26.Node> interpolations;
    private final GlslGenerator26.Kernel kernel;
    private volatile GlslGenerator26.ColumnKernel columnKernel;
    private volatile GlslGenerator26.Kernel streamingKernel;
    private volatile GlslGenerator26.Kernel streamingLaneKernel8;
    private volatile GlslGenerator26.Kernel streamingLaneKernel4;
    private final int rootCount;
    private static final int MIN_CACHED_POSITIONS = 8192;
    private static final int MIN_STREAMING_COLUMNS = 4096;
    private static final int MAX_LANE_STREAMING_COLUMNS = 1024;
    private static final int LANE8_COLUMNS = 256;
    /** Fused upper-graph scan kernel; cleared if it fails at runtime. */
    private volatile GlslGenerator26.Kernel upperKernel;
    /** Bound caches and the unsynchronized official scratch pool stay on one worker. */
    private ThreadLocal<RecheckState> exactDensity;

    record RecheckState(DensitySampler.Bound bound, DensityBufferPool pool) {
        static RecheckState create(RandomState state, NoiseGeneratorSettings settings) {
            // Age is unused: every recheck clears idle scratch, but keeps vanilla caches.
            final DensityBufferPool pool = new DensityBufferPool(0);
            final DensitySampler.Bound bound = state.samplersWithContext(SamplerContext.builder()
                    .useBufferArena(pool).enableCaches().build()).get(settings.noiseRouter().finalDensity());
            return new RecheckState(bound, pool);
        }
    }
    private volatile GlslGenerator26.Kernel gridUpperKernel;
    private RandomState surfaceState;
    private NoiseGeneratorSettings surfaceSettings;
    private volatile GpuSurfaceSampler26 surfaceSampler;
    private boolean surfaceSamplerTried;
    private GpuClimateSampler26 climateSampler;
    private boolean climateSamplerTried;
    private volatile boolean offGridFailed;
    private volatile boolean failed;
    private static final BooleanSupplier NEVER_CANCELED = () -> false;
    /** Diagnostics for the most recent scan on this scanner. */
    volatile long lastGpuNanos;
    volatile long lastCornerPositions;
    /** Coordinate-input payload bytes of successful corner submissions, excluding layers/scan params. */
    volatile long lastCornerInputBytes;
    volatile int lastBands;
    volatile int lastCachedBands;
    volatile boolean lastStreaming;
    volatile int lastStreamingLanes;
    volatile int lastRecheckedColumns;
    volatile long lastRecheckNanos;
    volatile boolean lastOffGrid;

    GpuHeightScan26(VulkanGpu gpu, DensityGraph26 graph,
                            List<DensityGraph26.Node> interpolations,
                            GlslGenerator26.Kernel kernel,
                            GlslGenerator26.Kernel upperKernel) {
        this(gpu, graph, interpolations, kernel, upperKernel, null);
    }

    GpuHeightScan26(VulkanGpu gpu, DensityGraph26 graph,
                    List<DensityGraph26.Node> interpolations, GlslGenerator26.Kernel kernel,
                    GlslGenerator26.Kernel upperKernel, GlslGenerator26.ColumnKernel columnKernel) {
        this(gpu, graph, interpolations, kernel, upperKernel, columnKernel, null);
    }

    GpuHeightScan26(VulkanGpu gpu, DensityGraph26 graph,
                    List<DensityGraph26.Node> interpolations, GlslGenerator26.Kernel kernel,
                    GlslGenerator26.Kernel upperKernel, GlslGenerator26.ColumnKernel columnKernel,
                    GlslGenerator26.Kernel streamingKernel) {
        this(gpu, graph, interpolations, kernel, upperKernel, columnKernel, streamingKernel,
                null, null);
    }

    GpuHeightScan26(VulkanGpu gpu, DensityGraph26 graph,
                    List<DensityGraph26.Node> interpolations, GlslGenerator26.Kernel kernel,
                    GlslGenerator26.Kernel upperKernel, GlslGenerator26.ColumnKernel columnKernel,
                    GlslGenerator26.Kernel streamingKernel, GlslGenerator26.Kernel streamingLaneKernel8,
                    GlslGenerator26.Kernel streamingLaneKernel4) {
        this.gpu = gpu;
        this.graph = graph;
        this.interpolations = interpolations;
        this.kernel = kernel;
        this.columnKernel = columnKernel;
        this.streamingKernel = streamingKernel;
        this.streamingLaneKernel8 = streamingLaneKernel8;
        this.streamingLaneKernel4 = streamingLaneKernel4;
        this.upperKernel = upperKernel;
        this.rootCount = interpolations.size();
    }

    /** Distinguishes a policy skip from an actual graph/device attempt. */
    public record Creation(boolean attempted, @org.jetbrains.annotations.Nullable GpuHeightScan26 scanner) {}

    public static Creation tryCreate(SampleUtils sampleUtils) {
        if (sampleUtils == null || !GpuPolicy.enabled()) return new Creation(false, null);
        // This is the final policy gate. The private overload below does not
        // recheck/latch policy: once here a real graph/device attempt is made.
        return new Creation(true, create(sampleUtils.randomState(), sampleUtils.noiseGeneratorSettings()));
    }

    public static GpuHeightScan26 create(SampleUtils sampleUtils) {
        return tryCreate(sampleUtils).scanner();
    }

    /** Test entry point: the caller decides whether a device is used. */
    static GpuHeightScan26 create(RandomState randomState, NoiseGeneratorSettings settings) {
        return create(randomState, settings, Boolean.parseBoolean(
                System.getProperty("worldpreview.gpuUpperGraph", "true")));
    }

    static GpuHeightScan26 create(RandomState randomState, NoiseGeneratorSettings settings,
                                  boolean gpuUpperGraph) {
        return create(randomState, settings, gpuUpperGraph, Boolean.parseBoolean(
                System.getProperty("worldpreview.gpuLazyBranches", "true")));
    }

    static GpuHeightScan26 create(RandomState randomState, NoiseGeneratorSettings settings,
                                  boolean gpuUpperGraph, boolean lazyBranches) {
        return create(randomState, settings, gpuUpperGraph, lazyBranches, Boolean.parseBoolean(
                System.getProperty("worldpreview.gpuColumnCache", "true")));
    }

    static GpuHeightScan26 create(RandomState randomState, NoiseGeneratorSettings settings,
                                  boolean gpuUpperGraph, boolean lazyBranches, boolean cacheColumns) {
        return create(randomState, settings, gpuUpperGraph, lazyBranches, cacheColumns,
                Boolean.parseBoolean(System.getProperty("worldpreview.gpuStreamingScan", "true")));
    }

    static GpuHeightScan26 create(RandomState randomState, NoiseGeneratorSettings settings,
                                  boolean gpuUpperGraph, boolean lazyBranches, boolean cacheColumns,
                                  boolean streaming) {
        VulkanGpu gpu = null;
        try {
            if (randomState == null || settings == null) {
                return null;
            }
            gpu = VulkanGpu.createOrNull();
            if (gpu == null) {
                WorldPreview.LOGGER.info("[GPU] height scan disabled: no Vulkan compute device");
                return null;
            }
            if (!gpu.supportsFloat64()) {
                WorldPreview.LOGGER.info("[GPU] height scan disabled: device lacks shaderFloat64");
                gpu.close();
                return null;
            }
            final DensityGraph26 graph = DensityGraph26.build(
                    randomState, settings.noiseRouter().finalDensity());
            final List<DensityGraph26.Node> outermost = outermostInterpolations(graph);
            if (outermost.isEmpty()) {
                WorldPreview.LOGGER.info("[GPU] height scan disabled: no interpolation nodes");
                gpu.close();
                return null;
            }
            // Pass 1 evaluates the fillers on a lattice whose Y step is hardcoded
            // to 8 and treats the interpolation nodes as identities, so every
            // outermost interpolation must use the vanilla 4/8 cell and the scan
            // lattice must land on cell corners (checked per scan in scan()).
            final int cellXz = outermost.get(0).i0;
            final int cellY = outermost.get(0).i1;
            for (DensityGraph26.Node node : outermost) {
                if (node.i0 != cellXz || node.i1 != cellY) {
                    WorldPreview.LOGGER.info(
                            "[GPU] height scan disabled: mixed interpolation cell sizes");
                    gpu.close();
                    return null;
                }
            }
            if (cellXz != 4 || cellY != 8) {
                WorldPreview.LOGGER.info(
                        "[GPU] height scan disabled: unsupported interpolation cell size {}/{}", cellXz, cellY);
                gpu.close();
                return null;
            }
            for (int r = 0; r < outermost.size(); r++) {
                outermost.get(r).gpuRootIndex = r;
            }
            final List<DensityGraph26.Node> fillers = new ArrayList<>(outermost.size());
            for (DensityGraph26.Node interpolation : outermost) {
                fillers.add(interpolation.in.get(0));
            }
            final GlslGenerator26.Kernel kernel = GlslGenerator26.generateCornerGrid(fillers, lazyBranches);
            if (kernel.nodes().stream().anyMatch(node -> node.kind == DensityGraph26.Kind.INTERPOLATED)) {
                WorldPreview.LOGGER.info("[GPU] height scan disabled: nested interpolation in a filler");
                gpu.close();
                return null;
            }
            GlslGenerator26.ColumnKernel columnKernel = null;
            if (cacheColumns && lazyBranches) {
                try {
                    columnKernel = GlslGenerator26.generateColumnCachedGrid(
                            fillers, GlslGenerator26.yInvariantNodes(kernel.nodes()));
                } catch (RuntimeException e) {
                    WorldPreview.LOGGER.info("[GPU] column cache unavailable: {}", e.toString());
                }
            }
            GlslGenerator26.Kernel upperKernel = null;
            if (gpuUpperGraph) {
                try {
                    upperKernel = GlslGenerator26.generateUpperScan(outermost, graph.root(), true);
                } catch (UnsupportedOperationException e) {
                    WorldPreview.LOGGER.info("[GPU] upper graph stays on CPU: {}", e.getMessage());
                }
            }
            GlslGenerator26.Kernel streamingKernel = null;
            GlslGenerator26.Kernel streamingLaneKernel8 = null;
            GlslGenerator26.Kernel streamingLaneKernel4 = null;
            if (streaming && lazyBranches && cacheColumns && upperKernel != null) {
                try {
                    streamingKernel = GlslGenerator26.generateStreamingScan(outermost, graph.root(), true);
                    streamingLaneKernel8 = GlslGenerator26.generateStreamingLaneScan(
                            outermost, graph.root(), 8, true);
                    streamingLaneKernel4 = GlslGenerator26.generateStreamingLaneScan(
                            outermost, graph.root(), 4, true);
                } catch (RuntimeException e) {
                    WorldPreview.LOGGER.info("[GPU] streaming scan unavailable: {}", e.toString());
                }
            }
            WorldPreview.LOGGER.info(
                    "[GPU] height scan ready on {}: roots={}, nodes={}, layers={}, upper={}, bandCells={}, lazyBranches={}, columnCache={}, streaming={}",
                    gpu.deviceName(), fillers.size(), kernel.nodeCount(), kernel.layerCount(),
                    upperKernel == null ? "cpu" : "gpu (" + upperKernel.nodeCount() + " nodes)",
                    BAND_CELLS, lazyBranches, columnKernel == null ? 0 : columnKernel.valuesPerColumn(),
                    streamingKernel == null ? "none" : "gpu (lanes=1/4/8)");
            final GpuHeightScan26 scanner = new GpuHeightScan26(gpu, graph, outermost, kernel, upperKernel,
                    columnKernel, streamingKernel, streamingLaneKernel8, streamingLaneKernel4);
            scanner.exactDensity = ThreadLocal.withInitial(() -> RecheckState.create(randomState, settings));
            scanner.surfaceState = randomState;
            scanner.surfaceSettings = settings;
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
        return tryScan(new Grid(minBlockX, minBlockZ, ptsPerAxis, ptsPerAxis, stride, false),
                minY, maxY, BAND_CELLS, isCanceled, true);
    }

    /** Surface estimates share this world's Vulkan queue, caches and scanner lifetime. */
    public float[] trySurfaceEstimateGrid(int minX, int minZ, int width, int height, int stride,
                                          BooleanSupplier isCanceled) {
        if (failed || !GpuPolicy.enabled() || isCanceled.getAsBoolean()
                || surfaceState == null || surfaceSettings == null) return null;
        final GpuSurfaceSampler26 sampler;
        synchronized (this) {
            if (failed) return null;
            if (!surfaceSamplerTried) {
                surfaceSamplerTried = true;
                surfaceSampler = GpuSurfaceSampler26.create(gpu, surfaceState, surfaceSettings);
            }
            sampler = surfaceSampler;
        }
        return sampler == null ? null : sampler.tryGrid(minX, minZ, width, height, stride, isCanceled);
    }

    /** Climate batches borrow this scanner's device and are closed with it. */
    public float[] tryClimateBatch(double[] packed, int count, BooleanSupplier isCanceled) {
        if (failed || !GpuPolicy.enabled() || isCanceled.getAsBoolean()
                || Thread.currentThread().isInterrupted() || surfaceState == null || surfaceSettings == null) return null;
        final GpuClimateSampler26 sampler;
        synchronized (this) {
            if (failed || !GpuPolicy.enabled() || isCanceled.getAsBoolean()) return null;
            sampler = climateSampler(() -> GpuClimateSampler26.tryCreate(
                    gpu, surfaceState, surfaceSettings.noiseRouter()));
        }
        return sampler == null ? null : sampler.trySample(packed, count, isCanceled);
    }

    /** Supplier seam preserves the factory's outcome even if policy changes again before return. */
    synchronized GpuClimateSampler26 climateSampler(java.util.function.Supplier<GpuClimateSampler26.Creation> factory) {
        if (failed || !GpuPolicy.enabled()) return null;
        if (!climateSamplerTried) {
            final GpuClimateSampler26.Creation result = factory.get();
            climateSampler = result.sampler();
            climateSamplerTried = result.attempted();
        }
        return climateSampler;
    }

    /**
     * Rectangular export lattice, in row-major order: {@code row * width + column}.
     * A null result requests the CPU fallback; cancellation never disables this scanner.
     */
    public int[] tryTopSolidHeightGrid(int minBlockX, int minBlockZ, int width, int height,
                                       int stride, int minY, int maxY, BooleanSupplier isCanceled) {
        return tryScan(new Grid(minBlockX, minBlockZ, width, height, stride, true),
                minY, maxY, BAND_CELLS, isCanceled, true);
    }

    public int[] tryTopSolidHeightGrid(int minBlockX, int minBlockZ, int width, int height,
                                       int stride, int minY, int maxY) {
        return tryTopSolidHeightGrid(minBlockX, minBlockZ, width, height, stride,
                minY, maxY, NEVER_CANCELED);
    }

    int[] tryTopSolidHeightsWithBands(int minBlockX, int minBlockZ, int ptsPerAxis,
                                      int stride, int minY, int maxY, int bandCells) {
        return tryScan(new Grid(minBlockX, minBlockZ, ptsPerAxis, ptsPerAxis, stride, false),
                minY, maxY, bandCells, NEVER_CANCELED, false);
    }

    record Grid(int minX, int minZ, int width, int height, int stride, boolean rowMajor) {
        int columns() { return width * height; }
        int column(int ix, int iz) { return rowMajor ? iz * width + ix : ix * height + iz; }
        int x(int column) { return minX + (rowMajor ? column % width : column / height) * stride; }
        int z(int column) { return minZ + (rowMajor ? column / width : column % height) * stride; }
        int shaderWidth() { return rowMajor ? -width : height; }
        double[] streamingParams(int minY, int maxY) {
            return new double[]{minX, minZ, rowMajor ? width : height, stride,
                    minY, maxY, columns(), rowMajor ? 1 : 0};
        }
        boolean valid() {
            return width > 0 && height > 0 && stride > 0
                    && (long) width * height <= 1_048_576
                    && (long) (width - 1) * stride <= Integer.MAX_VALUE
                    && (long) (height - 1) * stride <= Integer.MAX_VALUE
                    && minX + (long) (width - 1) * stride <= Integer.MAX_VALUE - 8L
                    && minZ + (long) (height - 1) * stride <= Integer.MAX_VALUE - 8L
                    && minX >= Integer.MIN_VALUE + 8 && minZ >= Integer.MIN_VALUE + 8;
        }
    }

    /** Compact coordinate input; exactly the former packed position order, not a sampling approximation. */
    record CornerGrid(double[] input, int positions, int columns, int levels) {
        static CornerGrid aligned(Grid grid, int yStart, int levels, int[] active, int columns) {
            final int positions = Math.multiplyExact(columns, levels);
            final double[] input = new double[10 + (active == null ? 0 : columns)];
            input[0] = levels;
            input[1] = positions;
            input[2] = columns;
            input[3] = grid.rowMajor ? grid.width : grid.height;
            input[4] = grid.stride;
            input[5] = grid.minX;
            input[6] = grid.minZ;
            input[7] = yStart;
            input[8] = active == null ? 0 : 1;
            input[9] = grid.rowMajor ? 1 : 0;
            if (active != null) {
                for (int i = 0; i < columns; i++) input[10 + i] = active[i];
            }
            return new CornerGrid(input, positions, columns, levels);
        }

        static CornerGrid sparse(CornerAxis xs, CornerAxis zs, int yStart, int levels) {
            final int columns = Math.multiplyExact(xs.coordinates.length, zs.coordinates.length);
            final int positions = Math.multiplyExact(columns, levels);
            final double[] input = new double[10 + xs.coordinates.length + zs.coordinates.length];
            input[0] = levels;
            input[1] = positions;
            input[2] = columns;
            input[3] = xs.coordinates.length;
            input[7] = yStart;
            input[8] = 2;
            input[9] = 1;
            int p = 10;
            for (int x : xs.coordinates) input[p++] = x;
            for (int z : zs.coordinates) input[p++] = z;
            return new CornerGrid(input, positions, columns, levels);
        }
    }

    private int[] tryScan(Grid grid, int minY, int maxY, int bandCells,
                           BooleanSupplier isCanceled, boolean allowStreaming) {
        if (failed || !GpuPolicy.enabled() || isCanceled.getAsBoolean() || !grid.valid()
                || minY < Integer.MIN_VALUE + 8 || maxY > Integer.MAX_VALUE - 8
                || (long) maxY - minY >= 65_534) {
            return null;
        }
        try {
            lastGpuNanos = 0;
            lastCornerPositions = 0;
            lastCornerInputBytes = 0;
            lastBands = 0;
            lastCachedBands = 0;
            lastStreaming = false;
            lastStreamingLanes = 0;
            lastRecheckedColumns = 0;
            lastRecheckNanos = 0;
            lastOffGrid = false;
            final int columns = grid.columns();
            if (minY > maxY) {
                final int[] heights = new int[columns];
                java.util.Arrays.fill(heights, Integer.MIN_VALUE);
                return heights;
            }
            final int[] uncertain = exactDensity == null ? null : new int[columns];
            if (uncertain != null) java.util.Arrays.fill(uncertain, Integer.MIN_VALUE);
            final int cellXz = interpolations.get(0).i0;
            if (cellXz <= 0) return null;
            if (grid.stride % cellXz != 0 || Math.floorMod(grid.minX, cellXz) != 0
                    || Math.floorMod(grid.minZ, cellXz) != 0) {
                // Keep the legacy square API contract (unaligned means CPU fallback);
                // only terrain export opts into the separate four-corner lattice.
                if (!grid.rowMajor || offGridFailed || exactDensity == null || upperKernel == null) return null;
                final int[] heights = scanOffGrid(grid, minY, maxY, isCanceled, uncertain);
                return correctHeights(heights, grid, minY, maxY, uncertain, true, isCanceled);
            }
            final GlslGenerator26.Kernel streaming = streamingKernel;
            if (allowStreaming && upperKernel != null && (long) maxY - minY >= 63) {
                if (streaming != null && columns >= MIN_STREAMING_COLUMNS) {
                    try {
                        final long start = System.nanoTime();
                        final int[] words = gpu.dispatchStreaming(streaming.glsl(),
                                grid.streamingParams(minY, maxY), columns, streaming.layerBytes(), isCanceled);
                        lastGpuNanos = System.nanoTime() - start;
                        lastStreaming = true;
                        lastStreamingLanes = 1;
                        decodeHeights(words, minY, null, uncertain);
                        return correctHeights(words, grid, minY, maxY, uncertain, false, isCanceled);
                    } catch (CancellationException e) {
                        throw e;
                    } catch (Throwable t) {
                        if (!gpu.isAvailable()) throw t;
                        streamingKernel = null;
                        WorldPreview.LOGGER.warn(
                                "[GPU] streaming scan failed, using staged scan: {}", t.toString());
                    }
                } else if (columns <= MAX_LANE_STREAMING_COLUMNS) {
                    final int laneCount = columns <= LANE8_COLUMNS ? 8 : 4;
                    final GlslGenerator26.Kernel lanesKernel = laneCount == 8
                            ? streamingLaneKernel8 : streamingLaneKernel4;
                    if (lanesKernel != null) {
                        try {
                            final long start = System.nanoTime();
                            final int[] words = gpu.dispatchStreamingLanes(lanesKernel.glsl(),
                                    grid.streamingParams(minY, maxY), columns, laneCount,
                                    lanesKernel.layerBytes(), isCanceled);
                            lastGpuNanos = System.nanoTime() - start;
                            lastStreaming = true;
                            lastStreamingLanes = laneCount;
                            decodeHeights(words, minY, null, uncertain);
                            return correctHeights(words, grid, minY, maxY, uncertain, false, isCanceled);
                        } catch (CancellationException e) {
                            throw e;
                        } catch (Throwable t) {
                            if (!gpu.isAvailable()) throw t;
                            if (laneCount == 8) streamingLaneKernel8 = null;
                            else streamingLaneKernel4 = null;
                            WorldPreview.LOGGER.warn(
                                    "[GPU] lane scan failed, using staged scan: {}", t.toString());
                        }
                    }
                }
            }
            final int[] heights = bandCells > 0 && upperKernel != null && columns >= MIN_BANDED_COLUMNS
                    ? scanBanded(grid, minY, maxY, Math.min(bandCells, 64), isCanceled, uncertain)
                    : scan(grid, minY, maxY, isCanceled, uncertain);
            return correctHeights(heights, grid, minY, maxY, uncertain, false, isCanceled);
        } catch (CancellationException e) {
            return null;
        } catch (Throwable t) {
            failed = true;
            WorldPreview.LOGGER.warn("[GPU] height scan failed, reverting to CPU: {}", t.toString());
            return null;
        }
    }

    private int[] scanBanded(Grid grid, int minY, int maxY, int bandCells,
                             BooleanSupplier isCanceled, int[] uncertain) {
        final int columns = grid.columns();
        final int[] heights = new int[columns];
        java.util.Arrays.fill(heights, Integer.MIN_VALUE);
        final int[] active = new int[columns];
        for (int i = 0; i < columns; i++) active[i] = i;
        int remaining = columns;
        // Group complete slabs to match the preview's Y partition.
        final int bandHeight = Math.max(32, bandCells * 8 / 32 * 32);
        for (int top = maxY; top >= minY && remaining > 0;) {
            if (failed || isCanceled.getAsBoolean()) return null;
            final int bottom = remaining < MIN_BANDED_COLUMNS ? minY
                    : Math.max(minY, top - bandHeight + 1);
            final int yStart = Math.floorDiv(bottom, 8) * 8;
            final int levels = Math.floorDiv(top + 7, 8) - Math.floorDiv(yStart, 8) + 1;
            if ((long) remaining * levels > 1_048_576
                    || (long) remaining * levels * rootCount > 4_194_304) return null;
            final int positions = remaining * levels;
            final CornerGrid corners = CornerGrid.aligned(grid, yStart, levels, active, remaining);
            final int[] params = new int[11 + remaining];
            params[0] = grid.minX;
            params[1] = grid.minZ;
            params[2] = grid.shaderWidth();
            params[3] = grid.stride;
            params[4] = yStart;
            params[5] = bottom;
            params[6] = top;
            params[7] = 8;
            params[8] = levels;
            params[9] = rootCount;
            params[10] = remaining;
            System.arraycopy(active, 0, params, 11, remaining);

            final GlslGenerator26.Kernel upper = upperKernel;
            if (upper == null) return scan(grid, minY, maxY, isCanceled, uncertain);
            final long gpuStart = System.nanoTime();
            final int[] bandHeights;
            try {
                bandHeights = dispatchHeights(upper, corners, params, isCanceled);
            } catch (CancellationException e) {
                throw e;
            } catch (Throwable t) {
                if (!gpu.isAvailable()) throw t;
                upperKernel = null;
                WorldPreview.LOGGER.warn("[GPU] combined scan failed, using CPU upper graph: {}", t.toString());
                return scan(grid, minY, maxY, isCanceled, uncertain);
            }
            lastGpuNanos += System.nanoTime() - gpuStart;
            lastCornerPositions += positions;
            lastBands++;
            decodeHeights(bandHeights, bottom, active, uncertain);
            int unresolved = 0;
            for (int a = 0; a < remaining; a++) {
                if (bandHeights[a] == Integer.MIN_VALUE) active[unresolved++] = active[a];
                else heights[active[a]] = bandHeights[a];
            }
            remaining = unresolved;
            top = bottom - 1;
        }
        return heights;
    }

    private int[] scan(Grid grid, int minY, int maxY, BooleanSupplier isCanceled, int[] uncertain) {
        final int yStart = Math.floorDiv(minY, 8) * 8;
        final int levels = Math.floorDiv(maxY + 7, 8) - Math.floorDiv(yStart, 8) + 1;
        final int columns = grid.columns();
        if ((long) columns * levels > 1_048_576
                || (long) columns * levels * rootCount > 4_194_304) return null;
        final int positions = columns * levels;

        final CornerGrid corners = CornerGrid.aligned(grid, yStart, levels, null, columns);

        final GlslGenerator26.Kernel upper = this.upperKernel;
        if (upper != null) {
            final int[] params = {
                    grid.minX, grid.minZ, grid.shaderWidth(), grid.stride,
                    yStart, minY, maxY, 8, levels, rootCount, columns
            };
            try {
                final long gpuStart = System.nanoTime();
                final int[] heights = dispatchHeights(upper, corners, params, isCanceled);
                lastGpuNanos = System.nanoTime() - gpuStart;
                lastCornerPositions = positions;
                lastBands = 1;
                decodeHeights(heights, minY, null, uncertain);
                return heights;
            } catch (CancellationException e) {
                throw e;
            } catch (Throwable t) {
                if (!gpu.isAvailable()) {
                    throw t;
                }
                this.upperKernel = null;
                WorldPreview.LOGGER.warn("[GPU] combined scan failed, using CPU upper graph: {}", t.toString());
            }
        }
        if (isCanceled.getAsBoolean()) {
            return null;
        }
        final long gpuStart = System.nanoTime();
        final float[] values = gpu.dispatchGridWithLayers(
                kernel.glsl(), corners.input(), positions, positions * rootCount, kernel.layerBytes(), isCanceled);
        lastGpuNanos = System.nanoTime() - gpuStart;
        lastCornerInputBytes += (long) corners.input().length * Double.BYTES;
        lastCornerPositions = positions;
        lastBands = 1;
        if (isCanceled.getAsBoolean()) {
            return null;
        }

        // CPU upper graph fallback: install the corner provider once per scan
        // instead of once per block, and cache the column index per column.
        final class ColumnProvider implements DensityGraph26.CornerProvider {
            int column;

            @Override
            public boolean provides(DensityGraph26.Node node) {
                return node.gpuRootIndex >= 0;
            }

            @Override
            public float value(DensityGraph26.Node node, int x, int y, int z) {
                final int level = Math.floorDiv(y - yStart, 8);
                final int pos = (column * levels + level) * rootCount + node.gpuRootIndex;
                final float v0 = values[pos];
                final int inCell = Math.floorMod(y, 8);
                if (inCell == 0) {
                    return v0;
                }
                return DensityGraph26.bulkLinear(v0, values[pos + rootCount], inCell, 8);
            }
        }

        final ColumnProvider provider = new ColumnProvider();
        final DensityGraph26.CornerProvider previous = DensityGraph26.pushProvider(provider);
        try {
            final int[] heights = new int[columns];
            java.util.Arrays.fill(heights, Integer.MIN_VALUE);
            for (int column = 0; column < columns; column++) {
                if (failed || isCanceled.getAsBoolean()) return null;
                final int x = grid.x(column);
                final int z = grid.z(column);
                provider.column = column;
                for (int y = maxY; y >= minY; y--) {
                    if ((y & 31) == 0 && isCanceled.getAsBoolean()) return null;
                    final float density = DensityGraph26.evalNode(graph.root(), x, y, z);
                    if (uncertain != null && (!Float.isFinite(density) || Math.abs(density) < 0.001F)) {
                        uncertain[column] = Math.max(uncertain[column], y);
                    }
                    if (density > 0.0F) {
                        heights[column] = y + 1;
                        break;
                    }
                }
            }
            return heights;
        } finally {
            DensityGraph26.popProvider(previous);
        }
    }

    private int[] scanOffGrid(Grid grid, int minY, int maxY, BooleanSupplier isCanceled,
                               int[] uncertain) {
        try {
            final int cell = interpolations.getFirst().i0;
            final CornerAxis xs = cornerAxis(grid.minX, grid.width, grid.stride, cell);
            final CornerAxis zs = cornerAxis(grid.minZ, grid.height, grid.stride, cell);
            final int cornerWidth = xs.coordinates.length;
            final int cornerHeight = zs.coordinates.length;
            final int yStart = Math.floorDiv(minY, 8) * 8;
            final int levels = Math.floorDiv(maxY, 8) - Math.floorDiv(minY, 8) + 2;
            // A sparse grid needs only each requested position's enclosing cell.
            // Its untouched gaps must not consume the dense corner-grid budget.
            final long cornerColumns = (long) cornerWidth * cornerHeight;
            if (cornerColumns > 1_048_576) return null;
            final long positionCount = cornerColumns * levels;
            if (positionCount > 1_048_576 || positionCount * rootCount > 4_194_304) return null;
            final int positions = (int) positionCount;
            final CornerGrid corners = CornerGrid.sparse(xs, zs, yStart, levels);
            GlslGenerator26.Kernel upper = gridUpperKernel;
            if (upper == null) {
                upper = GlslGenerator26.generateGridUpperScan(interpolations, graph.root());
                gridUpperKernel = upper;
            }
            final int[] params = new int[16 + grid.width + grid.height];
            params[0] = grid.minX;
            params[1] = grid.minZ;
            params[2] = grid.shaderWidth();
            params[3] = grid.stride;
            params[4] = yStart;
            params[5] = minY;
            params[6] = maxY;
            params[7] = 8;
            params[8] = levels;
            params[9] = rootCount;
            params[10] = grid.columns();
            params[11] = xs.coordinates[0];
            params[12] = zs.coordinates[0];
            params[13] = cornerWidth;
            params[14] = cornerHeight;
            params[15] = cell;
            System.arraycopy(xs.lowerIndices, 0, params, 16, grid.width);
            System.arraycopy(zs.lowerIndices, 0, params, 16 + grid.width, grid.height);
            final long start = System.nanoTime();
            final int[] words = gpu.dispatchHeightGrid(kernel.glsl(), upper.glsl(), corners.input(),
                    positions, positions * rootCount, kernel.layerBytes(), params, isCanceled);
            lastGpuNanos = System.nanoTime() - start;
            lastCornerInputBytes += (long) corners.input().length * Double.BYTES;
            lastCornerPositions = positions;
            lastBands = 1;
            lastOffGrid = true;
            decodeHeights(words, minY, null, uncertain);
            return words;
        } catch (CancellationException e) {
            throw e;
        } catch (Throwable t) {
            if (!gpu.isAvailable()) throw t;
            offGridFailed = true;
            WorldPreview.LOGGER.warn("[GPU] export cell interpolation unavailable, using CPU: {}", t.toString());
            return null;
        }
    }

    record CornerAxis(int[] coordinates, int[] lowerIndices) {
    }

    /** Sorted cell boundaries and each requested sample's lower-corner index. */
    static CornerAxis cornerAxis(int origin, int count, int stride, int cell) {
        final int[] coordinates = new int[Math.multiplyExact(count, 2)];
        final int[] indices = new int[count];
        int size = 0;
        int previousLower = 0;
        for (int i = 0; i < count; i++) {
            final int lower = Math.floorDiv(origin + i * stride, cell) * cell;
            if (i > 0 && lower == previousLower) {
                indices[i] = indices[i - 1];
            } else if (size > 0 && coordinates[size - 1] == lower) {
                indices[i] = size - 1;
                coordinates[size++] = lower + cell;
            } else {
                indices[i] = size;
                coordinates[size++] = lower;
                coordinates[size++] = lower + cell;
            }
            previousLower = lower;
        }
        return new CornerAxis(java.util.Arrays.copyOf(coordinates, size), indices);
    }

    private void decodeHeights(int[] words, int minY, int[] mapping, int[] uncertain) {
        if (uncertain == null) return; // Test/injected kernels retain the raw-height protocol.
        for (int i = 0; i < words.length; i++) {
            final int word = words[i];
            final int column = mapping == null ? i : mapping[i];
            final int watermark = word >>> 16;
            if (watermark != 0) uncertain[column] = Math.max(uncertain[column], minY + watermark - 1);
            final int hit = word & 0xffff;
            words[i] = hit == 0 ? Integer.MIN_VALUE : minY + hit;
        }
    }

    /** Recheck only uncertain heights, preserving vanilla's original volume axes. */
    private int[] correctHeights(int[] heights, Grid grid, int minY, int maxY,
                                 int[] uncertain, boolean offGrid, BooleanSupplier isCanceled) {
        if (heights == null || isCanceled.getAsBoolean()) return null;
        if (uncertain == null) return heights;
        final long start = System.nanoTime();
        RecheckState recheck = null;
        DensitySampler.Bound bound = null;
        try {
            // On a cell-aligned grid a single column uses the same copy plan on X/Z.
            // Off-grid exports need their original tile because a one-point axis or
            // truncated slab may choose different interpolation arithmetic.
            for (int zIndex = 0; zIndex < grid.height;) {
                final int z = grid.minZ + zIndex * grid.stride;
                final int sizeZ = offGrid ? exportTileSize(z, grid.height - zIndex, grid.stride) : 1;
                for (int xIndex = 0; xIndex < grid.width;) {
                    if (failed || isCanceled.getAsBoolean()) return null;
                    final int x = grid.minX + xIndex * grid.stride;
                    final int sizeX = offGrid ? exportTileSize(x, grid.width - xIndex, grid.stride) : 1;
                    int highest = Integer.MIN_VALUE;
                    int remaining = 0;
                    for (int ix = 0; ix < sizeX; ix++) {
                        for (int iz = 0; iz < sizeZ; iz++) {
                            int i = grid.column(xIndex + ix, zIndex + iz);
                            if (uncertain[i] == Integer.MIN_VALUE) continue;
                            if (heights[i] != Integer.MIN_VALUE && uncertain[i] < heights[i] - 1) {
                                uncertain[i] = Integer.MIN_VALUE;
                                continue;
                            }
                            highest = Math.max(highest, uncertain[i]);
                            heights[i] = Integer.MIN_VALUE;
                            remaining++;
                        }
                    }
                    if (remaining > 0) {
                        if (bound == null) {
                            recheck = exactDensity.get();
                            bound = recheck.bound();
                        }
                        lastRecheckedColumns += remaining;
                        final int firstSlabTop = maxY - ((maxY - highest) / 32) * 32;
                        for (int top = firstSlabTop; remaining > 0 && top >= minY; top -= 32) {
                            if (isCanceled.getAsBoolean()) return null;
                            final int bottom = Math.max(minY, top - 31);
                            final DensityVolume volume = new DensityVolume(sizeX, top - bottom + 1, sizeZ,
                                    x, bottom, z, sizeX == 1 ? 1 : grid.stride, 1, sizeZ == 1 ? 1 : grid.stride);
                            // Bound.sampleVolume(volume) cannot close this outer buffer if sampling throws.
                            try (ScopedDensityBuffer buffer = bound.context().acquireBuffer(volume)) {
                                try {
                                    bound.sampleVolume(buffer, volume);
                                } catch (RuntimeException | Error e) {
                                    // Only a sampling failure can leave partially populated cache cells.
                                    try {
                                        bound.context().clearCaches();
                                    } catch (RuntimeException | Error cleanup) {
                                        if (cleanup != e) e.addSuppressed(cleanup);
                                    } finally {
                                        exactDensity.remove();
                                    }
                                    throw e;
                                }
                                for (int ix = 0; ix < sizeX; ix++) {
                                    if (isCanceled.getAsBoolean()) return null;
                                    for (int iz = 0; iz < sizeZ; iz++) {
                                        int i = grid.column(xIndex + ix, zIndex + iz);
                                        for (int y = Math.min(top, uncertain[i]); y >= bottom; y--) {
                                            if (buffer.get(volume.indexUnchecked(ix, y - bottom, iz)) > 0.0F) {
                                                heights[i] = y + 1;
                                                uncertain[i] = Integer.MIN_VALUE;
                                                remaining--;
                                                break;
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    xIndex += sizeX;
                }
                zIndex += sizeZ;
            }
            lastRecheckNanos += System.nanoTime() - start;
            return isCanceled.getAsBoolean() ? null : heights;
        } finally {
            // Only idle scratch is dropped. Checked-out vanilla cache buffers stay live.
            // This bounds added idle retention between scans, not peak memory in one scan.
            if (recheck != null) recheck.pool().clear();
        }
    }

    private static int exportTileSize(int origin, int count, int stride) {
        final int region = NoiseHeightSampler26.REGION_BLOCKS;
        return Math.min(count, (region - 1 - Math.floorMod(origin, region)) / stride + 1);
    }

    private int[] dispatchHeights(GlslGenerator26.Kernel upper, CornerGrid corners,
                                   int[] params, BooleanSupplier isCanceled) {
        final GlslGenerator26.ColumnKernel cached = columnKernel;
        if (cached != null && corners.positions() >= MIN_CACHED_POSITIONS && corners.levels() >= 8) {
            try {
                final int[] heights = gpu.dispatchHeightGridColumnCached(cached.columnGlsl(), cached.cornerGlsl(),
                        upper.glsl(), corners.input(), corners.positions() * rootCount, cached.valuesPerColumn(),
                        cached.layerBytes(), params, isCanceled);
                lastCornerInputBytes += (long) corners.input().length * Double.BYTES;
                lastCachedBands++;
                return heights;
            } catch (CancellationException e) {
                throw e;
            } catch (Throwable t) {
                if (!gpu.isAvailable()) throw t;
                columnKernel = null;
                WorldPreview.LOGGER.warn("[GPU] column cache failed, using independent corners: {}", t.toString());
            }
        }
        final int[] heights = gpu.dispatchHeightGrid(kernel.glsl(), upper.glsl(), corners.input(), corners.positions(),
                corners.positions() * rootCount, kernel.layerBytes(), params, isCanceled);
        lastCornerInputBytes += (long) corners.input().length * Double.BYTES;
        return heights;
    }

    boolean hasColumnCache() {
        return columnKernel != null;
    }

    boolean hasStreamingScan() {
        return streamingKernel != null;
    }

    /** True when the nonlinear graph above interpolation runs on the GPU. */
    boolean usesGpuUpperGraph() {
        return this.upperKernel != null;
    }

    @Override
    public void close() {
        failed = true;
        synchronized (this) {
            if (climateSampler != null) {
                climateSampler.close();
                climateSampler = null;
            }
            climateSamplerTried = true;
        }
        try {
            gpu.close();
        } catch (Throwable t) {
            WorldPreview.LOGGER.warn("[GPU] close failed: {}", t.toString());
        }
    }

    static List<DensityGraph26.Node> outermostInterpolations(DensityGraph26 graph) {
        final List<DensityGraph26.Node> all = new ArrayList<>();
        for (DensityGraph26.Node node : graph.nodes()) {
            if (node.kind == DensityGraph26.Kind.INTERPOLATED) {
                all.add(node);
            }
        }
        final List<DensityGraph26.Node> outermost = new ArrayList<>();
        for (DensityGraph26.Node candidate : all) {
            boolean nested = false;
            for (DensityGraph26.Node other : all) {
                if (other != candidate
                        && contains(other.in.get(0), candidate,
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

    private static boolean contains(DensityGraph26.Node root, DensityGraph26.Node target,
                                    Set<DensityGraph26.Node> seen) {
        if (root == target) {
            return true;
        }
        if (!seen.add(root)) {
            return false;
        }
        for (DensityGraph26.Node child : root.in) {
            if (contains(child, target, seen)) {
                return true;
            }
        }
        if (root.kind == DensityGraph26.Kind.SPLINE) {
            return containsSpline(root.spline, target, seen);
        }
        return false;
    }

    private static boolean containsSpline(DensityGraph26.SplineTree tree,
                                          DensityGraph26.Node target,
                                          Set<DensityGraph26.Node> seen) {
        if (tree instanceof DensityGraph26.SplineMultipoint multipoint) {
            if (contains(multipoint.coordinate(), target, seen)) {
                return true;
            }
            for (DensityGraph26.SplineTree value : multipoint.values()) {
                if (containsSpline(value, target, seen)) {
                    return true;
                }
            }
        }
        return false;
    }
}
