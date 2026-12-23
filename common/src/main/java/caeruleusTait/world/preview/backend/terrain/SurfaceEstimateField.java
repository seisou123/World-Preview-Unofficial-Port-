// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.terrain;

import net.minecraft.util.StringRepresentable;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;

import java.util.function.BooleanSupplier;

/**
 * Session-local, worker-confined preliminary-surface region cache.
 * This is provisional relief only, never an exact height source.
 *
 * <p>The legacy NoiseChunk algorithm snaps X/Z down to the quart lattice,
 * scans from minY + height (inclusive) down to minY by cellHeight, and returns
 * the first density strictly greater than 0.390625. No hit is Integer.MAX_VALUE,
 * not a world height. Interpolators delegate for SinglePointContext; flat
 * caches use their quart-lattice Y=0 values. No final-density scan is involved.</p>
 */
public final class SurfaceEstimateField {
    @FunctionalInterface
    public interface GridSampler {
        float[] sample(int minX, int minZ, int width, int height, int stride, BooleanSupplier canceled);
    }

    public static final int REGION_QUARTS = 128;
    public static final float UNKNOWN = Float.NaN;
    public static final double LEGACY_THRESHOLD = 0.390625;
    private static final BooleanSupplier NEVER_CANCELED = () -> false;

    private final DensityFunction surfaceDensity;
    private final NoiseSettings noise;
    private final GridSampler gridSampler;
    private final int lod;
    private final int gridSize;
    private final float[] regionGrid;
    private int regionX = Integer.MIN_VALUE;
    private int regionZ = Integer.MIN_VALUE;

    public SurfaceEstimateField(RandomState randomState, NoiseGeneratorSettings settings, int lod) {
        this(randomState, settings, lod, null);
    }

    public SurfaceEstimateField(RandomState randomState, NoiseGeneratorSettings settings, int lod,
                                GridSampler gridSampler) {
        this(randomState.router().initialDensityWithoutJaggedness(), settings.noiseSettings(), lod, gridSampler);
    }

    /** Density-root entry point also used by deterministic legacy parity tests. */
    public SurfaceEstimateField(DensityFunction density, NoiseSettings noise, int lod, GridSampler gridSampler) {
        this.surfaceDensity = wrapLegacyDensity(density);
        this.noise = noise;
        this.gridSampler = gridSampler;
        this.lod = Math.max(1, Math.min(REGION_QUARTS, lod));
        if (REGION_QUARTS % this.lod != 0) throw new IllegalArgumentException("lod must divide region");
        this.gridSize = REGION_QUARTS / this.lod + 1;
        this.regionGrid = new float[gridSize * gridSize];
    }

    /** Point-context equivalent of NoiseChunk's wrappers with Blender.empty(). */
    public static DensityFunction wrapLegacyDensity(DensityFunction density) {
        return density.mapAll(function -> {
            if (function instanceof DensityFunctions.MarkerOrMarked marked) {
                String type = ((StringRepresentable) marked.type()).getSerializedName();
                return type.equals("flat_cache") ? new FlatPoint(marked.wrapped()) : marked.wrapped();
            }
            return function;
        });
    }

    private record FlatPoint(DensityFunction input) implements DensityFunction.SimpleFunction {
        @Override public double compute(FunctionContext context) {
            return input.compute(new SinglePointContext(context.blockX() & ~3, 0, context.blockZ() & ~3));
        }
        @Override public DensityFunction mapAll(Visitor visitor) {
            return visitor.apply(new FlatPoint(input.mapAll(visitor)));
        }
        @Override public double minValue() { return input.minValue(); }
        @Override public double maxValue() { return input.maxValue(); }
        @Override public net.minecraft.util.KeyDispatchDataCodec<? extends DensityFunction> codec() {
            return input.codec();
        }
    }

    /** Exact legacy bound, including quart snap, inclusive endpoints and no-hit sentinel. */
    public static int legacySurfaceLevel(DensityFunction wrappedDensity, NoiseSettings noise,
                                         int blockX, int blockZ, BooleanSupplier canceled) {
        final int x = blockX & ~3;
        final int z = blockZ & ~3;
        final int minY = noise.minY();
        final int step = noise.getCellHeight();
        for (int y = minY + noise.height(); y >= minY; y -= step) {
            if (canceled.getAsBoolean()) return Integer.MAX_VALUE;
            if (wrappedDensity.compute(new DensityFunction.SinglePointContext(x, y, z)) > LEGACY_THRESHOLD) {
                return y;
            }
        }
        return Integer.MAX_VALUE;
    }

    public boolean isUnavailable() { return surfaceDensity == null; }

    public float sampleQuart(int quartX, int quartZ) {
        return sampleQuart(quartX, quartZ, NEVER_CANCELED);
    }

    public float sampleQuart(int quartX, int quartZ, BooleanSupplier canceled) {
        if (canceled.getAsBoolean()) {
            invalidate();
            return UNKNOWN;
        }
        final int rx = Math.floorDiv(quartX, REGION_QUARTS);
        final int rz = Math.floorDiv(quartZ, REGION_QUARTS);
        if ((rx != regionX || rz != regionZ) && !fillRegion(rx, rz, canceled)) return UNKNOWN;
        final float localX = (quartX - rx * REGION_QUARTS) / (float) lod;
        final float localZ = (quartZ - rz * REGION_QUARTS) / (float) lod;
        final int x0 = (int) localX;
        final int z0 = (int) localZ;
        final int x1 = Math.min(x0 + 1, gridSize - 1);
        final int z1 = Math.min(z0 + 1, gridSize - 1);
        final float tx = localX - x0;
        final float tz = localZ - z0;
        final float a = regionGrid[z0 * gridSize + x0];
        final float b = regionGrid[z0 * gridSize + x1];
        final float c = regionGrid[z1 * gridSize + x0];
        final float d = regionGrid[z1 * gridSize + x1];
        // Do not multiply an unused NaN neighbour by zero at exact lattice points.
        float top = tx == 0 ? a : a * (1 - tx) + b * tx;
        if (tz == 0) return top;
        float bottom = tx == 0 ? c : c * (1 - tx) + d * tx;
        return top * (1 - tz) + bottom * tz;
    }

    public float sampleBlock(int x, int z) { return sampleQuart(x >> 2, z >> 2); }
    public float sampleBlock(int x, int z, BooleanSupplier canceled) {
        return sampleQuart(x >> 2, z >> 2, canceled);
    }

    private void invalidate() {
        regionX = Integer.MIN_VALUE;
        regionZ = Integer.MIN_VALUE;
    }

    private boolean fillRegion(int rx, int rz, BooleanSupplier canceled) {
        invalidate(); // A canceled partial refill must never expose the previous region key.
        final int baseX = (rx * REGION_QUARTS) << 2;
        final int baseZ = (rz * REGION_QUARTS) << 2;
        final float[] computed = gridSampler == null ? null : gridSampler.sample(
                baseX, baseZ, gridSize, gridSize, lod << 2, canceled);
        final boolean useGrid = computed != null && computed.length == regionGrid.length;
        for (int z = 0; z < gridSize; z++) {
            for (int x = 0; x < gridSize; x++) {
                if (canceled.getAsBoolean()) return false;
                int index = z * gridSize + x;
                final int value = useGrid ? 0 : legacySurfaceLevel(surfaceDensity, noise,
                        baseX + (x * lod << 2), baseZ + (z * lod << 2), canceled);
                regionGrid[index] = useGrid ? computed[index]
                        : value == Integer.MAX_VALUE ? UNKNOWN : value;
            }
        }
        if (canceled.getAsBoolean()) return false;
        regionX = rx;
        regionZ = rz;
        return true;
    }
}
