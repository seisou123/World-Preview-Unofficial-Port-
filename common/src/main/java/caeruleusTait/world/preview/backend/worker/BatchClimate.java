// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker;

import caeruleusTait.world.preview.backend.sampler.ChunkSampler;
import caeruleusTait.world.preview.backend.sampler.FullQuartSampler;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunctions;
import net.minecraft.world.level.levelgen.densityfunction.DfRewriteRule;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.generator.ConstantFunction;
import net.minecraft.world.level.levelgen.densityfunction.generator.GradientFunction;
import net.minecraft.world.level.levelgen.densityfunction.generator.NoiseFunction;
import net.minecraft.world.level.levelgen.densityfunction.generator.ShiftNoiseFunction;
import net.minecraft.world.level.levelgen.densityfunction.generator.SimpleDensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.BinaryFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.CacheFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.ClampFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.LerpFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.SplineFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.UnaryFunction;

import java.util.IdentityHashMap;
import java.util.function.BooleanSupplier;

/** One mutable vanilla sampler per executing biome batch, never shared by workers or worlds. */
final class BatchClimate implements AutoCloseable {
    private static final ThreadLocal<BatchClimate> CURRENT = new ThreadLocal<>();
    private final BatchClimate previous;
    private final SampleUtils owner;
    private final RandomState state;
    private Climate.Sampler cached;
    private boolean cachesEnabled;
    private boolean bindingFailed;
    private Boolean columnSupported;
    private NoiseGeneratorSettings columnSettings;
    private ColumnClimate column;

    BatchClimate(SampleUtils owner, RandomState state) {
        this.owner = owner;
        this.state = state;
        previous = CURRENT.get();
        CURRENT.set(this);
    }

    static boolean activeFor(SampleUtils owner) {
        final BatchClimate batch = CURRENT.get();
        return batch != null && batch.owner == owner;
    }

    static Climate.Sampler sampler(SampleUtils owner, BlockPos pos, Climate.Sampler fallback) {
        final BatchClimate batch = CURRENT.get();
        if (batch == null || batch.owner != owner || !packable(pos)) return fallback;
        batch.bind();
        if (batch.cached == null) batch.cached = fallback;
        return batch.column != null && batch.column.contains(pos.getX(), pos.getY(), pos.getZ())
                ? batch.column.sampler() : batch.cached;
    }

    private void bind() {
        if (cached != null || bindingFailed) return;
        try {
            cached = state.createClimateSampler(SamplerContext.builder().enableCaches().build());
            cachesEnabled = true;
        } catch (RuntimeException unavailable) {
            // Binding is optional; scalar sampling remains outside this catch.
            bindingFailed = true;
        }
    }

    /** Prepare floats only. The caller retains the original Y/X/Z biome lookup loop. */
    static ColumnScope openColumn(SampleUtils owner, ChunkSampler sampler, ChunkPos pos,
                                  int minY, int maxY, int stride, BooleanSupplier canceled) {
        BatchClimate batch = CURRENT.get();
        if (batch == null || batch.owner != owner || batch.column != null
                || sampler == null || sampler.getClass() != FullQuartSampler.class
                || stride <= 0 || (stride & 3) != 0 || (minY & 3) != 0 || maxY < minY) return null;
        long layers = ((long) maxY - minY) / stride + 1;
        long x = (long) pos.x() * 16, z = (long) pos.z() * 16;
        long lastY = minY + (layers - 1) * stride;
        if (layers < 2 || layers > 49 || minY < -2048 || lastY >= 2048
                || x < -33554432 || x + 12 >= 33554432 || z < -33554432 || z + 12 >= 33554432
                || canceled.getAsBoolean() || Thread.currentThread().isInterrupted()) return null;
        var settings = owner.noiseGeneratorSettings();
        if (settings == null || batch.state != owner.randomState()) return null;
        batch.bind();
        if (!batch.cachesEnabled) return null;
        if (batch.columnSupported == null) {
            // The graph, compiler products and enabled context are immutable for
            // this owner/batch. Inspect once, including unsupported graphs.
            batch.columnSettings = settings;
            batch.columnSupported = ColumnClimate.supports(settings.noiseRouter(), batch.state, batch.cached);
        }
        if (batch.columnSettings != settings || !batch.columnSupported) return null;
        ColumnClimate prepared = ColumnClimate.create(batch.cached, (int) x, (int) z, minY,
                (int) layers, stride, canceled);
        if (prepared == null) return null;
        batch.column = prepared;
        return new ColumnScope(batch, prepared);
    }

    static final class ColumnScope implements AutoCloseable {
        private final BatchClimate batch;
        private final ColumnClimate table;
        private ColumnScope(BatchClimate batch, ColumnClimate table) { this.batch = batch; this.table = table; }
        @Override public void close() {
            table.close();
            if (batch.column == table) batch.column = null;
        }
    }

    @Override public void close() {
        if (column != null) { column.close(); column = null; }
        if (previous == null) CURRENT.remove();
        else CURRENT.set(previous);
    }

    // SamplerContext keys scalar cells by BlockPos.asLong. Reject coordinates
    // that alias another point, including custom vertical ranges outside 12 bits.
    static boolean packable(BlockPos pos) {
        return pos.getY() >= -2048 && pos.getY() < 2048
                && pos.getX() >= -33554432 && pos.getX() < 33554432
                && pos.getZ() >= -33554432 && pos.getZ() < 33554432;
    }

    static boolean supports(BiomeSource source, ChunkGenerator generator, NoiseGeneratorSettings settings) {
        if (source == null || source.getClass() != MultiNoiseBiomeSource.class || generator == null
                || generator.getClass() != NoiseBasedChunkGenerator.class || settings == null
                || generator.getBiomeSource() != source) return false;
        var holder = ((NoiseBasedChunkGenerator) generator).generatorSettings();
        return holder.value() == settings && (holder.is(NoiseGeneratorSettings.OVERWORLD)
                || holder.is(NoiseGeneratorSettings.LARGE_BIOMES)) && supports(settings.noiseRouter());
    }

    static boolean supports(NoiseRouter router) {
        GraphCheck check = new GraphCheck();
        check.rewrite(router.temperature());
        check.rewrite(router.vegetation());
        check.rewrite(router.continents());
        check.rewrite(router.erosion());
        check.rewrite(router.depth());
        check.rewrite(router.ridges());
        return check.safe && check.hasCache;
    }

    /** Inspect the actual graph, not just the preset name. No coordinate remaps,
     * volume/interpolation nodes or unknown mod functions on the cached path. */
    private static final class GraphCheck implements DfRewriteRule {
        private final IdentityHashMap<DensityFunction, Boolean> seen = new IdentityHashMap<>();
        private boolean safe = true;
        private boolean hasCache;

        @Override public DensityFunction rewrite(DensityFunction f) {
            if (!safe || seen.put(f, Boolean.TRUE) != null) return f;
            if (f instanceof CacheFunction) hasCache = true;
            else if (!(f instanceof DensityFunctions.HolderHolder || f instanceof NoiseFunction
                    || f instanceof ShiftNoiseFunction.ShiftA || f instanceof ShiftNoiseFunction.ShiftB
                    || f instanceof ConstantFunction || f instanceof GradientFunction
                    || f instanceof SimpleDensityFunction || f instanceof BinaryFunction
                    || f instanceof UnaryFunction || f instanceof ClampFunction
                    || f instanceof LerpFunction || f instanceof SplineFunction)) {
                safe = false;
                return f;
            }
            f.rewriteChildren(this);
            return f;
        }
    }
}
