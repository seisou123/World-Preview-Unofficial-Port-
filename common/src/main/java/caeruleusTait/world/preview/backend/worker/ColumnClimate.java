// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker;

import net.minecraft.core.Direction;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.CachingDensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunctions;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.generator.GradientFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.BinaryFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.CacheFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.SliceFunction;

import java.util.function.BooleanSupplier;

/** Small worker-local float table. Only scalar evaluation is reordered, never biome lookups or arithmetic. */
final class ColumnClimate implements AutoCloseable {
    private static final int PLANE_POINTS = 16;
    private static final int DEPTH_OFFSET = 5 * PLANE_POINTS;
    private final Thread thread = Thread.currentThread();
    private final Climate.Sampler original;
    private final int x, z, minY, layers, stride;
    private final float[] values;
    private Climate.Sampler view;
    private boolean active = true;

    private ColumnClimate(Climate.Sampler original, int x, int z, int minY, int layers, int stride) {
        this.original = original;
        this.x = x;
        this.z = z;
        this.minY = minY;
        this.layers = layers;
        this.stride = stride;
        values = new float[DEPTH_OFFSET + PLANE_POINTS * layers];
    }

    /** Admission examines the real graph and compiler products; a preset name alone is insufficient. */
    static boolean supports(NoiseRouter router, RandomState state, Climate.Sampler sampler) {
        SamplerContext context = sampler.depth().context();
        if (context == SamplerContext.EMPTY_UNCACHED || !BatchClimate.supports(router)) return false;
        DensityFunction[] channels = {router.temperature(), router.vegetation(), router.continents(),
                router.erosion(), router.depth(), router.ridges()};
        for (int i = 0; i < channels.length; i++) {
            DensityFunction function = channels[i];
            DensitySampler.Bound bound = channel(sampler, i);
            if ((i != 4 && (function.domainAxes() & DensityFunction.AXIS_Y) != 0)
                    || bound.context() != context || bound.sampler() != state.getSampler(function)) return false;
        }
        DensityFunction depth = unwrap(router.depth());
        if (!(depth instanceof BinaryFunction add) || add.type() != BinaryFunction.Type.ADD
                || !(unwrap(add.left()) instanceof GradientFunction gradient) || gradient.axis() != Direction.Axis.Y
                || !(unwrap(add.right()) instanceof CacheFunction cache)
                || (cache.domainAxes() & DensityFunction.AXIS_Y) != 0) return false;
        // 26.3's SLICE_UNIFORM_AXES skips GradientFunction: the Y gradient is a
        // bare vanilla sampler record, not an XzSampler wrapper. Compare with
        // the real compiled record (a separate compilation, so not identity).
        // The right side must still fix Y outside the offset cache, so successive
        // Y coordinates at one XZ use the same cache key. Keep vanilla's ADD.
        return sampler.depth().sampler() instanceof BinaryFunction.AddSampler compiled
                && state.getSampler(gradient).equals(compiled.left())
                && compiled.right() instanceof SliceFunction.YSampler right && right.y() == 0
                && right.input() instanceof CachingDensitySampler;
    }

    private static DensityFunction unwrap(DensityFunction f) {
        while (f instanceof DensityFunctions.HolderHolder holder) f = holder.function().value();
        return f;
    }

    /** Caller validates geometry and supplies a fresh enabled batch context, never a shared context. */
    static ColumnClimate create(Climate.Sampler original, int x, int z, int minY, int layers, int stride,
                                BooleanSupplier canceled) {
        ColumnClimate table = new ColumnClimate(original, x, z, minY, layers, stride);
        for (int ix = 0; ix < 4; ix++) for (int iz = 0; iz < 4; iz++) {
            int bx = x + ix * 4, bz = z + iz * 4, column = ix * 4 + iz;
            for (int channel = 0; channel < 6; channel++) {
                if (channel == 4) continue;
                if (canceled.getAsBoolean() || Thread.currentThread().isInterrupted()) return null;
                int plane = channel == 5 ? 4 : channel;
                table.values[plane * PLANE_POINTS + column] = channel(original, channel).sampleValue(bx, minY, bz);
            }
            for (int iy = 0; iy < layers; iy++) {
                if (canceled.getAsBoolean() || Thread.currentThread().isInterrupted()) return null;
                table.values[DEPTH_OFFSET + column * layers + iy] =
                        original.depth().sampleValue(bx, minY + iy * stride, bz);
            }
        }
        if (canceled.getAsBoolean() || Thread.currentThread().isInterrupted()) return null;
        table.view = new Climate.Sampler(table.bound(0), table.bound(1), table.bound(2),
                table.bound(3), table.bound(4), table.bound(5));
        return table;
    }

    Climate.Sampler sampler() { return view; }

    boolean contains(int bx, int by, int bz) {
        long dx = (long) bx - x, dz = (long) bz - z, dy = (long) by - minY;
        return dx >= 0 && dx <= 12 && (dx & 3) == 0 && dz >= 0 && dz <= 12 && (dz & 3) == 0
                && dy >= 0 && dy % stride == 0 && dy / stride < layers;
    }

    private DensitySampler.Bound bound(int channel) {
        DensitySampler.Bound fallback = channel(original, channel);
        return new DensitySampler() {
            @Override public float sampleValue(SamplerContext context, int bx, int by, int bz) {
                if (!active || Thread.currentThread() != thread) {
                    throw new IllegalStateException("Column climate used outside its worker scope");
                }
                if (!contains(bx, by, bz)) return fallback.sampleValue(bx, by, bz);
                int column = ((bx - x) / 4) * 4 + (bz - z) / 4;
                return channel == 4 ? values[DEPTH_OFFSET + column * layers + (by - minY) / stride]
                        : values[(channel == 5 ? 4 : channel) * PLANE_POINTS + column];
            }
            @Override public void sampleVolume(SamplerContext context, DensityBuffer output, DensityVolume volume) {
                // Do not switch an escaped bulk call to the numerically distinct optimized bulk path.
                DensitySampler.sampleVolumeNaive(context, output, volume, this);
            }
        }.bind(fallback.context());
    }

    private static DensitySampler.Bound channel(Climate.Sampler sampler, int channel) {
        return switch (channel) {
            case 0 -> sampler.temperature();
            case 1 -> sampler.humidity();
            case 2 -> sampler.continentalness();
            case 3 -> sampler.erosion();
            case 4 -> sampler.depth();
            case 5 -> sampler.weirdness();
            default -> throw new IllegalArgumentException("channel");
        };
    }

    @Override public void close() {
        if (Thread.currentThread() != thread) throw new IllegalStateException("Column climate closed on another worker");
        active = false;
    }
}
