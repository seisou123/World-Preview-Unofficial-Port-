// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker;

import caeruleusTait.world.preview.backend.WorkManager;
import caeruleusTait.world.preview.backend.color.PreviewData;
import caeruleusTait.world.preview.backend.sampler.ChunkSampler;
import caeruleusTait.world.preview.backend.storage.PreviewStorage;
import caeruleusTait.world.preview.backend.terrain.SurfaceEstimateField;
import net.minecraft.core.BlockPos;
import net.minecraft.core.QuartPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;

import java.util.List;

/** Provisional height prefill. It neither completes nor blocks the later exact scan. */
public class SurfaceEstimateWorkUnit extends WorkUnit {
    private static final int ESTIMATE_LOD = 4;
    private static final ThreadLocal<CachedField> CACHED = new ThreadLocal<>();
    private record CachedField(SampleUtils utils, RandomState randomState, SurfaceEstimateField field) { }
    private final ChunkSampler sampler;
    private final int numChunks;

    public SurfaceEstimateWorkUnit(WorkManager manager, ChunkSampler sampler, SampleUtils utils,
                                    ChunkPos pos, int numChunks, PreviewData data) {
        super(manager, utils, pos, data, 0);
        this.sampler = sampler;
        this.numChunks = numChunks;
    }

    private static SurfaceEstimateField fieldFor(SampleUtils utils) {
        final NoiseGeneratorSettings settings = utils.noiseGeneratorSettings();
        final RandomState randomState = utils.randomState();
        if (settings == null || randomState == null) return null;
        final CachedField cached = CACHED.get();
        if (cached != null && cached.utils() == utils && cached.randomState() == randomState) return cached.field();
        // Resolve the scanner for each fill, not at cache construction: switching GPU off then
        // back on must not leave a CPU-only field latched for the rest of the session.
        SurfaceEstimateField field = new SurfaceEstimateField(randomState, settings, ESTIMATE_LOD,
                (x, z, width, height, stride, canceled) -> {
                    final var gpu = utils.gpuHeightScan();
                    return gpu == null ? null : gpu.trySurfaceEstimateGrid(x, z, width, height, stride, canceled);
                });
        CACHED.set(new CachedField(utils, randomState, field));
        return field;
    }

    @Override protected List<WorkResult> doWork() {
        final NoiseGeneratorSettings settings = sampleUtils.noiseGeneratorSettings();
        final SurfaceEstimateField field = fieldFor(sampleUtils);
        if (settings == null || field == null || field.isUnavailable()) return List.of();
        final WorkResult result = new WorkResult(this, QuartPos.fromBlock(0), primarySection,
                new BlockResultBuffer(numChunks * numChunks * 16), List.of());
        final NoiseSettings noise = settings.noiseSettings();
        final int minY = noise.minY();
        final int maxY = minY + noise.height() - 1;
        final int span = 16 * numChunks;
        final int stride = Math.max(1, sampler.blockStride());
        final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int bx = 0; bx < span; bx += stride) {
            for (int bz = 0; bz < span; bz += stride) {
                if (isCanceled()) {
                    markInterrupted();
                    return List.of();
                }
                final int x = chunkPos.getMinBlockX() + bx;
                final int z = chunkPos.getMinBlockZ() + bz;
                final float estimate = field.sampleBlock(x, z, this::isCanceled);
                if (!Float.isFinite(estimate)) continue;
                final int height = Math.max(minY, Math.min(maxY, Math.round(estimate) + 1));
                pos.set(x, height, z);
                sampler.expandRaw(pos, (short) height, result);
            }
        }
        if (isCanceled()) {
            markInterrupted();
            return List.of();
        }
        return List.of(result);
    }

    @Override public void markCompleted() { primarySection.markCompletedEstimate(chunkPos, sampler.level()); }
    @Override public boolean isCompleted() { return false; }
    @Override public boolean isSubstituteSampling() { return true; }
    @Override public long flags() { return PreviewStorage.FLAG_HEIGHT; }
    @Override public int coverageChunks() { return numChunks; }
}
