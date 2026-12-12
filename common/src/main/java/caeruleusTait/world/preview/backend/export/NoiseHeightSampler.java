// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.export;

import caeruleusTait.world.preview.backend.stubs.EmptyAquifer;
import caeruleusTait.world.preview.backend.worker.gpu.GpuHeightScan262;
import caeruleusTait.world.preview.mixin.NoiseBasedChunkGeneratorAccessor;
import caeruleusTait.world.preview.mixin.NoiseChunkAccessor;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;

import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/**
 * Real surface heights for terrain export, computed straight from the
 * worldgen noise tree.
 * <p>
 * Export used to read heights only from the live preview storage, which covers
 * the viewport and its preload margin -- 2048x2048 blocks at most. Any export
 * radius beyond that left three quarters of the map on the biome-based
 * estimate ({@code TerrainClassifier.categoryHeight}), a nine-step constant
 * per category, so the contours drawn on it traced biome borders rather than
 * terrain, and the boundary between the two sources showed up as a hard
 * rectangular seam.
 * <p>
 * This sampler removes the dependency on what the viewport happened to sample:
 * every column in the export is evaluated the same way the preview's own
 * heightmap layer evaluates it (OCEAN_FLOOR_WG over the noise chunk cell grid).
 * <p>
 * One instance is shared by all export worker threads, so every mutable piece
 * of state lives in a {@link ThreadLocal}: a NoiseChunk cannot be used from
 * two threads and is expensive enough that per-call construction would
 * dominate.
 */
public final class NoiseHeightSampler implements TerrainMapExporter.BatchHeightProbe {

    /**
     * Chunks per NoiseChunk.
     * <p>
     * A NoiseChunk's setup cost (interpolator arrays, router wrapping, aquifer
     * stub) is fixed per instance, so a larger span amortises it over more
     * columns: 4 chunks meant one construction per 64x64 blocks, i.e. 16k
     * constructions for a full-radius export. 8 halves that at the cost of a
     * four-times-larger interpolator grid, which stays well inside a few MB per
     * worker thread.
     */
    private static final int CHUNK_SPAN = 8;

    // Legacy band-geometry constants, retained only for the package helpers.
    private static final int SURFACE_MARGIN = 32;
    private static final int SURFACE_MARGIN_BOTTOM = 64;

    /**
     * Whether to take {@code NoiseChunk}'s cell-wide interpolation cache out of
     * the sampling path.
     * <p>
     * It is worth roughly 1.6-1.9x at the default four blocks per pixel, but it
     * relies on three members of {@code NoiseChunk} being reachable and on the
     * final density being a single interpolated node. Flip this to false if an
     * export ever comes out wrong on an unfamiliar preset: everything else
     * stays, only the cache is used again.
     */
    private static final boolean BYPASS_CELL_CACHE = true;

    /** Value written for a column that never hit an opaque block within the scanned range. */
    private static final int UNSAMPLED = Integer.MIN_VALUE;

    private final NoiseGeneratorSettings generatorSettings;
    /**
     * Same settings with ore veins and aquifers switched off.
     * <p>
     * A NoiseChunk builds its block-state rule from these two flags: ore veins
     * add three density functions to every sampled layer, and aquifers add a
     * full fluid-picking aquifer to the constructor. Neither can affect whether
     * a block is opaque, which is all a heightmap needs, so both are dead work
     * here. Switching them off at the source means the chunk never builds the
     * machinery in the first place.
     */
    private final NoiseGeneratorSettings samplingSettings;
    private final NoiseSettings noiseSettings;
    private final RandomState randomState;
    private final ChunkGenerator chunkGenerator;
    private final int scanMinY;
    private final int scanMaxY;
    private final Predicate<BlockState> opaque = Heightmap.Types.OCEAN_FLOOR_WG.isOpaque();
    private final java.util.function.Supplier<GpuHeightScan262> gpuScanner;

    private final ThreadLocal<Scratch> scratch = ThreadLocal.withInitial(Scratch::new);

    /**
     * @param generatorSettings the dimension's noise settings (default block + cell size)
     * @param randomState        random state for the exported seed
     * @param chunkGenerator     the dimension's noise generator, for the fluid picker
     * @param scanMinY           lowest block Y to scan (inclusive)
     * @param scanMaxY           highest block Y to scan (inclusive)
     */
    public NoiseHeightSampler(NoiseGeneratorSettings generatorSettings,
                              RandomState randomState,
                              ChunkGenerator chunkGenerator,
                              int scanMinY,
                              int scanMaxY) {
        this(generatorSettings, randomState, chunkGenerator, scanMinY, scanMaxY, () -> null);
    }

    /** The supplied scanner is owned by the preview context, which also closes it. */
    public NoiseHeightSampler(NoiseGeneratorSettings generatorSettings,
                              RandomState randomState,
                              ChunkGenerator chunkGenerator,
                              int scanMinY,
                              int scanMaxY,
                              java.util.function.Supplier<GpuHeightScan262> gpuScanner) {
        this.gpuScanner = gpuScanner;
        this.generatorSettings = generatorSettings;
        this.samplingSettings = samplingOnly(generatorSettings);
        this.noiseSettings = generatorSettings.noiseSettings();
        this.randomState = randomState;
        this.chunkGenerator = chunkGenerator;
        this.scanMinY = scanMinY;
        this.scanMaxY = scanMaxY;
    }

    /**
     * The given settings with ore veins and aquifers disabled, or the same
     * instance when both are already off.
     * <p>
     * Ore veins cost three density functions per sampled layer and aquifers a
     * real {@code Aquifer} in the NoiseChunk constructor. Neither changes
     * whether a block is opaque -- water and air are equally transparent, which
     * is all the heightmap asks -- so both are skipped at the source. The
     * default block and fluid are kept intact; only the two flags change.
     */
    static NoiseGeneratorSettings samplingOnly(NoiseGeneratorSettings settings) {
        if (!settings.oreVeinsEnabled() && !settings.aquifersEnabled()) {
            return settings;
        }
        return new NoiseGeneratorSettings(
                settings.noiseSettings(),
                settings.defaultBlock(),
                settings.defaultFluid(),
                settings.noiseRouter(),
                settings.surfaceRule(),
                settings.spawnTarget(),
                settings.seaLevel(),
                settings.disableMobGeneration(),
                false,  // aquifersEnabled
                false,  // oreVeinsEnabled
                settings.useLegacyRandomSource());
    }

    @Override
    public void fillGrid(int originX, int originZ, int step, int width, int height, int[] out,
                         BooleanSupplier cancelled) throws Exception {
        validateGrid(originX, originZ, step, width, height, out);
        checkCancelled(cancelled);
        if (width == 0 || height == 0) {
            return;
        }
        if (cancelled.getAsBoolean()) {
            throw new java.util.concurrent.CancellationException("Terrain export cancelled");
        }
        if (opaque.test(generatorSettings.defaultBlock())) {
            final GpuHeightScan262 scanner = gpuScanner.get();
            if (scanner != null) {
                final int cellHeight = noiseSettings.getCellHeight();
                final int gridMinY = Math.floorDiv(noiseSettings.minY(), cellHeight) * cellHeight;
                final int gridMaxY = gridMinY
                        + Math.floorDiv(noiseSettings.height(), cellHeight) * cellHeight - 1;
                final int[] heights = scanner.tryTopSolidHeightGrid(originX, originZ,
                        width, height, step, Math.max(scanMinY, gridMinY),
                        Math.min(scanMaxY, gridMaxY), cancelled);
                if (heights != null) {
                    System.arraycopy(heights, 0, out, 0, heights.length);
                    return;
                }
                if (cancelled.getAsBoolean()) {
                    throw new java.util.concurrent.CancellationException("Terrain export cancelled");
                }
            }
        }
        fillGridCpu(originX, originZ, step, width, height, out, cancelled,
                this::createNoiseChunk, chunk -> (NoiseChunkAccessor) chunk);
    }

    /** Only the construction/access boundary is replaceable in headless tests. */
    @FunctionalInterface
    interface NoiseChunkFactory {
        NoiseChunk create(int minBlockX, int minBlockZ, int cellCountXZ);
    }

    /** The production CPU path, including grouping and the exact cell sweep. */
    void fillGridCpu(int originX, int originZ, int step, int width, int height, int[] out,
                     BooleanSupplier cancelled, NoiseChunkFactory chunks,
                     java.util.function.Function<NoiseChunk, NoiseChunkAccessor> accessors) {
        validateGrid(originX, originZ, step, width, height, out);
        checkCancelled(cancelled);
        java.util.Arrays.fill(out, 0, width * height, UNSAMPLED);
        if (width == 0 || height == 0) {
            return;
        }
        final int cellHeight = noiseSettings.getCellHeight();
        final int gridBottomY = Math.floorDiv(noiseSettings.minY(), cellHeight) * cellHeight;
        final int gridTopY = gridBottomY
                + Math.floorDiv(noiseSettings.height(), cellHeight) * cellHeight - 1;
        if (Math.max(scanMinY, gridBottomY) > Math.min(scanMaxY, gridTopY)) {
            return;
        }
        final int maxX = (int) (originX + (long) (width - 1) * step);
        final int maxZ = (int) (originZ + (long) (height - 1) * step);

        // NoiseChunk floors its first cell in world coordinates. Anchor groups
        // on that same cell lattice; keep the requested pixel grid unchanged.
        final int cellWidth = noiseSettings.getCellWidth();
        final int baseX = Math.floorDiv(originX, cellWidth) * cellWidth;
        final int baseZ = Math.floorDiv(originZ, cellWidth) * cellWidth;
        final int groupBlocks = CHUNK_SPAN * 16;
        final int groupsX = (int) (((long) maxX - baseX) / groupBlocks + 1);
        final int groupsZ = (int) (((long) maxZ - baseZ) / groupBlocks + 1);
        final Scratch s = scratch.get();
        for (int gx = 0; gx < groupsX; gx++) {
            for (int gz = 0; gz < groupsZ; gz++) {
                checkCancelled(cancelled);
                final int groupMinX = (int) (baseX + (long) gx * groupBlocks);
                final int groupMinZ = (int) (baseZ + (long) gz * groupBlocks);
                scanGroup(s, groupMinX, groupMinZ, originX, originZ, step, width,
                        maxX, maxZ, out, cancelled, chunks, accessors);
            }
        }
    }

    private static void validateGrid(int originX, int originZ, int step,
                                     int width, int height, int[] out) {
        if (width < 0 || height < 0 || step <= 0) {
            throw new IllegalArgumentException("Grid width/height must be nonnegative and step must be positive");
        }
        final long count = (long) width * height;
        if (out == null || count > out.length) {
            throw new IllegalArgumentException("Output array is too short for the grid");
        }
        if (width == 0 || height == 0) {
            return;
        }
        final long spanX = (long) (width - 1) * step;
        final long spanZ = (long) (height - 1) * step;
        if (spanX > Integer.MAX_VALUE || spanZ > Integer.MAX_VALUE
                || (long) originX + spanX > Integer.MAX_VALUE
                || (long) originZ + spanZ > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Grid coordinate span exceeds the supported integer range");
        }
    }

    private static void checkCancelled(BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean()) {
            throw new java.util.concurrent.CancellationException("Terrain export cancelled");
        }
    }

    /**
     * Single-column queries are not supported: the sampler's whole point is to
     * amortise the Y sweep over a cell, and answering one column would pay that
     * cost per pixel. Returning null keeps the caller on the estimate.
     */
    @Override
    public @org.jetbrains.annotations.Nullable Integer heightAt(int blockX, int blockZ) {
        return null;
    }

    /**
     * Scans one chunk-span group and writes every requested column of it into
     * {@code out}. Columns that find no opaque block keep {@link #UNSAMPLED}.
     */
    private void scanGroup(Scratch s,
                           int groupMinX, int groupMinZ,
                           int originX, int originZ,
                           int step, int width, int maxX, int maxZ, int[] out,
                           BooleanSupplier cancelled, NoiseChunkFactory chunks,
                           java.util.function.Function<NoiseChunk, NoiseChunkAccessor> accessors) {
        final int cellWidth = noiseSettings.getCellWidth();
        final int cellHeight = noiseSettings.getCellHeight();
        final int gridCellStart = Math.floorDiv(noiseSettings.minY(), cellHeight);
        final int gridCellCount = Math.floorDiv(noiseSettings.height(), cellHeight);
        final int effMinY = Math.max(scanMinY, gridCellStart * cellHeight);
        final int effMaxY = Math.min(scanMaxY, (gridCellStart + gridCellCount) * cellHeight - 1);
        if (effMinY > effMaxY) {
            return;
        }
        final int cellStart = Math.floorDiv(effMinY, cellHeight);
        final int cellEnd = Math.floorDiv(effMaxY, cellHeight);
        final int cellCountY = cellEnd - cellStart + 1;
        final int cellOffsetY = cellStart - gridCellStart;

        // Include the aligned prefix before the origin as well as the final
        // requested column. Long arithmetic also handles groups near int edges.
        final int spanX = (int) Math.min(CHUNK_SPAN * 16L, (long) maxX - groupMinX + 1);
        final int spanZ = (int) Math.min(CHUNK_SPAN * 16L, (long) maxZ - groupMinZ + 1);
        final int cellCountXZ = (Math.max(spanX, spanZ) + cellWidth - 1) / cellWidth;
        final int toX = groupMinX + spanX - 1;
        final int toZ = groupMinZ + spanZ - 1;
        // Sparse strides can leave entire groups without a requested column.
        if (firstColumn(groupMinX, originX, step) > toX
                || firstColumn(groupMinZ, originZ, step) > toZ) {
            return;
        }

        final NoiseChunk chunk = chunks.create(groupMinX, groupMinZ, cellCountXZ);
        final NoiseChunkAccessor accessor = accessors.apply(chunk);
        // Preliminary surface levels are estimates, not conservative bounds.
        // Scan the full effective range strictly top-down so a low hit can never
        // hide a higher surface (notably in amplified terrain).
        try {
            chunk.initializeForFirstCellX();
            for (int cellX = 0; cellX < cellCountXZ; cellX++) {
                checkCancelled(cancelled);
                chunk.advanceCellX(cellX);
                final long cellMinX = (long) groupMinX + cellX * cellWidth;
                if (cellMinX <= toX) {
                    for (int cellZ = 0; cellZ < cellCountXZ; cellZ++) {
                        final long cellMinZ = (long) groupMinZ + cellZ * cellWidth;
                        if (cellMinZ > toZ) {
                            break;
                        }
                        final int count = collectCellColumns((int) cellMinX, (int) cellMinZ, cellWidth,
                                step, originX, originZ, toX, toZ, width,
                                s.xs, s.zs, s.dXs, s.dZs, s.outIdx);
                        if (count > 0) {
                            scanYRange(chunk, accessor, s, count, cellZ,
                                    cellHeight, cellStart, cellOffsetY, cellCountY,
                                    effMinY, effMaxY, generatorSettings.defaultBlock(), opaque, out, cancelled);
                        }
                    }
                }
                chunk.swapSlices();
            }
        } finally {
            chunk.stopInterpolation();
        }
    }

    private static long firstColumn(int cellMin, int origin, int step) {
        final long from = Math.max(origin, cellMin);
        return from + Math.floorMod((long) origin - from, (long) step);
    }

    /**
     * Legacy estimate geometry, retained for compatibility with existing tests.
     * These estimates do not bound the runtime scan.
     * Highest preliminary surface level across a block rectangle, or
     * {@link Integer#MIN_VALUE} when nothing could be estimated.
     * <p>
     * Walks every fourth block on both axes. That is exactly what Minecraft's
     * own {@code NoiseChunk.maxPreliminarySurfaceLevel} does -- its aquifer uses
     * that method for the same purpose -- but the helper only exists from 1.21.2
     * onwards, so it is spelled out here to keep one implementation across the
     * whole version range.
     *
     * @param levels column surface levels, as (x, z) to block Y
     */
    static int maxSurfaceLevel(java.util.function.IntBinaryOperator levels,
                               int x1, int z1, int x2, int z2) {
        int max = Integer.MIN_VALUE;
        for (int z = z1; z <= z2; z += 4) {
            for (int x = x1; x <= x2; x += 4) {
                final int level = levels.applyAsInt(x, z);
                if (level > max) {
                    max = level;
                }
            }
        }
        return max;
    }

    /**
     * Lowest and highest preliminary surface level across a block rectangle,
     * sampled on the same four-block lattice as {@link #maxSurfaceLevel} and
     * packed as {@code [min, max]}. Legacy geometry only; an empty rectangle
     * reports the same sentinel maximum.
     */
    static int[] surfaceLevelRange(java.util.function.IntBinaryOperator levels,
                                   int x1, int z1, int x2, int z2) {
        int min = Integer.MAX_VALUE;
        int max = Integer.MIN_VALUE;
        for (int z = z1; z <= z2; z += 4) {
            for (int x = x1; x <= x2; x += 4) {
                final int level = levels.applyAsInt(x, z);
                if (level > max) {
                    max = level;
                }
                if (level < min) {
                    min = level;
                }
            }
        }
        return new int[]{min, max};
    }

    /**
     * Legacy Y-band geometry (not used by the exact runtime scan).
     * 16-aligned on both edges (what
     * {@code NoiseSettings.guardY} requires), clamped inside the noise grid,
     * with the scan margins applied. Returns {@code {bottom, topExclusive}}
     * or null when the estimate would not save at least two alignment units
     * -- below that the extra chunk construction outweighs the lattice it
     * skips, so the full range stays. Plain ints on purpose: this must stay
     * unit-testable without the registry bootstrap NoiseSettings's codecs need.
     * <p>
     * The top edge aligns {@code maxSurface + SURFACE_MARGIN + 1} up, not the
     * margin alone: when the nominal scan start is itself 16-aligned the
     * plain alignment would put the band top exactly on it, the band chunk
     * could not see that block, and a column surfacing exactly there would
     * resolve one block low with nothing left for the fallback to fix.
     */
    @org.jetbrains.annotations.Nullable
    static int[] bandBounds(int gridMinY, int gridHeight, int minSurface, int maxSurface) {
        final int gridTop = gridMinY + gridHeight;
        final int bottom = Math.max(gridMinY, (minSurface - SURFACE_MARGIN_BOTTOM) & ~15);
        final int top = Math.min(gridTop, (maxSurface + SURFACE_MARGIN + 1 + 15) & ~15);
        final int bandHeight = top - bottom;
        if (bandHeight < 16 || bandHeight > gridHeight - 32) {
            return null;
        }
        return new int[]{bottom, top};
    }

    /**
     * Scans the full effective range {@code [fromY, toY]} top-down for the first opaque block
     * of every still-unresolved column, writing hits into {@code out} and
     * compacting the scratch arrays in place.
     *
     * @return how many columns are still unresolved after the range
     */
    private static int scanYRange(NoiseChunk noiseChunk,
                                  NoiseChunkAccessor accessor,
                                  Scratch s,
                                  int count,
                                  int cellZ,
                                  int cellHeight,
                                  int cellStart,
                                  int cellOffsetY,
                                  int cellCountY,
                                  int fromY,
                                  int toY,
                                  BlockState defaultBlock,
                                  Predicate<BlockState> opaque,
                                  int[] out,
                                  BooleanSupplier cancelled) {
        for (int cellY = cellCountY - 1; cellY >= 0 && count > 0; --cellY) {
            checkCancelled(cancelled);
            final int cellBase = (cellStart + cellY) * cellHeight;
            if (cellBase > toY) {
                // This cell lies entirely above the requested range.
                continue;
            }
            if (cellBase + cellHeight - 1 < fromY) {
                // This cell and every lower one lie below the requested range.
                break;
            }
            noiseChunk.selectCellYZ(cellY + cellOffsetY, cellZ);

            for (int yInCell = cellHeight - 1; yInCell >= 0 && count > 0; --yInCell) {
                final int y = cellBase + yInCell;
                if (y < fromY || y > toY) {
                    continue;
                }
                noiseChunk.updateForY(y, (double) yInCell / (double) cellHeight);

                for (int idx = 0; idx < count; ++idx) {
                    noiseChunk.updateForX(s.xs[idx], s.dXs[idx]);
                    noiseChunk.updateForZ(s.zs[idx], s.dZs[idx]);

                    BlockState state = accessor.invokeGetInterpolatedState();
                    if (state == null) {
                        state = defaultBlock;
                    }

                    if (opaque.test(state)) {
                        out[s.outIdx[idx]] = y + 1;
                        // Ordered compaction, same contract as the preview
                        // heightmap unit: keep the remaining columns in order.
                        final int tail = count - idx - 1;
                        if (tail > 0) {
                            System.arraycopy(s.xs, idx + 1, s.xs, idx, tail);
                            System.arraycopy(s.zs, idx + 1, s.zs, idx, tail);
                            System.arraycopy(s.dXs, idx + 1, s.dXs, idx, tail);
                            System.arraycopy(s.dZs, idx + 1, s.dZs, idx, tail);
                            System.arraycopy(s.outIdx, idx + 1, s.outIdx, idx, tail);
                        }
                        --count;
                        --idx;
                    }
                }
            }
        }
        return count;
    }

    /**
     * Collects the requested grid columns that fall inside one noise cell.
     * <p>
     * The export grid is anchored at {@code (originX, originZ)} with a fixed
     * {@code step}, which is almost never aligned to the noise cell grid. This
     * finds the first requested column at or after the cell's left/top edge and
     * walks outwards from there, so a cell pays only for the columns it owns.
     * <p>
     * Extracted as a pure function so the mapping can be tested without a
     * worldgen bootstrap: any gap or double-visit in this arithmetic shows up
     * as a pixel whose height stays unknown or is written twice.
     *
     * @return the number of columns written into the scratch arrays
     */
    static int collectCellColumns(int cellMinX, int cellMinZ, int cellWidth,
                                  int step, int originX, int originZ,
                                  int toX, int toZ, int gridWidth,
                                  int[] xs, int[] zs, double[] dXs, double[] dZs, int[] outIdx) {
        // A cell that starts before the grid origin would otherwise yield a
        // column left of it, and the grid offset would go negative: clamp the
        // search start to the grid, then align forward from there.
        final long firstX = firstColumn(cellMinX, originX, step);
        if (firstX >= (long) cellMinX + cellWidth || firstX > toX) {
            return 0;
        }
        final long firstZ = firstColumn(cellMinZ, originZ, step);
        if (firstZ >= (long) cellMinZ + cellWidth || firstZ > toZ) {
            return 0;
        }

        int count = 0;
        for (long bx = firstX; bx < (long) cellMinX + cellWidth && bx <= toX; bx += step) {
            for (long bz = firstZ; bz < (long) cellMinZ + cellWidth && bz <= toZ; bz += step) {
                if (count == xs.length) {
                    return count;
                }
                xs[count] = (int) bx;
                zs[count] = (int) bz;
                dXs[count] = (double) (bx - cellMinX) / (double) cellWidth;
                dZs[count] = (double) (bz - cellMinZ) / (double) cellWidth;
                outIdx[count] = (int) (((bz - originZ) / step) * gridWidth + ((bx - originX) / step));
                ++count;
            }
        }
        return count;
    }

    private NoiseChunk createNoiseChunk(int minBlockX, int minBlockZ, int cellCountXZ) {
        final NoiseChunk noiseChunk = new NoiseChunk(
                cellCountXZ,
                randomState,
                minBlockX,
                minBlockZ,
                noiseSettings,
                DensityFunctions.BeardifierMarker.INSTANCE,
                samplingSettings,
                ((NoiseBasedChunkGeneratorAccessor) chunkGenerator).getGlobalFluidPicker().get(),
                Blender.empty());
        final NoiseChunkAccessor accessor = (NoiseChunkAccessor) noiseChunk;

        configureNoiseChunk(accessor);
        return noiseChunk;
    }

    /** Shared with headless tests so they exercise the same cache bypass. */
    static void configureNoiseChunk(NoiseChunkAccessor accessor) {
        // The heightmap only asks "is this block opaque", and water and air are
        // both transparent, so the real aquifer's fluid picking is pure waste --
        // it costs a global fluid lookup, a lava test, three grid divisions and a
        // 3x3x3 interpolation per sampled layer. EmptyAquifer answers the same
        // question with one density comparison, and is what the preview's own
        // heightmap layer has always used (SampleUtils.getNoiseChunk(...,
        // keepAquifer = false)).
        accessor.setAquifer(new EmptyAquifer());

        // Take the cell-wide cache out of the path.
        //
        // A noise cell is 4x4x8 blocks and, at the default 4 blocks per pixel,
        // exactly one column of it is read. selectCellYZ nevertheless fills all
        // 128 interpolated values of the cell on every Y step, of which we use
        // eight. Dropping the cache and calling the interpolator directly yields
        // the same number: with no cache installed `fillingCell` stays false, so
        // the interpolator returns the value its updateForX/Y/Z just produced
        // instead of re-deriving it from the eight corners.
        //
        // Only attempted when the chunk holds exactly one cache and one
        // interpolator. Anything else means the final density is not a single
        // interpolated node (a modded preset, say), and guessing which one feeds
        // the block-state rule would silently sample the wrong field.
        final List<?> cellCaches = accessor.getCellCaches();
        final List<?> interpolators = accessor.getInterpolators();
        if (BYPASS_CELL_CACHE
                && cellCaches.size() == 1 && interpolators.size() == 1
                && interpolators.get(0) instanceof NoiseChunk.NoiseInterpolator interpolator) {
            final Aquifer aquifer = accessor.getAquifer();
            cellCaches.clear();
            accessor.setBlockStateRule(ctx -> aquifer.computeSubstance(ctx, interpolator.compute(ctx)));
        }
    }

    /** Per-thread scratch: the cell lattice plus one NoiseChunk's worth of state. */
    private static final class Scratch {
        /** Largest lattice a cell can request: cellWidth/step + 1 squared, with step >= 1. */
        private static final int CAP = 64 * 64;

        final int[] xs = new int[CAP];
        final int[] zs = new int[CAP];
        final double[] dXs = new double[CAP];
        final double[] dZs = new double[CAP];
        final int[] outIdx = new int[CAP];
    }
}
