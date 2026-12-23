// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker;

import caeruleusTait.world.preview.WorldPreviewConfig;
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

import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * Fills a chunk's height column with the cheap surface estimate, so the
 * heightmap view and the noise-view terrain overlay show plausible relief
 * immediately instead of waiting for the exact Y scan, and the biome view's
 * hover/measure readouts get a height when no height layer is sampled.
 *
 * <p>Every value this unit writes is provisional.  Its completion mark goes to
 * {@code PreviewSection#markCompletedEstimate}, which the queue probe ignores,
 * so {@link HeightmapWorkUnit} still samples the chunk and overwrites all of
 * it.  Nothing here changes the exact result — the only observable difference
 * is that an intermediate frame has terrain shading where it used to be
 * empty.</p>
 *
 * <p>Sampling follows the same block lattice and the same {@code expandRaw}
 * fan-out as the exact unit, so an estimate and its replacement cover exactly
 * the same cells and the swap is pixel-for-pixel.</p>
 *
 * <h2>Field caching</h2>
 * {@link SurfaceEstimateField} is a plain mutable region cache, not
 * thread-safe, and a fresh instance per unit would refill a 512x512-block
 * region to answer a 64x64-block unit.  Each worker thread therefore keeps one
 * instance for the lifetime of its world: consecutive units of a batch are
 * adjacent, so the region is filled once and reused by the units that follow.
 * The cache is keyed on the {@link RandomState} identity, so a world or
 * generator switch on a pooled thread replaces it instead of leaking the old
 * world's terrain into the new one.
 */
public class SurfaceEstimateWorkUnit extends WorkUnit {

    /**
     * Sampling lattice spacing in quads for the normal tiers; 4 = one
     * estimate per 16 blocks.  The estimate is interpolated bilinearly, so
     * this smooths two noise cells together; measured against lod=1 it costs
     * ~0.8 blocks of mean error (against the bound's own ~12-block mean error
     * from the real surface) and cuts the region fill to a quarter.
     */
    private static final int ESTIMATE_LOD = 4;

    /**
     * Ultra samples one estimate per quart (4 blocks) instead of per 16
     * blocks.  The biome-view shading is the only consumer of this pass when
     * no exact height layer is sampled, and at 16 blocks its relief is a set
     * of broad blobs; the quart lattice matches what the renderer can show.
     * The region fill costs 16x the normal tier, so this is opt-in quality.
     */
    private static final int ESTIMATE_LOD_ULTRA = 1;

    private static final ThreadLocal<CachedField> CACHED = new ThreadLocal<>();

    private final ChunkSampler sampler;
    private final int numChunks;

    public SurfaceEstimateWorkUnit(
            WorkManager workManager,
            ChunkSampler sampler,
            SampleUtils sampleUtils,
            ChunkPos chunkPos,
            int numChunks,
            PreviewData previewData
    ) {
        super(workManager, sampleUtils, chunkPos, previewData, 0);
        this.sampler = sampler;
        this.numChunks = numChunks;
    }

    /** Per-thread field, rebuilt when the world or the requested lattice changes. */
    private record CachedField(RandomState randomState, int lod, SurfaceEstimateField field) {
    }

    private int estimateLod() {
        final WorldPreviewConfig config = workManager.config();
        return config.biomeTerrainShading && config.biomeTerrainShadingQuality >= 3
                ? ESTIMATE_LOD_ULTRA : ESTIMATE_LOD;
    }

    private static @Nullable SurfaceEstimateField fieldFor(SampleUtils utils, int lod) {
        final NoiseGeneratorSettings settings = utils.noiseGeneratorSettings();
        final RandomState randomState = utils.randomState();
        if (settings == null || randomState == null) {
            return null;
        }
        final CachedField cached = CACHED.get();
        if (cached != null && cached.randomState() == randomState && cached.lod() == lod) {
            return cached.field();
        }
        final SurfaceEstimateField field = new SurfaceEstimateField(randomState, settings, lod,
                (x, z, width, height, stride, canceled) -> {
                    final var gpu = utils.gpuHeightScan();
                    return gpu == null ? null : gpu.trySurfaceEstimateGrid(x, z, width, height, stride, canceled);
                });
        CACHED.set(new CachedField(randomState, lod, field));
        return field;
    }

    @Override
    protected List<WorkResult> doWork() {
        final NoiseGeneratorSettings settings = sampleUtils.noiseGeneratorSettings();
        if (settings == null) {
            return List.of();
        }
        final SurfaceEstimateField field = fieldFor(sampleUtils, estimateLod());
        if (field == null || field.isUnavailable()) {
            // No usable estimate in this dimension (the nether's shared
            // router fills the surface slot with zero): write nothing, so the
            // renderer keeps treating these columns as unsampled and the exact
            // scan decides them.
            return List.of();
        }

        final WorkResult result = new WorkResult(
                this, QuartPos.fromBlock(0), primarySection,
                new BlockResultBuffer(numChunks * numChunks * 16), List.of());

        final int minBlockX = chunkPos.getMinBlockX();
        final int minBlockZ = chunkPos.getMinBlockZ();
        final int spanBlocks = 16 * numChunks;
        final int stride = Math.max(1, sampler.blockStride());
        final NoiseSettings noise = settings.noiseSettings();
        final int minY = noise.minY();
        final int maxY = noise.minY() + noise.height() - 1;
        final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();

        for (int bx = 0; bx < spanBlocks; bx += stride) {
            if (isCanceled()) {
                markInterrupted();
                return List.of();
            }
            for (int bz = 0; bz < spanBlocks; bz += stride) {
                final int blockX = minBlockX + bx;
                final int blockZ = minBlockZ + bz;
                final float estimate = field.sampleBlock(blockX, blockZ, this::isCanceled);
                if (isCanceled()) {
                    markInterrupted();
                    return List.of();
                }
                if (Float.isNaN(estimate)) {
                    continue;
                }
                // Stored heights are "first solid block + 1" (see
                // HeightmapWorkUnit), clamped to this dimension's noise grid.
                int height = Math.round(estimate) + 1;
                if (height < minY) {
                    height = minY;
                } else if (height > maxY) {
                    height = maxY;
                }
                pos.set(blockX, height, blockZ);
                sampler.expandRaw(pos, (short) height, result);
            }
        }

        return List.of(result);
    }

    /**
     * Estimate completions must not reach {@link caeruleusTait.world.preview.backend.storage.PreviewSection#markCompleted}:
     * the exact scan would then skip the chunk and the estimate would become
     * permanent.
     */
    @Override
    public void markCompleted() {
        // Record the lattice density too: a later, finer viewport queue must
        // not mistake a drag-tier SINGLE estimate for a FULL one and skip the
        // re-estimate.
        primarySection.markCompletedEstimate(chunkPos, sampler.level());
    }

    /** Never treat an estimated chunk as done: the queue probe must re-issue it. */
    @Override
    public boolean isCompleted() {
        return false;
    }

    /**
     * Excludes this unit from the in-flight set, so the exact height pass
     * queued right after it still sees these chunks as unsampled and samples
     * them.
     */
    @Override
    public boolean isSubstituteSampling() {
        return true;
    }

    @Override
    public long flags() {
        return PreviewStorage.FLAG_HEIGHT;
    }

    @Override
    public int coverageChunks() {
        return numChunks;
    }
}