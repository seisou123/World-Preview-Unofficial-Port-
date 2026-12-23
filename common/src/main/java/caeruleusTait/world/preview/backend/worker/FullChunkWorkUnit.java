// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker;

import caeruleusTait.world.preview.backend.WorkManager;
import caeruleusTait.world.preview.backend.color.PreviewData;
import caeruleusTait.world.preview.backend.sampler.ChunkSampler;
import caeruleusTait.world.preview.backend.sampler.FullQuartSampler;
import caeruleusTait.world.preview.backend.sampler.QuarterQuartSampler;
import caeruleusTait.world.preview.backend.sampler.RefineFullSampler;
import caeruleusTait.world.preview.backend.sampler.RefineQuarterSampler;
import caeruleusTait.world.preview.backend.sampler.SingleQuartSampler;
import caeruleusTait.world.preview.backend.storage.PreviewStorage;
import net.minecraft.core.BlockPos;
import net.minecraft.core.QuartPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;

import java.util.ArrayList;
import java.util.List;

public class FullChunkWorkUnit extends WorkUnit {
    private final ChunkSampler sampler;
    private final int yMin;
    private final int yMax;
    private final int yStride;

    public FullChunkWorkUnit(WorkManager workManager, ChunkSampler sampler, ChunkPos pos, SampleUtils sampleUtils, PreviewData previewData, int yMin, int yMax, int yStride) {
        super(workManager, sampleUtils, pos, previewData, 0);
        this.sampler = sampler;
        this.yMin = yMin;
        this.yMax = yMax;
        this.yStride = yStride;
    }

    @Override
    protected List<WorkResult> doWork() {
        // Only an already-open compatible biome batch can prepare a table.
        // Keep both consumers (and their Y/X/Z biome lookup/cancellation order)
        // unchanged; this scope merely supplies precomputed scalar floats.
        try (var column = BatchClimate.openColumn(sampleUtils, sampler, chunkPos,
                yMin, yMax, yStride, this::isCanceled)) {
            if (sampleUtils.hasRawNoiseInfo()) {
                return doRawNoiseWork();
            } else {
                return doNormalWork();
            }
        }
    }

    private record ClimateBatch(List<List<BlockPos>> levels, SampleUtils.BiomeResult[] results) {}

    private ClimateBatch sampleClimateBatch() {
        // Only fixed-count built-in samplers can be admitted before allocating
        // all layers. Unknown samplers retain the original scalar path rather
        // than guessing their point count from stride or collecting to find out.
        int perLayer = pointsPerLayer(sampler);
        long layers = yStride > 0 && yMax >= yMin ? ((long) yMax - yMin) / yStride + 1 : 0;
        long count = layers * perLayer;
        if (perLayer < 0 || count < SampleUtils.MIN_CLIMATE_BATCH_POINTS
                || count > caeruleusTait.world.preview.backend.worker.gpu.GpuClimateSampler26.MAX_POINTS
                || !caeruleusTait.world.preview.backend.worker.gpu.GpuPolicy.enabled()) return null;
        // The cached CPU path wins for a normal 48/49-layer column. Decide before
        // collecting all layers or initializing a Vulkan climate kernel. Other
        // graphs and larger columns retain the existing dispatch policy.
        if (count <= 784 && BatchClimate.activeFor(sampleUtils)) return null;
        final List<List<BlockPos>> levels = new ArrayList<>((int) layers);
        final List<BlockPos> points = new ArrayList<>((int) count);
        for (int y = yMin; y <= yMax; y += yStride) {
            if (isCanceled()) return new ClimateBatch(levels, null);
            var level = sampler.blocksForChunk(chunkPos, y);
            levels.add(level);
            points.addAll(level);
        }
        return new ClimateBatch(levels, sampleUtils.doSampleAll(points, this::isCanceled));
    }

    /** Counts are exact only for these implementations, not their subclasses. */
    private static int pointsPerLayer(ChunkSampler sampler) {
        Class<?> type = sampler.getClass();
        if (type == FullQuartSampler.class) return 16;
        if (type == QuarterQuartSampler.class) return 4;
        if (type == SingleQuartSampler.class) return 1;
        if (type == RefineFullSampler.class) return 12;
        if (type == RefineQuarterSampler.class) return 3;
        return -1;
    }

    private List<WorkResult> doRawNoiseWork() {
        final ClimateBatch batch = sampleClimateBatch();
        int levelIndex = 0, sampleIndex = 0;
        List<WorkResult> results = new ArrayList<>((((yMax - yMin) / yStride) + 1) * 7);
        for (int y = yMin; y <= yMax; y += yStride) {
            if (isCanceled()) {
                markInterrupted();
                break;
            }
            WorkResult res             = new WorkResult(this, QuartPos.fromBlock(y), y == this.y ? primarySection : storage.section4(chunkPos, y, flags()),    new BlockResultBuffer(16), List.of());
            WorkResult temperature     = new WorkResult(this, QuartPos.fromBlock(y), storage.section4(chunkPos, y, PreviewStorage.FLAG_NOISE_TEMPERATURE),     new BlockResultBuffer(16), List.of());
            WorkResult humidity        = new WorkResult(this, QuartPos.fromBlock(y), storage.section4(chunkPos, y, PreviewStorage.FLAG_NOISE_HUMIDITY),        new BlockResultBuffer(16), List.of());
            WorkResult continentalness = new WorkResult(this, QuartPos.fromBlock(y), storage.section4(chunkPos, y, PreviewStorage.FLAG_NOISE_CONTINENTALNESS), new BlockResultBuffer(16), List.of());
            WorkResult erosion         = new WorkResult(this, QuartPos.fromBlock(y), storage.section4(chunkPos, y, PreviewStorage.FLAG_NOISE_EROSION),         new BlockResultBuffer(16), List.of());
            WorkResult depth           = new WorkResult(this, QuartPos.fromBlock(y), storage.section4(chunkPos, y, PreviewStorage.FLAG_NOISE_DEPTH),           new BlockResultBuffer(16), List.of());
            WorkResult weirdness       = new WorkResult(this, QuartPos.fromBlock(y), storage.section4(chunkPos, y, PreviewStorage.FLAG_NOISE_WEIRDNESS),       new BlockResultBuffer(16), List.of());
            List<BlockPos> level = batch == null ? sampler.blocksForChunk(chunkPos, y) : batch.levels().get(levelIndex++);
            for (BlockPos p : level) {
                if (isCanceled()) {
                    markInterrupted();
                    break;
                }
                final var sample = batch == null || batch.results() == null ? sampleUtils.doSample(p) : batch.results()[sampleIndex++];
                sampler.expandRaw(p, biomeIdFrom(sample.biome()), res);
                if(sample.noiseResult() != null) {
                    sampler.expandRaw(p, sample.noiseResult()[0], temperature);
                    sampler.expandRaw(p, sample.noiseResult()[1], humidity);
                    sampler.expandRaw(p, sample.noiseResult()[2], continentalness);
                    sampler.expandRaw(p, sample.noiseResult()[3], erosion);
                    sampler.expandRaw(p, sample.noiseResult()[4], depth);
                    sampler.expandRaw(p, sample.noiseResult()[5], weirdness);
                }
            }
            results.add(res);
            results.add(temperature);
            results.add(humidity);
            results.add(continentalness);
            results.add(erosion);
            results.add(depth);
            results.add(weirdness);
        }
        return results;
    }

    private List<WorkResult> doNormalWork() {
        List<WorkResult> results = new ArrayList<>(((yMax - yMin) / yStride) + 1);
        for (int y = yMin; y <= yMax; y += yStride) {
            if (isCanceled()) {
                markInterrupted();
                break;
            }
            WorkResult res = new WorkResult(
                    this,
                    QuartPos.fromBlock(y),
                    y == this.y ? primarySection : storage.section4(chunkPos, y, flags()),
                    new BlockResultBuffer(16),
                    List.of()
            );
            for (BlockPos p : sampler.blocksForChunk(chunkPos, y)) {
                if (isCanceled()) {
                    markInterrupted();
                    break;
                }
                final var sample = sampleUtils.doSample(p);
                sampler.expandRaw(p, biomeIdFrom(sample.biome()), res);
            }
            results.add(res);
        }
        return results;
    }

    @Override
    public long flags() {
        return PreviewStorage.FLAG_BIOME;
    }

}
