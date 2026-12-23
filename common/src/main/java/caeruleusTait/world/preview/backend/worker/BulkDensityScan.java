// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker;

import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;

import java.util.Arrays;
import java.util.function.BooleanSupplier;

/**
 * Bulk version of the 26.3 height scan.
 *
 * <p>The compiled sampler tree's {@code sampleValue} is expensive for an
 * {@code InterpolatedFunction}: every non-corner call allocates a 2x2x2 volume,
 * acquires a buffer and evaluates the filler at all eight cell corners. A
 * {@code sampleVolume} call evaluates the corner lattice once per cell and
 * fills the block positions with a linear ramp — the path worldgen itself uses.
 * On the overworld this turns the per-column scan into roughly a fifth of the
 * time (measured 32.5 ms -> 6.0 ms for 16 columns) with identical heights.</p>
 *
 * <p>The scan evaluates Y in slabs from the top down, so lower slabs are
 * skipped once every column has found its surface. It assumes the empty
 * aquifer configuration ({@code density > 0} == solid), which is what the fast
 * height path uses. The default path retains a 32-block slab; larger slabs
 * are available only through the explicit measurement overload.</p>
 */
public final class BulkDensityScan {

    /** Default Y blocks per volume; bounds buffer memory and allows early stop. */
    private static final int SLAB_HEIGHT = 32;

    private BulkDensityScan() {
    }

    /**
     * Returns the topmost solid block + 1 for every lattice column, or
     * {@link Integer#MIN_VALUE} when the column has no positive density.
     *
     * <p>The lattice is {@code ptsPerAxis x ptsPerAxis} points starting at
     * {@code minBlockX/minBlockZ} with {@code stride} blocks between points.
     * Results are in {@code ix * ptsPerAxis + iz} order.</p>
     */
    public static int[] topSolidHeights(DensitySampler.Bound density,
                                        int minBlockX, int minBlockZ,
                                        int ptsPerAxis, int stride,
                                        int minBlockY, int maxBlockY) {
        return topSolidHeights(density, minBlockX, minBlockZ, ptsPerAxis, stride,
                minBlockY, maxBlockY, () -> false, SLAB_HEIGHT);
    }

    public static int[] topSolidHeights(DensitySampler.Bound density,
                                        int minBlockX, int minBlockZ,
                                        int ptsPerAxis, int stride,
                                        int minBlockY, int maxBlockY,
                                        BooleanSupplier isCanceled) {
        return topSolidHeights(density, minBlockX, minBlockZ, ptsPerAxis, stride,
                minBlockY, maxBlockY, isCanceled, SLAB_HEIGHT);
    }

    static int[] topSolidHeights(DensitySampler.Bound density,
                                 int minBlockX, int minBlockZ,
                                 int ptsPerAxis, int stride, int minBlockY, int maxBlockY, int slabHeight) {
        return topSolidHeights(density, minBlockX, minBlockZ, ptsPerAxis, stride,
                minBlockY, maxBlockY, () -> false, slabHeight);
    }

    private static int[] topSolidHeights(DensitySampler.Bound density,
                                         int minBlockX, int minBlockZ,
                                         int ptsPerAxis, int stride,
                                         int minBlockY, int maxBlockY,
                                         BooleanSupplier isCanceled, int slabHeight) {
        final int[] heights = new int[ptsPerAxis * ptsPerAxis];
        Arrays.fill(heights, Integer.MIN_VALUE);
        final boolean[] done = new boolean[heights.length];
        int remaining = heights.length;

        for (int slabTop = maxBlockY; slabTop >= minBlockY && remaining > 0; slabTop -= slabHeight) {
            if (isCanceled.getAsBoolean() || Thread.currentThread().isInterrupted()) return null;
            final int slabBottom = Math.max(minBlockY, slabTop - slabHeight + 1);
            final int sizeY = slabTop - slabBottom + 1;
            final DensityVolume volume = new DensityVolume(
                    ptsPerAxis, sizeY, ptsPerAxis,
                    minBlockX, slabBottom, minBlockZ,
                    stride, 1, stride);
            try (ScopedDensityBuffer buffer = density.sampleVolume(volume)) {
                for (int ix = 0; ix < ptsPerAxis; ix++) {
                    for (int iz = 0; iz < ptsPerAxis; iz++) {
                        if ((iz & 15) == 0 && (isCanceled.getAsBoolean() || Thread.currentThread().isInterrupted())) {
                            return null;
                        }
                        final int column = ix * ptsPerAxis + iz;
                        if (done[column]) {
                            continue;
                        }
                        for (int y = sizeY - 1; y >= 0; y--) {
                            if (buffer.get(volume.indexUnchecked(ix, y, iz)) > 0.0F) {
                                heights[column] = slabBottom + y + 1;
                                done[column] = true;
                                remaining--;
                                break;
                            }
                        }
                    }
                }
            }
        }
        return heights;
    }
}
