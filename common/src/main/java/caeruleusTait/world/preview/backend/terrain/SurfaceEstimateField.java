// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.terrain;

import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensitySamplerSet;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;

/**
 * Cheap approximate surface heights taken from the world's own
 * {@code chunkSurfaceLevel} density function.
 *
 * <p>This is a <b>preview filler</b>, not a height source of record: the reading
 * is quantised to the noise grid's cell height (8 blocks in the overworld) and
 * sits on average about a dozen blocks away from the first solid block, because
 * it is a bound on the terrain surface rather than the surface itself.  It is
 * therefore only used to put plausible relief on screen before the real
 * {@code HeightmapWorkUnit} scan reaches a column; every estimate is replaced
 * by the exact height when that happens.</p>
 *
 * <p>Cost, measured on 26.3 (see the project notes): one cached-context sample is
 * ~1.7&micro;s/quart, against ~6.2&micro;s for one biome sample and ~10&micro;s per
 * scanned column.  Two conditions make that price real: the bound must come
 * from a <b>cached</b> {@link SamplerContext} (uncached calls rebuild their
 * volume and are ~14x slower), and samples must be requested over a coherent
 * region.  This class enforces both: it fills a whole region in one go and
 * caches the result.</p>
 *
 * <p>Instances are not thread-safe; give each worker its own.</p>
 */
public final class SurfaceEstimateField {

    @FunctionalInterface
    public interface GridSampler {
        float[] sample(int minX, int minZ, int width, int height, int stride,
                       java.util.function.BooleanSupplier canceled);
    }

    private static final java.util.function.BooleanSupplier NEVER_CANCELED = () -> false;

    /** Quarts per region side. 128 quads = 512x512 blocks, the natural export tile. */
    public static final int REGION_QUARTS = 128;

    /** Reading that carries no information (the router has no surface estimate). */
    public static final float UNKNOWN = Float.NaN;

    private final RandomState randomState;
    private final NoiseRouter router;
    private final int lod;
    private final int gridSize;
    private final float[] regionGrid;
    private int regionX = Integer.MIN_VALUE;
    private int regionZ = Integer.MIN_VALUE;
    private SamplerContext context;
    private DensitySampler.Bound bound;
    private boolean unavailable;
    private final GridSampler gridSampler;

    /**
     * @param randomState world random state (carries the seed)
     * @param settings    noise settings of the previewed dimension
     * @param lod         quads between samples; 1 = every quart, 4 = every 16 blocks
     */
    public SurfaceEstimateField(RandomState randomState, NoiseGeneratorSettings settings, int lod) {
        this(randomState, settings, lod, null);
    }

    public SurfaceEstimateField(RandomState randomState, NoiseGeneratorSettings settings, int lod,
                                 GridSampler gridSampler) {
        this.gridSampler = gridSampler;
        this.randomState = randomState;
        this.router = settings.noiseRouter();
        this.lod = Math.max(1, Math.min(REGION_QUARTS, lod));
        this.gridSize = REGION_QUARTS / this.lod + 1;
        this.regionGrid = new float[gridSize * gridSize];
    }

    /** True when the dimension's router has no usable surface estimate. */
    public boolean isUnavailable() {
        return unavailable;
    }

    /**
     * Approximate surface height in block Y at a quart position, or
     * {@link #UNKNOWN} when this dimension exposes no estimate.
     */
    public float sampleQuart(int quartX, int quartZ) {
        return sampleQuart(quartX, quartZ, NEVER_CANCELED);
    }

    public float sampleQuart(int quartX, int quartZ, java.util.function.BooleanSupplier canceled) {
        if (unavailable || canceled.getAsBoolean()) return UNKNOWN;
        final int rx = Math.floorDiv(quartX, REGION_QUARTS);
        final int rz = Math.floorDiv(quartZ, REGION_QUARTS);
        if (rx != regionX || rz != regionZ) {
            if (!fillRegion(rx, rz, canceled)) {
                return UNKNOWN;
            }
        }
        final float localX = (quartX - rx * REGION_QUARTS) / (float) lod;
        final float localZ = (quartZ - rz * REGION_QUARTS) / (float) lod;
        final int x0 = Math.min((int) localX, gridSize - 1);
        final int z0 = Math.min((int) localZ, gridSize - 1);
        final int x1 = Math.min(x0 + 1, gridSize - 1);
        final int z1 = Math.min(z0 + 1, gridSize - 1);
        final float tx = localX - x0;
        final float tz = localZ - z0;
        final float a = regionGrid[z0 * gridSize + x0];
        final float b = regionGrid[z0 * gridSize + x1];
        final float c = regionGrid[z1 * gridSize + x0];
        final float d = regionGrid[z1 * gridSize + x1];
        return (a * (1 - tx) + b * tx) * (1 - tz) + (c * (1 - tx) + d * tx) * tz;
    }

    /** Block-coordinate entry point. */
    public float sampleBlock(int blockX, int blockZ) {
        return sampleQuart(blockX >> 2, blockZ >> 2);
    }

    public float sampleBlock(int blockX, int blockZ, java.util.function.BooleanSupplier canceled) {
        return sampleQuart(blockX >> 2, blockZ >> 2, canceled);
    }

    private boolean fillRegion(int rx, int rz, java.util.function.BooleanSupplier canceled) {
        if (bound == null && !createBound()) return false;
        final int baseQuartX = rx * REGION_QUARTS;
        final int baseQuartZ = rz * REGION_QUARTS;
        // A failed refill must never leave the previous region key pointing at
        // a partially overwritten array. Only complete, finite grids are cached.
        regionX = Integer.MIN_VALUE;
        regionZ = Integer.MIN_VALUE;
        float[] computed = null;
        if (gridSampler != null) {
            try {
                computed = gridSampler.sample(baseQuartX << 2, baseQuartZ << 2,
                        gridSize, gridSize, lod << 2, canceled);
            } catch (java.util.concurrent.CancellationException e) {
                return false;
            } catch (RuntimeException ignored) {
                // Unsupported compute paths preserve the compiled CPU sampler.
            }
        }
        if (canceled.getAsBoolean()) return false;
        boolean useGrid = computed != null && computed.length == regionGrid.length;
        if (useGrid) {
            for (float value : computed) {
                if (!Float.isFinite(value)) {
                    useGrid = false;
                    break;
                }
            }
        }
        float max = -Float.MAX_VALUE;
        for (int z = 0; z < gridSize; z++) {
            if (canceled.getAsBoolean()) return false;
            final int quartZ = baseQuartZ + z * lod;
            final int rowOffset = z * gridSize;
            for (int x = 0; x < gridSize; x++) {
                final float value = useGrid ? computed[rowOffset + x]
                        : bound.sampleValue((baseQuartX + x * lod) << 2, 0, quartZ << 2);
                if (!Float.isFinite(value)) return false;
                regionGrid[rowOffset + x] = value;
                if (value > max) max = value;
            }
        }
        if (canceled.getAsBoolean()) return false;
        // Some presets (the shared noNewCaves router used by the nether, the
        // caves preset and floating islands) fill the surface slot with
        // zero(), so a non-positive reading means "no estimate", not
        // "surface at y=0".  Treating it as a real height would paint the
        // whole dimension at the bottom of the world.
        if (max <= 0.0f) {
            unavailable = true;
            return false;
        }
        regionX = rx;
        regionZ = rz;
        return true;
    }

    private boolean createBound() {
        try {
            context = SamplerContext.builder().enableCaches().build();
            final DensitySamplerSet samplers = randomState.samplersWithContext(context);
            bound = samplers.get(router.chunkSurfaceLevel());
        } catch (RuntimeException e) {
            unavailable = true;
            return false;
        }
        if (bound == null) {
            unavailable = true;
            return false;
        }
        return true;
    }
}
