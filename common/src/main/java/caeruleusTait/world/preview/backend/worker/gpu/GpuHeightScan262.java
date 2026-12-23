// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker.gpu;

import caeruleusTait.world.preview.WorldPreview;
import caeruleusTait.world.preview.backend.worker.SampleUtils;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/**
 * GPU-accelerated exact height scan for 26.2.
 *
 * <p>26.2 evaluates the final density per block through {@code NoiseChunk}'s
 * cell caches, but the value is still {@code Mth.lerp3} over the eight corners
 * of every {@code interpolated} node. The scanner therefore evaluates the
 * interpolation fillers at lattice points once per cell boundary, replays the
 * Y ramp per block, evaluates the graph above the interpolation and writes the
 * top solid height per column. Flat caches are evaluated once per column at
 * y=0, exactly like vanilla's quart-lattice fill.</p>
 *
 * <p>Large units scan one column per invocation; small units split a column's
 * cells across 4 or 8 lanes. Any unsupported node, missing device, shader
 * failure or device loss returns {@code null} so the caller keeps the original
 * {@code NoiseChunk} path. The "GPU acceleration" setting and
 * {@code -Dworldpreview.gpuHeightScan} are resolved by {@link GpuPolicy}; every
 * pass checks it when it starts. {@code -Dworldpreview.gpuStreamingScan=false}
 * keeps the CPU scan.</p>
 */
public final class GpuHeightScan262 implements AutoCloseable {
    private static final boolean STREAMING = Boolean.parseBoolean(
            System.getProperty("worldpreview.gpuStreamingScan", "true"));
    /** Y band size in noise cells; 0 disables the banded scan. */
    private static final int BAND_CELLS = Math.max(0, Math.min(64,
            Integer.getInteger("worldpreview.gpuHeightBandCells", 12)));
    private static final int MIN_BANDED_COLUMNS = 2048;
    private static final int MAX_LANE_STREAMING_COLUMNS = 1024;
    private static final int LANE8_COLUMNS = 256;
    private static final BooleanSupplier NEVER_CANCELED = () -> false;

    private final VulkanGpu gpu;
    private final DensityGraph262 graph;
    private final List<DensityGraph262.Node> interpolations;
    private final GlslGenerator262.Kernel streamingKernel;
    private volatile GlslGenerator262.Kernel streamingLaneKernel8;
    private volatile GlslGenerator262.Kernel streamingLaneKernel4;
    /** Column-cache/corner and upper-graph kernels for the banded scan. */
    private final GlslGenerator262.ColumnKernel bandKernel;
    private volatile GlslGenerator262.Kernel bandUpperKernel;
    private volatile boolean bandFailed;
    private volatile boolean failed;
    private volatile boolean gridFailed;
    private volatile GlslGenerator262.Kernel cornerGridKernel;
    private volatile GlslGenerator262.Kernel cornerReductionKernel;
    private volatile int cornerRootCount;
    private net.minecraft.world.level.levelgen.DensityFunction surfaceFunction;
    private net.minecraft.world.level.levelgen.NoiseSettings noiseSettings;
    private volatile GpuSurfaceSampler262 surfaceSampler;
    private boolean surfaceSamplerTried;

    /** Diagnostics for the most recent scan on this scanner. */
    volatile long lastGpuNanos;
    volatile int lastStreamingLanes;
    volatile int lastBands;
    volatile int lastBandColumns;
    volatile int lastCorrectedColumns;

    GpuHeightScan262(VulkanGpu gpu, DensityGraph262 graph,
                     List<DensityGraph262.Node> interpolations,
                     GlslGenerator262.Kernel streamingKernel,
                     GlslGenerator262.Kernel streamingLaneKernel8,
                     GlslGenerator262.Kernel streamingLaneKernel4,
                     GlslGenerator262.ColumnKernel bandKernel,
                     GlslGenerator262.Kernel bandUpperKernel) {
        this.gpu = gpu;
        this.graph = graph;
        this.interpolations = interpolations;
        this.streamingKernel = streamingKernel;
        this.streamingLaneKernel8 = streamingLaneKernel8;
        this.streamingLaneKernel4 = streamingLaneKernel4;
        this.bandKernel = bandKernel;
        this.bandUpperKernel = bandUpperKernel;
    }

    /** Whether creation ran, independently of a later policy change or unsupported result. */
    public record Creation(boolean attempted, GpuHeightScan262 scanner) {
    }

    public static GpuHeightScan262 create(SampleUtils sampleUtils) {
        return tryCreate(sampleUtils).scanner();
    }

    public static Creation tryCreate(SampleUtils sampleUtils) {
        if (sampleUtils == null) {
            return new Creation(false, null);
        }
        return tryCreate(() -> create(sampleUtils.randomState(), sampleUtils.noiseGeneratorSettings()));
    }

    /** Device-free seam for the final policy gate; a skipped factory must remain retryable. */
    static Creation tryCreate(java.util.function.Supplier<GpuHeightScan262> factory) {
        if (!GpuPolicy.enabled() || Thread.currentThread().isInterrupted()) {
            return new Creation(false, null);
        }
        try {
            final GpuHeightScan262 scanner = factory.get();
            return new Creation(scanner != null || !Thread.currentThread().isInterrupted(), scanner);
        } catch (CancellationException canceled) {
            // Includes a busy device: this request did not establish an unsupported graph.
            return new Creation(false, null);
        }
    }

    static GpuHeightScan262 create(RandomState randomState, NoiseGeneratorSettings settings) {
        return create(randomState, settings, STREAMING);
    }

    /** Test entry point: the caller decides whether a device is used. */
    static GpuHeightScan262 create(RandomState randomState, NoiseGeneratorSettings settings,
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
            final DensityGraph262 graph = DensityGraph262.build(
                    randomState.router().finalDensity(), settings.noiseSettings());
            if (!graph.gpuRenderable()) {
                WorldPreview.LOGGER.info(
                        "[GPU] height scan disabled: unsupported density graph (blended noise or cell layout)");
                gpu.close();
                return null;
            }
            final List<DensityGraph262.Node> outermost = outermostInterpolations(graph);
            if (outermost.isEmpty()) {
                WorldPreview.LOGGER.info("[GPU] height scan disabled: no interpolation nodes");
                gpu.close();
                return null;
            }
            final int cellXz = outermost.get(0).cellXz;
            final int cellY = outermost.get(0).cellY;
            for (DensityGraph262.Node node : outermost) {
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
            GlslGenerator262.Kernel streamingKernel = null;
            GlslGenerator262.Kernel lane8 = null;
            GlslGenerator262.Kernel lane4 = null;
            if (streaming) {
                try {
                    streamingKernel = GlslGenerator262.generateStreamingScan(outermost, graph.root());
                    lane8 = GlslGenerator262.generateStreamingLaneScan(outermost, graph.root(), 8);
                    lane4 = GlslGenerator262.generateStreamingLaneScan(outermost, graph.root(), 4);
                } catch (RuntimeException e) {
                    WorldPreview.LOGGER.info("[GPU] streaming scan unavailable: {}", e.toString());
                    streamingKernel = null;
                    lane8 = null;
                    lane4 = null;
                }
            }
            if (streamingKernel == null) {
                WorldPreview.LOGGER.info(
                        "[GPU] streaming scan unavailable; trying the banded scan");
            }
            GlslGenerator262.ColumnKernel bandKernel = null;
            GlslGenerator262.Kernel bandUpper = null;
            int bandFlatCount = 0;
            if (BAND_CELLS > 0) {
                try {
                    final List<DensityGraph262.Node> flats =
                            GlslGenerator262.flatRoots(graph.root());
                    final List<DensityGraph262.Node> fillers = new ArrayList<>(outermost.size());
                    for (DensityGraph262.Node interpolation : outermost) {
                        fillers.add(interpolation.in.get(0));
                    }
                    bandKernel = GlslGenerator262.generateColumnCache(fillers, flats);
                    bandUpper = GlslGenerator262.generateUpperScan(outermost, graph.root(), flats,
                            bandKernel.flatBase(), bandKernel.valuesPerColumn());
                    bandFlatCount = flats.size();
                } catch (RuntimeException e) {
                    WorldPreview.LOGGER.info("[GPU] banded scan unavailable: {}", e.toString());
                    bandKernel = null;
                    bandUpper = null;
                    bandFlatCount = 0;
                }
            }
            if (streamingKernel == null && bandUpper == null) {
                WorldPreview.LOGGER.info("[GPU] height scan disabled: no usable kernel");
                gpu.close();
                return null;
            }
            WorldPreview.LOGGER.info(
                    "[GPU] height scan ready on {}: roots={}, nodes={}, layers={}, streaming={} (lanes=1/4/8), banded={} (roots={}, flats={}, cells={})",
                    gpu.deviceName(), outermost.size(),
                    streamingKernel == null ? 0 : streamingKernel.nodeCount(),
                    streamingKernel == null ? 0 : streamingKernel.layerCount(),
                    streamingKernel == null ? "none" : "gpu",
                    bandUpper == null ? "none" : "gpu",
                    bandKernel == null ? 0 : bandKernel.rootCount(), bandFlatCount, BAND_CELLS);
            final GpuHeightScan262 scanner = new GpuHeightScan262(
                    gpu, graph, outermost, streamingKernel, lane8, lane4,
                    bandKernel, bandUpper);
            scanner.surfaceFunction = randomState.router().preliminarySurfaceLevel();
            scanner.noiseSettings = settings.noiseSettings();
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

    /** Preliminary-surface estimates sharing the height scanner's device and lifetime. */
    public float[] trySurfaceEstimateGrid(int minX, int minZ, int width, int height, int stride,
                                          BooleanSupplier isCanceled) {
        if (failed || !GpuPolicy.enabled() || isCanceled.getAsBoolean() || surfaceFunction == null) return null;
        final GpuSurfaceSampler262 sampler;
        synchronized (this) {
            if (failed) return null;
            if (!surfaceSamplerTried) {
                surfaceSamplerTried = true;
                surfaceSampler = GpuSurfaceSampler262.create(gpu, surfaceFunction, noiseSettings);
            }
            sampler = surfaceSampler;
        }
        return sampler == null ? null : sampler.tryGrid(minX, minZ, width, height, stride, isCanceled);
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
                    final List<DensityGraph262.Node> flats = GlslGenerator262.flatRoots(graph.root());
                    final List<DensityGraph262.Node> roots = new ArrayList<>();
                    for (DensityGraph262.Node node : interpolations) roots.add(node.in.get(0));
                    roots.addAll(flats);
                    cornerRootCount = roots.size();
                    cornerGridKernel = GlslGenerator262.generateCornerGrid(roots);
                    cornerReductionKernel = GlslGenerator262.generateCornerReduction(
                            interpolations, graph.root(), flats);
                }
            }
            final int values = Math.multiplyExact(positions, cornerRootCount);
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
            final int[] params = new int[12 + width + height];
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
            System.arraycopy(xs.lowerIndices, 0, params, 12, width);
            System.arraycopy(zs.lowerIndices, 0, params, 12 + width, height);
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

    /**
     * Package-private hook for the banding tests: {@code bandCells == 0}
     * requests the normal streaming scan, a positive value prefers the banded
     * scan for wide-enough lattices.
     */
    int[] tryTopSolidHeightsWithBands(int minBlockX, int minBlockZ, int ptsPerAxis,
                                      int stride, int minY, int maxY, int bandCells) {
        return tryHeights(minBlockX, minBlockZ, ptsPerAxis, ptsPerAxis, stride,
                minY, maxY, false, Math.max(0, Math.min(64, bandCells)), NEVER_CANCELED, true);
    }

    /** Row-major rectangular equivalent of {@link #tryTopSolidHeightsWithBands}. */
    int[] tryTopSolidHeightGridWithBands(int minBlockX, int minBlockZ, int width, int height,
                                         int stride, int minY, int maxY, int bandCells) {
        return tryHeights(minBlockX, minBlockZ, width, height, stride,
                minY, maxY, true, Math.max(0, Math.min(64, bandCells)), NEVER_CANCELED, true);
    }

    private int[] tryHeights(int minBlockX, int minBlockZ, int width, int height,
                             int stride, int minY, int maxY, boolean rowMajor,
                             BooleanSupplier isCanceled) {
        return tryHeights(minBlockX, minBlockZ, width, height, stride, minY, maxY,
                rowMajor, BAND_CELLS, isCanceled, false);
    }

    private int[] tryHeights(int minBlockX, int minBlockZ, int width, int height,
                             int stride, int minY, int maxY, boolean rowMajor,
                             int bandCells, BooleanSupplier isCanceled, boolean forceBands) {
        if (failed || !GpuPolicy.enabled() || isCanceled.getAsBoolean()) {
            return null;
        }
        try {
            lastGpuNanos = 0;
            lastStreamingLanes = 0;
            lastBands = 0;
            lastBandColumns = 0;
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
            if (columns <= MAX_LANE_STREAMING_COLUMNS && !forceBands) {
                final int laneCount = columns <= LANE8_COLUMNS ? 8 : 4;
                final GlslGenerator262.Kernel lanesKernel = laneCount == 8
                        ? streamingLaneKernel8 : streamingLaneKernel4;
                if (lanesKernel != null) {
                    try {
                        final long start = System.nanoTime();
                        final int[] heights = gpu.dispatchStreamingLanes(lanesKernel.glsl(),
                                params, columns, laneCount, lanesKernel.layerBytes(), isCanceled);
                        lastGpuNanos = System.nanoTime() - start;
                        lastStreamingLanes = laneCount;
                        return correctHeights(heights, minBlockX, minBlockZ, width, stride,
                                minY, maxY, rowMajor, isCanceled);
                    } catch (CancellationException e) {
                        throw e;
                    } catch (Throwable t) {
                        if (!gpu.isAvailable()) throw t;
                        if (laneCount == 8) {
                            streamingLaneKernel8 = null;
                        } else {
                            streamingLaneKernel4 = null;
                        }
                        WorldPreview.LOGGER.warn(
                                "[GPU] lane scan failed, falling back to CPU: {}", t.toString());
                    }
                }
            }
            final boolean bandAvailable = bandKernel != null && bandUpperKernel != null;
            if (bandAvailable && bandCells > 0
                    && (streamingKernel == null
                    || (forceBands && columns >= MIN_BANDED_COLUMNS))) {
                final int[] banded = tryBanded(minBlockX, minBlockZ, width, height, stride,
                        minY, maxY, rowMajor, bandCells, isCanceled);
                if (banded != null) {
                    return banded;
                }
                if (failed || isCanceled.getAsBoolean()) {
                    return null;
                }
                if (streamingKernel == null) {
                    // No other GPU kernel can cover this call; permanent
                    // failure disables the scanner exactly like a streaming
                    // failure does, a size rejection only skips this call.
                    if (bandFailed) {
                        failed = true;
                    }
                    return null;
                }
            }
            try {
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

    /**
     * Banded scan: one corner pass and one fused upper-graph pass per Y band,
     * both over the still-unresolved columns only. The kernel writes the same
     * packed height/uncertainty word as the streaming scan; resolved columns
     * leave the active list, so later bands shrink.
     */
    private int[] tryBanded(int minBlockX, int minBlockZ, int width, int height,
                            int stride, int minY, int maxY, boolean rowMajor,
                            int bandCells, BooleanSupplier isCanceled) {
        final GlslGenerator262.ColumnKernel kernel = bandKernel;
        if (kernel == null || bandUpperKernel == null) {
            return null;
        }
        final int columns = Math.multiplyExact(width, height);
        final int rootCount = kernel.rootCount();
        if (rootCount <= 0) {
            return null;
        }
        // Reject lattices whose worst-case (all columns, all levels) corner
        // buffer exceeds the same budget the export path uses.
        final int worstLevels = Math.floorDiv(maxY + 7, 8) - Math.floorDiv(minY, 8) + 1;
        final long worstPositions = (long) columns * worstLevels;
        if (worstPositions > 1_048_576L
                || worstPositions * rootCount > 4_194_304L
                || worstPositions * rootCount + (long) columns * kernel.valuesPerColumn()
                > 8_388_608L) {
            return null;
        }
        final int[] heights = new int[columns];
        final int[] uncertain = new int[columns];
        java.util.Arrays.fill(heights, Integer.MIN_VALUE);
        java.util.Arrays.fill(uncertain, Integer.MIN_VALUE);
        final int[] active = new int[columns];
        for (int i = 0; i < columns; i++) {
            active[i] = i;
        }
        int remaining = columns;
        final int bandHeight = Math.max(32, bandCells * 8 / 32 * 32);
        int bands = 0;
        for (int top = maxY; top >= minY && remaining > 0; ) {
            if (failed || isCanceled.getAsBoolean()) {
                return null;
            }
            final int bottom = remaining < MIN_BANDED_COLUMNS ? minY
                    : Math.max(minY, top - bandHeight + 1);
            final int yStart = Math.floorDiv(bottom, 8) * 8;
            final int levels = Math.floorDiv(top + 7, 8) - Math.floorDiv(yStart, 8) + 1;
            final int positions = remaining * levels;
            final double[] packed = new double[Math.multiplyExact(positions, 3)];
            int p = 0;
            for (int a = 0; a < remaining; a++) {
                final int column = active[a];
                final int x = minBlockX + (rowMajor ? column % width : column / height) * stride;
                final int z = minBlockZ + (rowMajor ? column / width : column % height) * stride;
                for (int level = 0; level < levels; level++) {
                    packed[p++] = x;
                    packed[p++] = yStart + level * 8;
                    packed[p++] = z;
                }
            }
            final int[] params = new int[11 + remaining];
            params[0] = minBlockX;
            params[1] = minBlockZ;
            params[2] = rowMajor ? -width : height;
            params[3] = stride;
            params[4] = yStart;
            params[5] = bottom;
            params[6] = top;
            params[7] = 8;
            params[8] = levels;
            params[9] = rootCount;
            params[10] = remaining;
            System.arraycopy(active, 0, params, 11, remaining);
            final GlslGenerator262.Kernel upper = bandUpperKernel;
            if (upper == null) {
                return null;
            }
            final long start = System.nanoTime();
            final int[] words;
            try {
                if (kernel.valuesPerColumn() > 0) {
                    final double[] input = new double[3 + packed.length];
                    input[0] = levels;
                    input[1] = positions;
                    input[2] = remaining;
                    System.arraycopy(packed, 0, input, 3, packed.length);
                    words = gpu.dispatchHeightScanColumnCached(kernel.columnGlsl(),
                            kernel.cornerGlsl(), upper.glsl(), input,
                            Math.multiplyExact(positions, rootCount),
                            kernel.valuesPerColumn(), kernel.layerBytes(), params, isCanceled);
                } else {
                    words = gpu.dispatchHeightGrid(kernel.cornerGlsl(), upper.glsl(), packed,
                            positions, Math.multiplyExact(positions, rootCount),
                            kernel.layerBytes(), params, isCanceled);
                }
            } catch (CancellationException e) {
                throw e;
            } catch (Throwable t) {
                if (!gpu.isAvailable()) {
                    throw t;
                }
                bandUpperKernel = null;
                bandFailed = true;
                WorldPreview.LOGGER.warn(
                        "[GPU] banded scan failed, using streaming scan: {}", t.toString());
                return null;
            }
            lastGpuNanos += System.nanoTime() - start;
            lastBands = ++bands;
            lastBandColumns += remaining;
            int unresolved = 0;
            for (int a = 0; a < remaining; a++) {
                final int column = active[a];
                final int word = words[a];
                final int hitOffset = word & 0xffff;
                final int riskOffset = word >>> 16;
                if (riskOffset != 0) {
                    final int watermark = bottom + riskOffset - 1;
                    if (watermark > uncertain[column]) {
                        uncertain[column] = watermark;
                    }
                }
                if (hitOffset != 0) {
                    heights[column] = bottom + hitOffset - 1;
                } else {
                    active[unresolved++] = column;
                }
            }
            remaining = unresolved;
            top = bottom - 1;
        }
        return correctBandedHeights(heights, minBlockX, minBlockZ, width, stride,
                minY, maxY, rowMajor, uncertain, isCanceled);
    }

    /**
     * Only columns whose uncertainty watermark reaches their GPU hit (or that
     * never hit) touch the CPU evaluator; the search starts at the highest
     * uncertain Y seen in any band.
     */
    private int[] correctBandedHeights(int[] heights, int minX, int minZ, int width, int stride,
                                       int minY, int maxY, boolean rowMajor,
                                       int[] uncertain, BooleanSupplier isCanceled) {
        for (int i = 0; i < heights.length; i++) {
            final int top = uncertain[i];
            if (top == Integer.MIN_VALUE
                    || (heights[i] != Integer.MIN_VALUE && top < heights[i] - 1)) {
                continue;
            }
            if (isCanceled.getAsBoolean()) {
                return null;
            }
            final int x = minX + (rowMajor ? i % width : i / width) * stride;
            final int z = minZ + (rowMajor ? i / width : i % width) * stride;
            final ColumnEvaluator evaluator = new ColumnEvaluator(graph.root(), interpolations, x, z);
            int exact = Integer.MIN_VALUE;
            for (int y = Math.min(maxY, top); y >= minY; y--) {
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
            final ColumnEvaluator evaluator = new ColumnEvaluator(graph.root(), interpolations, x, z);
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
        private final DensityGraph262.Node upper;
        private final List<DensityGraph262.Node> interpolations;
        private final List<DensityGraph262.Node> values = new ArrayList<>();
        private final double[][] corners;
        private final DensityGraph262.Evaluator fillerEvaluator = new DensityGraph262.Evaluator();
        private final DensityGraph262.Evaluator upperEvaluator = new DensityGraph262.Evaluator();
        private int cellBase = Integer.MIN_VALUE;

        ColumnEvaluator(DensityGraph262.Node root, List<DensityGraph262.Node> interpolations,
                        int x, int z) {
            this.x = x;
            this.z = z;
            this.interpolations = interpolations;
            this.corners = new double[interpolations.size()][8];
            final Map<DensityGraph262.Node, DensityGraph262.Node> replacements = new IdentityHashMap<>();
            for (DensityGraph262.Node interpolation : interpolations) {
                final DensityGraph262.Node value = constant(0.0);
                replacements.put(interpolation, value);
                values.add(value);
            }
            for (DensityGraph262.Node flat : GlslGenerator262.flatRoots(root)) {
                replacements.put(flat, constant(DensityGraph262.evalNode(flat, x, 0, z)));
            }
            this.upper = copy(root, replacements);
        }

        double density(int y) {
            final int base = y & ~7;
            if (base != cellBase) {
                final int x0 = x & ~3;
                final int z0 = z & ~3;
                for (int i = 0; i < interpolations.size(); i++) {
                    final DensityGraph262.Node input = interpolations.get(i).in.get(0);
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

        private static DensityGraph262.Node constant(double value) {
            final DensityGraph262.Node node = new DensityGraph262.Node();
            node.kind = DensityGraph262.Kind.CONSTANT;
            node.numbers = new double[]{value};
            return node;
        }

        private static DensityGraph262.Node copy(DensityGraph262.Node source,
                Map<DensityGraph262.Node, DensityGraph262.Node> copies) {
            final DensityGraph262.Node known = copies.get(source);
            if (known != null) return known;
            final DensityGraph262.Node node = new DensityGraph262.Node();
            copies.put(source, node);
            node.kind = source.kind;
            node.mode = source.mode;
            node.numbers = source.numbers;
            node.noise = source.noise;
            node.d0 = source.d0;
            node.d1 = source.d1;
            node.shifted = source.shifted;
            node.cellXz = source.cellXz;
            node.cellY = source.cellY;
            node.blended = source.blended;
            for (DensityGraph262.Node child : source.in) node.in.add(copy(child, copies));
            node.spline = copySpline(source.spline, copies);
            return node;
        }

        private static DensityGraph262.SplineTree copySpline(DensityGraph262.SplineTree source,
                Map<DensityGraph262.Node, DensityGraph262.Node> copies) {
            if (!(source instanceof DensityGraph262.SplineMultipoint multi)) return source;
            final DensityGraph262.SplineTree[] values = new DensityGraph262.SplineTree[multi.values().length];
            for (int i = 0; i < values.length; i++) values[i] = copySpline(multi.values()[i], copies);
            return new DensityGraph262.SplineMultipoint(copy(multi.coordinate(), copies),
                    multi.locations(), multi.derivatives(), values);
        }
    }

    boolean hasStreamingScan() {
        return streamingKernel != null;
    }

    /** True when the banded two-pass scan was built for this graph. */
    boolean hasBandedScan() {
        return bandKernel != null && bandUpperKernel != null;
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

    static List<DensityGraph262.Node> outermostInterpolations(DensityGraph262 graph) {
        final List<DensityGraph262.Node> all = new ArrayList<>();
        for (DensityGraph262.Node node : graph.nodes()) {
            if (node.kind == DensityGraph262.Kind.INTERPOLATED) {
                all.add(node);
            }
        }
        final List<DensityGraph262.Node> outermost = new ArrayList<>();
        for (DensityGraph262.Node candidate : all) {
            boolean nested = false;
            for (DensityGraph262.Node other : all) {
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

    private static boolean contains(DensityGraph262.Node root, DensityGraph262.Node target,
                                    Set<DensityGraph262.Node> seen) {
        if (root == target) {
            return true;
        }
        if (!seen.add(root)) {
            return false;
        }
        for (DensityGraph262.Node child : root.in) {
            if (contains(child, target, seen)) {
                return true;
            }
        }
        if (root.kind == DensityGraph262.Kind.SPLINE) {
            return containsSpline(root.spline, target, seen);
        }
        return false;
    }

    private static boolean containsSpline(DensityGraph262.SplineTree tree,
                                          DensityGraph262.Node target,
                                          Set<DensityGraph262.Node> seen) {
        if (tree instanceof DensityGraph262.SplineMultipoint multipoint) {
            if (contains(multipoint.coordinate(), target, seen)) {
                return true;
            }
            for (DensityGraph262.SplineTree value : multipoint.values()) {
                if (containsSpline(value, target, seen)) {
                    return true;
                }
            }
        }
        return false;
    }
}
