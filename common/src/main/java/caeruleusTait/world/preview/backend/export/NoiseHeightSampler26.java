// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.export;

import caeruleusTait.world.preview.backend.worker.SampleUtils;
import caeruleusTait.world.preview.backend.worker.gpu.GpuHeightScan26;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;

import java.util.Arrays;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Real surface heights for terrain export on the 26.3 line.
 * <p>
 * Export used to read heights only from the live preview storage, which covers
 * the viewport and its preload margin -- 2048x2048 blocks at most. Any export
 * radius beyond that left three quarters of the map on the biome-based
 * estimate ({@code TerrainClassifier.categoryHeight}), a nine-step constant per
 * category, so the contours drawn on it traced biome borders rather than
 * terrain, and the boundary between the two sources showed up as a hard
 * rectangular seam.
 * <p>
 * 26.3 replaced the noise chunk's manual cell traversal with a compiled sampler
 * tree, so this variant evaluates the final-density bound plus the aquifer
 * directly ({@link SampleUtils#getNoiseRegion}), the same pair the preview's own
 * heightmap unit uses. One instance is shared by all export workers, so mutable
 * state lives in a {@link ThreadLocal}.
 */
public final class NoiseHeightSampler26 implements TerrainMapExporter.BatchHeightProbe {

    /**
     * Chunks per sampling region.
     * <p>
     * Each region pays for a fresh sampler set and density volume, so a larger
     * span amortises that over more columns. 8 keeps the region at 128x128
     * blocks while cutting the number of regions fourfold versus 4.
     */
    private static final int CHUNK_SPAN = 8;
    /** Blocks per sampling region; also the group alignment of the sparse-grid walk. */
    public static final int REGION_BLOCKS = CHUNK_SPAN * 16;

    /** Match the preview/GPU scan's original slab boundaries and float ramps. */
    private static final int SLAB_HEIGHT = 32;

    private final SampleUtils sampleUtils;
    private final Supplier<GpuHeightScan26> gpuScanner;
    private final NoiseSettings noiseSettings;
    private final BlockState defaultBlock;
    private final int scanMinY;
    private final int scanMaxY;
    private final Predicate<BlockState> opaque = Heightmap.Types.OCEAN_FLOOR_WG.isOpaque();
    private final ThreadLocal<Scratch> scratch = ThreadLocal.withInitial(Scratch::new);

    public NoiseHeightSampler26(SampleUtils sampleUtils, int scanMinY, int scanMaxY) {
        this(sampleUtils, scanMinY, scanMaxY, () -> null);
    }

    public NoiseHeightSampler26(SampleUtils sampleUtils, int scanMinY, int scanMaxY,
                                 Supplier<GpuHeightScan26> gpuScanner) {
        this.sampleUtils = sampleUtils;
        this.gpuScanner = java.util.Objects.requireNonNull(gpuScanner, "gpuScanner");
        this.noiseSettings = sampleUtils.noiseGeneratorSettings() == null
                ? null : sampleUtils.noiseGeneratorSettings().noiseSettings();
        this.defaultBlock = sampleUtils.noiseGeneratorSettings() == null
                ? null : sampleUtils.noiseGeneratorSettings().defaultBlock();
        this.scanMinY = scanMinY;
        this.scanMaxY = scanMaxY;
    }

    /** Whether the sampler was given settings it can actually use. */
    public boolean usable() {
        return noiseSettings != null && defaultBlock != null;
    }

    @Override
    public void fillGrid(int originX, int originZ, int step, int width, int height, int[] out,
                         BooleanSupplier cancelled) throws Exception {
        if (cancelled.getAsBoolean()) throw new java.util.concurrent.CancellationException("Terrain export cancelled");
        final long spanX = (long) (width - 1) * step;
        final long spanZ = (long) (height - 1) * step;
        final long endX = originX + spanX;
        final long endZ = originZ + spanZ;
        if (width <= 0 || height <= 0 || step <= 0
                || (long) width * height > out.length
                || spanX > Integer.MAX_VALUE || spanZ > Integer.MAX_VALUE
                || endX > Integer.MAX_VALUE || endX < Integer.MIN_VALUE
                || endZ > Integer.MAX_VALUE || endZ < Integer.MIN_VALUE) {
            throw new IllegalArgumentException("Invalid terrain height grid");
        }
        if (!usable()) return;
        final int effMinY = Math.max(scanMinY, noiseSettings.minY());
        final int effMaxY = Math.min(scanMaxY, noiseSettings.minY() + noiseSettings.height() - 1);
        if (effMinY > effMaxY) return;
        if (opaque.test(defaultBlock)) {
            final GpuHeightScan26 scanner = gpuScanner.get();
            if (scanner != null) {
                final int[] heights = scanner.tryTopSolidHeightGrid(originX, originZ, width, height,
                        step, effMinY, effMaxY, cancelled);
                if (cancelled.getAsBoolean()) throw new java.util.concurrent.CancellationException("Terrain export cancelled");
                if (heights != null) {
                    for (int i = 0; i < heights.length; i++) {
                        // An empty column keeps the exporter's existing estimate.
                        if (heights[i] != Integer.MIN_VALUE) out[i] = heights[i];
                    }
                    return;
                }
            }
        }
        final int maxX = originX + (width - 1) * step;
        final int maxZ = originZ + (height - 1) * step;

        final int groupBlocks = CHUNK_SPAN * 16;
        final int firstGroupX = Math.floorDiv(originX, groupBlocks);
        final int lastGroupX = Math.floorDiv(maxX, groupBlocks);
        final int firstGroupZ = Math.floorDiv(originZ, groupBlocks);
        final int lastGroupZ = Math.floorDiv(maxZ, groupBlocks);

        final Scratch s = scratch.get();
        if (step > groupBlocks) {
            // Each axis has at most one requested point per group. Walking
            // every group in the enclosing rectangle would visit O(spanX *
            // spanZ) empty groups for a sparse grid (even a valid 2x2 grid can
            // span billions of blocks). Point order is also strictly increasing
            // group order here, so keep the original X-outer/Z-inner traversal
            // and the same world-aligned anchors without visiting empty groups.
            for (int ix = 0; ix < width; ix++) {
                final int groupX = Math.floorDiv((int) (originX + (long) ix * step), groupBlocks);
                for (int iz = 0; iz < height; iz++) {
                    if (cancelled.getAsBoolean()) {
                        throw new java.util.concurrent.CancellationException("Terrain export cancelled");
                    }
                    final int groupZ = Math.floorDiv((int) (originZ + (long) iz * step), groupBlocks);
                    scanGroup(s, groupX * groupBlocks, groupZ * groupBlocks,
                            originX, originZ, step, width, height, maxX, maxZ, out, cancelled);
                }
            }
            return;
        }
        for (int gx = firstGroupX; gx <= lastGroupX; gx++) {
            for (int gz = firstGroupZ; gz <= lastGroupZ; gz++) {
                if (cancelled.getAsBoolean()) {
                    throw new java.util.concurrent.CancellationException("Terrain export cancelled");
                }
                scanGroup(s, gx * groupBlocks, gz * groupBlocks,
                        originX, originZ, step, width, height, maxX, maxZ, out, cancelled);
            }
        }
    }

    /**
     * Single-column queries are not supported: one column would pay the whole
     * sampler setup per pixel. Returning null keeps the caller on the estimate.
     */
    @Override
    public @org.jetbrains.annotations.Nullable Integer heightAt(int blockX, int blockZ) {
        return null;
    }

    private void scanGroup(Scratch s,
                           int groupMinX, int groupMinZ,
                           int originX, int originZ,
                           int step, int width, int height, int maxX, int maxZ,
                           int[] out, BooleanSupplier cancelled) {
        final int groupMaxX = groupMinX + CHUNK_SPAN * 16 - 1;
        final int groupMaxZ = groupMinZ + CHUNK_SPAN * 16 - 1;
        final int toX = Math.min(maxX, groupMaxX);
        final int toZ = Math.min(maxZ, groupMaxZ);
        if (Math.max(originX, groupMinX) > toX || Math.max(originZ, groupMinZ) > toZ) {
            return;
        }

        // Keep the requested X/Z lattice rectangular so each slab can reuse
        // interpolation corners across neighbouring columns. Use long offsets:
        // a sparse valid grid may span more than one signed-int subtraction.
        final long fromXLong = Math.max(originX,
                groupMinX + Math.floorMod((long) originX - groupMinX, (long) step));
        final long fromZLong = Math.max(originZ,
                groupMinZ + Math.floorMod((long) originZ - groupMinZ, (long) step));
        if (fromXLong > toX || fromZLong > toZ) return;
        final int fromX = (int) fromXLong;
        final int fromZ = (int) fromZLong;
        final int sizeX = (toX - fromX) / step + 1;
        final int sizeZ = (toZ - fromZ) / step + 1;
        final int columns = sizeX * sizeZ;
        if (columns > s.done.length) return;
        Arrays.fill(s.done, 0, columns, false);
        final int outStartX = (int) (((long) fromX - originX) / step);
        final int outStartZ = (int) (((long) fromZ - originZ) / step);

        // Effective block-Y range, clipped to the dimension the noise settings cover.
        final int gridBottomY = noiseSettings.minY();
        final int gridTopY = noiseSettings.minY() + noiseSettings.height() - 1;
        final int effMinY = Math.max(scanMinY, gridBottomY);
        final int effMaxY = Math.min(scanMaxY, gridTopY);
        if (effMinY > effMaxY) {
            return;
        }

        final SampleUtils.NoiseRegion region;
        try {
            region = sampleUtils.getNoiseRegion(
                    new ChunkPos(groupMinX >> 4, groupMinZ >> 4), CHUNK_SPAN, false);
        } catch (Exception e) {
            return;
        }
        final DensitySampler.Bound finalDensity = region.finalDensity();
        final Aquifer aquifer = region.aquifer();

        // A preliminary surface is not an upper bound: accepting a middle-band
        // hit can hide an island above it. Only descend from the effective top,
        // using the same 32-block slab origins as the preview/GPU scan. Moving a
        // slab's bottom changes InterpolatedFunction's incremental float ramp.
        int remaining = columns;
        for (int slabTop = effMaxY; slabTop >= effMinY && remaining > 0; slabTop -= SLAB_HEIGHT) {
            if (cancelled.getAsBoolean()) throw new java.util.concurrent.CancellationException("Terrain export cancelled");
            final int slabBottom = Math.max(effMinY, slabTop - SLAB_HEIGHT + 1);
            final DensityVolume volume = new DensityVolume(sizeX, slabTop - slabBottom + 1, sizeZ,
                    fromX, slabBottom, fromZ, sizeX == 1 ? 1 : step, 1, sizeZ == 1 ? 1 : step);
            try (ScopedDensityBuffer buffer = finalDensity.context().acquireBuffer(volume)) {
                finalDensity.sampleVolume(buffer, volume);
                if (cancelled.getAsBoolean()) throw new java.util.concurrent.CancellationException("Terrain export cancelled");
                for (int ix = 0; ix < sizeX; ++ix) {
                    final int x = fromX + ix * step;
                    for (int iz = 0; iz < sizeZ; ++iz) {
                        final int column = ix * sizeZ + iz;
                        if (s.done[column]) continue;
                        if (cancelled.getAsBoolean()) throw new java.util.concurrent.CancellationException("Terrain export cancelled");
                        final int z = fromZ + iz * step;
                        final int outIdx = (outStartZ + iz) * width + outStartX + ix;
                        for (int y = slabTop; y >= slabBottom; --y) {
                            final float density = buffer.get(volume.indexUnchecked(ix, y - slabBottom, iz));
                            BlockState state = aquifer.computeSubstance(x, y, z, density);
                            if (state == null) state = defaultBlock;
                            if (opaque.test(state)) {
                                out[outIdx] = y + 1;
                                s.done[column] = true;
                                --remaining;
                                break;
                            }
                        }
                    }
                }
            } catch (java.util.concurrent.CancellationException e) {
                throw e;
            } catch (Exception e) {
                // A failed slab may contain the topmost solid. Keep estimates
                // for unresolved columns instead of accepting a lower hit.
                return;
            }
        }
    }

    /** Per-thread resolution flags for a whole 128x128-block region. */
    private static final class Scratch {
        private static final int CAP = (CHUNK_SPAN * 16) * (CHUNK_SPAN * 16);
        final boolean[] done = new boolean[CAP];
    }
}
