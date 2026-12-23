package caeruleusTait.world.preview.backend.analysis;

import caeruleusTait.world.preview.backend.color.BiomeIdLookup;
import caeruleusTait.world.preview.backend.color.PreviewData;
import caeruleusTait.world.preview.backend.storage.PreviewStorage;
import caeruleusTait.world.preview.backend.worker.RegionWorkUnit;
import caeruleusTait.world.preview.backend.worker.SampleUtils;
import caeruleusTait.world.preview.domain.session.Session;
import caeruleusTait.world.preview.domain.session.SessionCheckpoint;
import caeruleusTait.world.preview.domain.session.SessionState;
import caeruleusTait.world.preview.domain.task.TaskProgress;
import caeruleusTait.world.preview.domain.task.TaskScheduler;
import caeruleusTait.world.preview.domain.task.TaskState;
import net.minecraft.core.BlockPos;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Owns one cancellable region analysis task and its immutable snapshots.
 *
 * <p>Now extends {@link Session} for unified lifecycle management. The
 * internal {@link AnalysisStatus} from the scheduler is synchronized to
 * the {@link SessionState} whenever the task status changes.
 */
public final class AnalysisSession extends Session {
    private static final java.util.concurrent.ExecutorService RESOURCE_CLEANUP =
            java.util.concurrent.Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "world-preview-analysis-cleanup");
                thread.setDaemon(true);
                return thread;
            });

    @FunctionalInterface
    public interface Sampler {
        Sample sample(int x, int z, int y) throws Exception;
    }

    public record Sample(short biome, short height, short[] noise, Short intersection) {
        public Sample(short biome, short height) {
            this(biome, height, null, null);
        }

        public Sample(short biome, short height, short[] noise) {
            this(biome, height, noise, null);
        }

        public Sample {
            noise = noise == null ? null : noise.clone();
        }

        @Override
        public short[] noise() {
            return noise == null ? null : noise.clone();
        }
    }

    private final AnalysisRequest request;
    private final TaskScheduler scheduler;
    private final PreviewStorage storage;
    private final MetricAggregator metrics;
    private final ProfileAnalyzer profileAnalyzer;
    private final Sampler sampler;
    private final AutoCloseable ownedResource;
    private final boolean ownsResource;
    private final long totalUnits;
    private final AtomicReference<TaskScheduler.TaskHandle> task = new AtomicReference<>();
    private volatile boolean closed;
    private volatile boolean started;
    private volatile long runEpoch;

    // Result lineage: the worldgen epoch + identity short key that this session
    // was created under. A mismatch against the live WorkManager epoch marks
    // every result of this session as stale; consumers must refuse to publish,
    // export or apply them into a new world.
    private volatile long originEpoch = -1L;
    private volatile String originIdentityKey;

    public AnalysisSession(AnalysisRequest request, TaskScheduler scheduler,
                           PreviewStorage storage, Sampler sampler) {
        this(request, scheduler, storage, sampler, null, false, null);
    }

    public AnalysisSession(AnalysisRequest request, TaskScheduler scheduler,
                           PreviewStorage storage, Sampler sampler, AutoCloseable ownedResource) {
        this(request, scheduler, storage, sampler, ownedResource, ownedResource != null, null);
    }

    private AnalysisSession(AnalysisRequest request, TaskScheduler scheduler,
                            PreviewStorage storage, Sampler sampler,
                            AutoCloseable ownedResource, boolean ownsResource,
                            @org.jetbrains.annotations.Nullable Integer seaLevel) {
        super(UUID.randomUUID().toString(), "analysis", null);
        this.request = Objects.requireNonNull(request, "request");
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.storage = Objects.requireNonNull(storage, "storage");
        this.sampler = Objects.requireNonNull(sampler, "sampler");
        this.ownedResource = ownedResource;
        this.ownsResource = ownsResource && ownedResource != null;
        this.totalUnits = count(request);
        this.metrics = new MetricAggregator(totalUnits * rowWidth(request), request.sampleStep());
        this.metrics.setSeaLevel(seaLevel);
        this.profileAnalyzer = new ProfileAnalyzer((x, z, y) -> {
            short biome = storage.getRawData4(
                    net.minecraft.core.QuartPos.fromBlock(x),
                    net.minecraft.core.QuartPos.fromBlock(y),
                    net.minecraft.core.QuartPos.fromBlock(z),
                    PreviewStorage.FLAG_BIOME);
            short height = storage.getRawData4(
                    net.minecraft.core.QuartPos.fromBlock(x), 0,
                    net.minecraft.core.QuartPos.fromBlock(z), PreviewStorage.FLAG_HEIGHT);
            return new ProfileAnalyzer.Sample(biome, height);
        });
    }

    public AnalysisSession(AnalysisRequest request, WorldgenContext context,
                           TaskScheduler scheduler, PreviewStorage storage,
                           PreviewData previewData) throws java.io.IOException {
        // Do not own the live-preview WorldgenContext; WorkManager owns it.
        this(request, context, scheduler, storage, previewData, false);
    }

    public AnalysisSession(AnalysisRequest request, WorldgenContext context,
                           TaskScheduler scheduler, PreviewStorage storage,
                           PreviewData previewData, boolean ownsContext) throws java.io.IOException {
        this(request, context, scheduler, storage, previewData, ownsContext, null);
    }

    /**
     * @param facts optional read-only source of already-sampled biome/height
     *              facts (typically the live preview storage). When a fact is
     *              present for a sample position the sampler reuses it instead
     *              of recomputing worldgen. Never written to.
     */
    public AnalysisSession(AnalysisRequest request, WorldgenContext context,
                           TaskScheduler scheduler, PreviewStorage storage,
                           PreviewData previewData, boolean ownsContext,
                           @org.jetbrains.annotations.Nullable PreviewStorage facts) throws java.io.IOException {
        this(request, scheduler, storage, createContextSampler(request, context,
                Objects.requireNonNull(previewData, "previewData"), facts), ownsContext ? context : null, ownsContext,
                deriveSeaLevel(context));
    }

    /**
     * Derives the sea level used for water-share accounting from a worldgen
     * context. Returns {@code null} when it cannot be determined (non-noise
     * generators, degenerate dimensions, adapter failures) so the aggregator
     * simply disables water counting instead of failing the session.
     */
    public static @org.jetbrains.annotations.Nullable Integer deriveSeaLevel(WorldgenContext context) {
        try {
            int sea = context.chunkGenerator().getSeaLevel();
            int minY = context.dimensionType().minY();
            return sea > minY + 1 ? sea : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * True when the live preview batches all vertical levels into one work
     * unit anchored at y=0, which is also the layer that mode stores its
     * completion bits on; the facts probes must read the same layer the queue
     * probe uses.  Mirrors the headless-safe global-config fallback of the
     * storage layer: without a mod instance the default (per-layer completion)
     * applies.
     */
    private static boolean fullVerticalBatching() {
        final caeruleusTait.world.preview.WorldPreview preview = caeruleusTait.world.preview.WorldPreview.get();
        return preview != null && preview.cfg() != null && preview.cfg().buildFullVertChunk;
    }

    private static Sampler createContextSampler(AnalysisRequest request, WorldgenContext context,
                                                PreviewData previewData,
                                                @org.jetbrains.annotations.Nullable PreviewStorage facts) {
        // Reuse SampleUtils across samples on the same worker call chain, and keep BlockPos
        // allocations to one mutable instance to cut GC pressure on large analyses.
        return (x, z, y) -> {
            short biome = Short.MIN_VALUE;
            short height = Short.MIN_VALUE;
            // Fast path: reuse facts already sampled by the live preview (same
            // seed & dimension). Biome/height are stored per quart, which is
            // exactly the resolution worldgen defines them at, so any block
            // coordinate inside the quart maps to the same value.
            //
            // The reuse requires a FULL-RESOLUTION completion: a chunk the
            // drag tier filled with its 4x4-quart coarse sampler reports a
            // real-but-coarse value here, and accepting it would quantize the
            // analysis metrics.  isChunkSampledFine excludes coarse-touched
            // chunks, so such a chunk re-samples through the worldgen context
            // instead.  The completion probe is per-chunk while the value read
            // is per-quart, which is sound: the fine sampler writes all
            // sixteen quarts of a chunk before the chunk is marked complete.
            // The biome completion bits live on the layer the biome units
            // anchored at: y=0 under full-vertical batching, the sample's own
            // y otherwise (same split as the terrain-export probe).
            if (facts != null) {
                final int quartX = net.minecraft.core.QuartPos.fromBlock(x);
                final int quartZ = net.minecraft.core.QuartPos.fromBlock(z);
                final int quartY = net.minecraft.core.QuartPos.fromBlock(y);
                final int completionQuartY = fullVerticalBatching() ? 0 : quartY;
                if (facts.isChunkSampledFine(quartX, completionQuartY, quartZ, PreviewStorage.FLAG_BIOME)) {
                    biome = facts.getRawData4(quartX, quartY, quartZ, PreviewStorage.FLAG_BIOME);
                }
                if (request.includeHeight()
                        && facts.isChunkSampledFine(quartX, 0, quartZ, PreviewStorage.FLAG_HEIGHT)) {
                    height = facts.getRawData4(quartX, 0, quartZ, PreviewStorage.FLAG_HEIGHT);
                }
            }

            SampleUtils utils = null;
            boolean needBiome = biome == Short.MIN_VALUE;
            boolean needHeight = request.includeHeight() && height == Short.MIN_VALUE;
            boolean needIntersection = request.includeIntersections();
            if (needBiome || needHeight || needIntersection) {
                utils = context.createSampleUtils();
            }
            Short intersection = null;
            short[] noise = null;
            if (utils != null) {
                BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos(x, y, z);
                if (needBiome) {
                    SampleUtils.BiomeResult result = utils.doSample(pos);
                    biome = BiomeIdLookup.idFrom(previewData, result.biome());
                    noise = result.noiseResult();
                }
                if (needHeight) {
                    height = utils.doHeightSlow(pos.set(x, 0, z));
                }
                if (needIntersection) {
                    intersection = (short) utils.doIntersectionsSlow(pos.set(x, 0, z))
                            .getBlock(request.y())
                            .getMapColor(null, pos.set(x, request.y(), z)).id;
                }
            } else if (needBiome) {
                // Unreachable: needBiome implies utils != null.
                throw new IllegalStateException("missing biome sample without sampler");
            }
            return new Sample(biome, height, noise, intersection);
        };
    }

    public AnalysisRequest request() {
        return request;
    }

    /** Attaches result lineage (worldgen epoch + identity short key). */
    public void attachOrigin(long epoch, String identityKey) {
        this.originEpoch = epoch;
        this.originIdentityKey = identityKey;
    }

    /** The worldgen epoch this session was created under, or -1 when unknown. */
    public long originEpoch() {
        return originEpoch;
    }

    /** Short identity key of the worldgen context this session was created under, or null. */
    public String originIdentityKey() {
        return originIdentityKey;
    }

    /** True when this session's results belong to a worldgen context that no longer exists. */
    public boolean isStale(long currentEpoch) {
        return originEpoch >= 0 && originEpoch != currentEpoch;
    }

    public synchronized AnalysisProgress progress() {
        TaskScheduler.TaskHandle handle = task.get();
        if (handle == null) {
            synchronized (metrics) {
                AnalysisStatus status = started ? AnalysisStatus.CANCELLED : AnalysisStatus.QUEUED;
                String stage = started ? "cancelled" : "not started";
                return new AnalysisProgress(status, 0, totalUnits,
                        metrics.presentSampleCount(), totalUnits, stage, null);
            }
        }
        TaskState state = scheduler.stateOf(handle);
        TaskProgress schedulerProgress = scheduler.snapshot(handle);
        AnalysisStatus status = toAnalysisStatus(state);
        // Sync session state with scheduler status
        syncSessionState(status);
        synchronized (metrics) {
            return new AnalysisProgress(status, schedulerProgress.completedUnits(),
                    schedulerProgress.totalUnits(), metrics.presentSampleCount(),
                    Math.max(0, totalUnits - schedulerProgress.completedUnits()),
                    schedulerProgress.stage(), scheduler.errorOf(handle));
        }
    }

    public RegionMetrics result() {
        synchronized (metrics) {
            return metrics.snapshot();
        }
    }

    /**
     * Cheap check for "has data worth exporting" — avoids building a full
     * {@link RegionMetrics} snapshot when the caller only needs this test
     * (the analysis screen polls it every tick to enable the export button).
     */
    public boolean hasExportableData() {
        synchronized (metrics) {
            return metrics.hasExportableData();
        }
    }

    public ProfileResult profile(ProfileRequest request) {
        return profileAnalyzer.analyze(request);
    }

    @Override
    public synchronized void start() {
        ensureOpen();
        if (closed) throw new IllegalStateException("session is closed");
        TaskScheduler.TaskHandle existing = task.get();
        if (existing != null && !scheduler.stateOf(existing).isTerminal()) return;
        final long epoch;
        synchronized (metrics) {
            // Cancel is cooperative: a previous sampler can still return after
            // its task became terminal. Reset and publication share this lock.
            epoch = ++runEpoch;
            if (started) metrics.reset();
        }
        task.set(null);
        started = true;
        final RegionWorkUnit work = new RegionWorkUnit(request, storage, metrics, sampler,
                () -> !closed && runEpoch == epoch);
        TaskScheduler.TaskHandle handle = scheduler.submit(totalUnits, work::run);
        task.set(handle);
        // Hooks may cancel or close reentrantly. Publish the handle first so
        // those operations act on this run rather than an unsubmitted placeholder.
        setStateDirect(SessionState.RUNNING);
    }

    @Override
    public synchronized void pause() {
        TaskScheduler.TaskHandle handle = task.get();
        if (handle == null) return; // never started: nothing to pause, stay QUEUED
        scheduler.pause(handle);
        syncSessionState(toAnalysisStatus(scheduler.stateOf(handle)));
    }

    @Override
    public synchronized void resume() {
        TaskScheduler.TaskHandle handle = task.get();
        if (handle == null) return;
        scheduler.resume(handle);
        syncSessionState(toAnalysisStatus(scheduler.stateOf(handle)));
    }

    @Override
    public synchronized void cancel() {
        TaskScheduler.TaskHandle handle = task.get();
        if (handle != null) {
            scheduler.cancel(handle);
            syncSessionState(toAnalysisStatus(scheduler.stateOf(handle)));
        } else {
            // No task yet, but mark session as no longer "queued/not started".
            started = true;
            setStateDirect(SessionState.CANCELLED);
        }
    }

    public boolean isRunning() {
        TaskScheduler.TaskHandle handle = task.get();
        if (handle == null) return false;
        TaskState status = scheduler.stateOf(handle);
        return status == TaskState.RUNNING
                || status == TaskState.QUEUED
                || status == TaskState.PENDING_START
                || status == TaskState.PAUSED;
    }

    private static AnalysisStatus toAnalysisStatus(TaskState state) {
        return switch (state) {
            case QUEUED, PENDING_START -> AnalysisStatus.QUEUED;
            case RUNNING -> AnalysisStatus.RUNNING;
            case PAUSED -> AnalysisStatus.PAUSED;
            case COMPLETED -> AnalysisStatus.COMPLETED;
            case CANCELLED -> AnalysisStatus.CANCELLED;
            case FAILED -> AnalysisStatus.FAILED;
        };
    }

    /**
     * Synchronizes the Session state with the TaskScheduler status.
     */
    private void syncSessionState(AnalysisStatus analysisStatus) {
        SessionState sessionState = switch (analysisStatus) {
            case QUEUED, RUNNING -> SessionState.RUNNING;
            case PAUSED -> SessionState.PAUSED;
            case COMPLETED -> SessionState.COMPLETED;
            case CANCELLED -> SessionState.CANCELLED;
            case FAILED -> SessionState.FAILED;
        };
        if (state() != sessionState) {
            setStateDirect(sessionState);
        }
    }

    @Override
    public SessionCheckpoint checkpoint() {
        AnalysisProgress p = progress();
        return new SessionCheckpoint(
                id(),
                state(),
                p.completedUnits(),
                p.totalUnits(),
                p.stage(),
                p.error() != null ? java.util.List.of(p.error()) : java.util.List.of(),
                System.currentTimeMillis()
        );
    }

    @Override
    public void close() {
        synchronized (this) {
            if (closed) return;
            synchronized (metrics) {
                closed = true;
                ++runEpoch;
            }
            cancel();
        }
        // A cancelled task may still be returning from worldgen. Close its
        // owned context only after the actual workers drain, without blocking UI.
        scheduler.closeAsync().thenRunAsync(() -> {
            if (ownsResource && ownedResource != null) {
                try {
                    ownedResource.close();
                } catch (Exception ignored) {
                    // Resource cleanup must not prevent the other close callbacks.
                }
            }
        }, RESOURCE_CLEANUP);
        super.close();
    }

    PreviewStorage storage() {
        return storage;
    }

    private static long count(AnalysisRequest request) {
        return coordinateCount(request.region().minZ(), request.region().maxZ(), request.sampleStep());
    }

    private static long rowWidth(AnalysisRequest request) {
        return coordinateCount(request.region().minX(), request.region().maxX(), request.sampleStep());
    }

    private static long coordinateCount(int min, int max, int step) {
        return RegionWorkUnit.coordinateCount(min, max, step);
    }
}
