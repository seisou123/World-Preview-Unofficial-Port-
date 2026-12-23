// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend;

import caeruleusTait.world.preview.RenderSettings;
import caeruleusTait.world.preview.WorldPreview;
import caeruleusTait.world.preview.WorldPreviewConfig;
import caeruleusTait.world.preview.backend.analysis.AnalysisRequest;
import caeruleusTait.world.preview.backend.analysis.AnalysisSession;
import caeruleusTait.world.preview.backend.analysis.Region;
import caeruleusTait.world.preview.backend.analysis.WorldgenContext;
import caeruleusTait.world.preview.backend.runtime.PreviewRuntimeCache;
import caeruleusTait.world.preview.domain.task.TaskScheduler;
import caeruleusTait.world.preview.backend.color.PreviewData;
import caeruleusTait.world.preview.backend.sampler.ChunkSampler;
import caeruleusTait.world.preview.backend.sampler.FullQuartSampler;
import caeruleusTait.world.preview.backend.sampler.QuarterQuartSampler;
import caeruleusTait.world.preview.backend.sampler.RefineFullSampler;
import caeruleusTait.world.preview.backend.sampler.RefineQuarterSampler;
import caeruleusTait.world.preview.backend.sampler.SingleQuartSampler;
import caeruleusTait.world.preview.backend.storage.PreviewSection;
import caeruleusTait.world.preview.backend.storage.PreviewStorage;
import caeruleusTait.world.preview.backend.storage.PreviewStorageCacheManager;
import caeruleusTait.world.preview.backend.terrain.SurfaceEstimateField;
import caeruleusTait.world.preview.backend.worker.*;
import caeruleusTait.world.preview.backend.worker.gpu.GpuPolicy;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.LayeredRegistryAccess;
import net.minecraft.core.QuartPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.RegistryLayer;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.WorldOptions;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.net.Proxy;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;

import static caeruleusTait.world.preview.WorldPreview.LOGGER;

public class WorkManager {
    public static final int Y_BLOCK_SHIFT = 3;
    public static final int Y_BLOCK_STRIDE = 1 << Y_BLOCK_SHIFT;
    /** Chunks per SurfaceEstimateField region side (128 quarts = 32 chunks). */
    private static final int ESTIMATE_REGION_CHUNKS = SurfaceEstimateField.REGION_QUARTS / 4;


    /**
     * Set on the constructing thread while {@link SampleUtils} builds dummy/real preview
     * sampling infrastructure, so invasive mixins can run before {@link #isSetup()} is true.
     * Cleared in a finally block after construction finishes.
     */
    public static final ThreadLocal<Boolean> PREVIEW_GENERATION = ThreadLocal.withInitial(() -> false);

    /**
     * Whether invasive preview mixins should apply on the current thread / world-gen path.
     * True during SampleUtils construction or while the live preview WorkManager is set up.
     */
    public static boolean isPreviewGeneration() {
        if (Boolean.TRUE.equals(PREVIEW_GENERATION.get())) {
            return true;
        }
        WorldPreview preview = WorldPreview.get();
        return preview != null && preview.workManager().isSetup();
    }

    private final Object completedSynchro = new Object();

    private WorldOptions worldOptions;
    private LevelStem levelStem;
    private DimensionType dimensionType;
    private ChunkGenerator chunkGenerator;
    private BiomeSource biomeSource;
    // Volatile: the current sampling tier (see SamplingTier) as ONE immutable
    // snapshot, swapped on the render thread (drag edges, analysis entry,
    // worldgen rebuild) while queue-thread factories read it.  A single
    // volatile read binds a work unit's sampler and its coarse classification
    // to the same snapshot, so a drag edge can never tear the pair apart.
    private volatile SamplingTier samplingTier = null;

    /**
     * Immutable sampling-tier snapshot: the sampler a new work unit must use,
     * the fallback sampler for chunks that lack the refinement's prerequisite,
     * the lattice density of the tier, whether this tier reaches the
     * configured (target) sampler, and the tier epoch the unit freezes so its
     * batch is discarded if the tier moves before the results are applied.
     */
    private record SamplingTier(
            ChunkSampler sampler,
            ChunkSampler fallbackSampler,
            FillLevel prerequisite,
            FillLevel level,
            boolean finalStage,
            long epoch
    ) {
        /** True when this tier refines a coarser lattice and thus needs a fallback. */
        boolean isRefinement() {
            return fallbackSampler != null;
        }
    }

    /** Sampler the current world at the current zoom uses when no fill is running. */
    private ChunkSampler configuredSampler() {
        return renderSettings.samplerType.create(renderSettings.quartStride());
    }

    /** Lattice density of the configured sampler: the target of every staged fill. */
    public FillLevel targetFillLevel() {
        return configuredSampler().level();
    }

    /**
     * Sampler for a fill stage.  {@code refinement} samples only the lattice
     * points the previous (coarser) stage left out; the plain variant samples
     * the whole lattice of that density.
     */
    private static ChunkSampler samplerFor(FillLevel level, boolean refinement) {
        return switch (level) {
            case SINGLE -> new SingleQuartSampler();
            case QUARTER -> refinement ? new RefineQuarterSampler() : new QuarterQuartSampler();
            case FULL -> refinement ? new RefineFullSampler() : new FullQuartSampler();
        };
    }

    /** Completion a queue pass at this tier must demand before skipping a chunk. */
    private static FillLevel requiredLevel(SamplingTier tier) {
        return tier.finalStage() ? FillLevel.FULL : tier.level();
    }
    // Volatile: nulled by cancel() on the render thread while the queue thread
    // (queueForLevel's storage probe) and worker threads may still read it.
    private volatile SampleUtils sampleUtils;
    private WorldgenContext worldgenContext;
    private final Object runtimeSetupLock = new Object();
    private volatile PreviewRuntimeCache.Setup activeRuntimeSetup;

    private PreviewData previewData;
    /**
     * Identity cache from preview biome holders to their biome2Id ids for the
     * current previewData. Holder.Reference uses identity equals (registry
     * singletons), so this is a pure lookup accelerator: it is rebuilt
     * whenever the worldgen state changes and never shares entries across
     * previewData instances.
     */
    private volatile Map<Holder<Biome>, Short> biomeHolderIdCache = null;
    // Volatile: read by the queue thread in the isChunkSampled probe and
    // nulled by cancel() on the render thread.
    private volatile PreviewStorage previewStorage;
    private PreviewStorageCacheManager previewStorageCacheManager;
    private final RenderSettings renderSettings;
    private final WorldPreviewConfig config;

    private final List<WorkBatch> currentBatches = new ArrayList<>();
    private final List<Future<?>> futures = new ArrayList<>();
    private final List<Future<?>> queueFutures = new ArrayList<>();
    private final SplittableRandom random = new SplittableRandom();

    // Volatile: written by the render thread (setup/cancel/suspend/resume) and
    // read by the queue thread (queueRange's accept check); without it a stale
    // read can submit into an executor that was already shut down.
    private volatile ExecutorService executorService;
    private volatile ExecutorService queueChunksService;

    // Pools left draining by a suspend().  suspend() returns without waiting
    // for them (it runs on the render thread when the settings screen opens),
    // so the teardown that actually closes the worldgen context — cancel() —
    // takes over the wait.  Empty whenever no suspended pool is still alive.
    private volatile List<ExecutorService> suspendedPools = List.of();

    // Guards reservation, dedup and pending handoff. Never acquire futures,
    // currentBatches or this while holding this lock (futures -> queueStateLock is OK).
    private final Object queueStateLock = new Object();
    // Reservation exists from acceptance through the last drain iteration;
    // queueIsRunning deliberately stays false until the submitted wrapper starts.
    private volatile QueuePass queueOwner;
    private boolean queueAcceptancePaused;

    // Volatile: written by the render thread / drain thread and read by both
    // for dedup; a stale value would silently swallow a range request.
    private volatile ChunkPos lastQueuedTopLeft;
    private volatile ChunkPos lastQueuedBotRight;
    private volatile int lastY;

    // BUG FIX: These fields are accessed from both the render thread (queueRange)
    // and the queueChunksService thread (queueRangeWrapper/queueRangeReal).
    // Without volatile, changes made by one thread may not be visible to the other,
    // causing: (1) duplicate queuing when queueIsRunning=false is not seen by the
    // render thread, (2) wasted work when shouldEarlyAbortQueuing=true is not seen
    // by the queue thread.
    private volatile boolean queueIsRunning = false;
    private volatile boolean shouldEarlyAbortQueuing = false;

    // Deferred detail-layer queuing while the map is being dragged (see
    // setDeferredLayersWhileDragging).  Volatile: flipped by the render
    // thread on drag state changes, read by the queue thread at the head
    // of every queue pass.
    private volatile boolean deferLayersWhileDragging = false;

    // --- Drag-tier coarse sampling ---
    // While the map is dragged, the biome layer samples one quart-column per
    // chunk into the SAME storage; drag-tier units record their completion on
    // separate marks that drag release clears synchronously, so the coarse
    // fill never blocks the full-resolution re-sampling.  The sampler, the
    // coarse flag and the tier epoch travel together as one immutable
    // snapshot: a work unit reads the snapshot once and binds both its
    // sampler and its coarse marking to that single read, so a concurrent
    // drag edge can never produce a coarse sampler with a fine
    // classification.
    /** Monotonic drag-tier sequence: snapshot epochs are drawn from it, coarse batches are discarded when it moves. */
    private final AtomicLong dragTierEpoch = new AtomicLong(0);

    /** True while a staged fill (drag tier or an intermediate refinement stage) is active. */
    private boolean isFillModeActive() {
        final SamplingTier tier = samplingTier;
        return tier != null && !tier.finalStage();
    }

    /**
     * True while sampling is suspended (worker pools torn down but the worldgen
     * state -- previewStorage/worldgenContext/sampleUtils/previewData/epoch --
     * preserved for a cheap resume).  See {@link #suspend()}.
     */
    private volatile boolean suspended = false;

    public boolean isSuspended() {
        return suspended;
    }

    /** Bumped on cancel/shutdown so in-flight queue work can detect obsolescence. */
    private final AtomicLong sessionEpoch = new AtomicLong(0);
    /** Monotonic submit sequence: FIFO within a layer rank for the priority worker queue. */
    private final AtomicLong workerSubmitSeq = new AtomicLong();

    /**
     * Current worldgen session epoch. Incremented whenever the world generation
     * state is torn down (world/dimension/generator/seed switch or shutdown).
     * Background tasks capture this value when they start and MUST re-check it
     * before publishing results or writing to storage; a mismatch means the
     * captured worldgen context is stale and its results must be discarded.
     */
    public long epoch() {
        return sessionEpoch.get();
    }

    /** Latest unclaimed viewport, including requests arriving before wrapper startup. */
    private volatile BlockPos pendingTopLeft = null;
    private volatile BlockPos pendingBottomRight = null;
    private static final long SHUTDOWN_TIMEOUT_SECONDS = 10;

    public WorkManager(RenderSettings renderSettings, WorldPreviewConfig config) {
        this.config = config;
        this.renderSettings = renderSettings;
    }

    public synchronized void changeWorldGenState(
            LevelStem _levelStem,
            LayeredRegistryAccess<RegistryLayer> _registryAccess,
            PreviewData _previewData,
            WorldOptions _worldOptions,
            WorldDataConfiguration _worldDataConfiguration,
            PreviewStorageCacheManager _previewStorageCacheManager,
            Proxy proxy,
            @Nullable Path tempDataPackDir,
            @Nullable MinecraftServer server
    ) {
        changeWorldGenState(_levelStem, _registryAccess, _previewData, _worldOptions, _worldDataConfiguration,
                _previewStorageCacheManager, proxy, tempDataPackDir, server, null);
    }

    public synchronized void changeWorldGenState(
            LevelStem _levelStem, LayeredRegistryAccess<RegistryLayer> _registryAccess,
            PreviewData _previewData, WorldOptions _worldOptions, WorldDataConfiguration _worldDataConfiguration,
            PreviewStorageCacheManager _previewStorageCacheManager, Proxy proxy,
            @Nullable Path tempDataPackDir, @Nullable MinecraftServer server,
            @Nullable caeruleusTait.world.preview.backend.runtime.PreviewRuntimeInputs runtimeInputs
    ) {
        changeWorldGenState(_levelStem, _registryAccess, _previewData, _worldOptions, _worldDataConfiguration,
                _previewStorageCacheManager, proxy, tempDataPackDir, server, runtimeInputs, null);
    }

    public synchronized void changeWorldGenState(
            LevelStem _levelStem, LayeredRegistryAccess<RegistryLayer> _registryAccess,
            PreviewData _previewData, WorldOptions _worldOptions, WorldDataConfiguration _worldDataConfiguration,
            PreviewStorageCacheManager _previewStorageCacheManager, Proxy proxy,
            @Nullable Path tempDataPackDir, @Nullable MinecraftServer server,
            @Nullable caeruleusTait.world.preview.backend.runtime.PreviewRuntimeInputs runtimeInputs,
            @Nullable PreviewRuntimeCache.Setup runtimeSetup
    ) {
        cancel();
        synchronized (runtimeSetupLock) { activeRuntimeSetup = runtimeSetup; }
        worldOptions = _worldOptions;
        levelStem = _levelStem;
        dimensionType = levelStem.type().value();
        chunkGenerator = levelStem.generator();
        biomeSource = chunkGenerator.getBiomeSource();
        previewStorageCacheManager = _previewStorageCacheManager;
        samplingTier = new SamplingTier(
                configuredSampler(), null, null, configuredSampler().level(), true, dragTierEpoch.get());
        previewData = _previewData;
        biomeHolderIdCache = new ConcurrentHashMap<>();

        try {
            worldgenContext = new WorldgenContext(
                    worldOptions,
                    levelStem,
                    _registryAccess,
                    _worldDataConfiguration,
                    proxy,
                    tempDataPackDir,
                    server,
                    null,
                    runtimeInputs
            );
            GpuPolicy.configure(config.gpuAcceleration);
            sampleUtils = worldgenContext.createSampleUtilsForSetup(runtimeSetup);
            // The WorkManager owns the lifecycle of this shared preview sampler.
            // Prevent WorldgenContext.close() from closing it out from under us
            // when an analysis session that borrows this context is closed.
            worldgenContext.disownSampleUtils();
            LOGGER.info("SampleUtils created successfully");
        } catch (IOException | RuntimeException | Error failed) {
            try { cancel(); }
            catch (RuntimeException cleanup) { failed.addSuppressed(cleanup); }
            LOGGER.error("SampleUtils creation failed", failed);
            if (failed instanceof RuntimeException runtime) throw runtime;
            if (failed instanceof Error error) throw error;
            throw new RuntimeException(failed);
        }
    }

    /** Identifies the sampler installed by this setup, even across preview containers. */
    public boolean hasRuntimeSetup(PreviewRuntimeCache.Setup setup) {
        return activeRuntimeSetup == setup;
    }

    /** Publication never takes the WorkManager monitor used during construction. */
    public boolean acceptRuntimeSetup(PreviewRuntimeCache.Setup setup) {
        synchronized (runtimeSetupLock) {
            if (activeRuntimeSetup != setup) return false;
            setup.accept();
            return true;
        }
    }

    /**
     * MUST be called in the render thread and AFTER {@link #changeWorldGenState} has finished
     */
    public void postChangeWorldGenState() {
        // This call MAY change screens and MUST thus be called in the render thread!
        previewStorage = previewStorageCacheManager.loadPreviewStorage(worldOptions.seed(), yMin(), yMax());

        // Only create the executors at the end to ensure that there are no
        // null pointer exceptions
        final ExecutorService workers = createWorkerExecutor();
        final ExecutorService queue = Executors.newSingleThreadExecutor();

        synchronized (queueStateLock) {
            executorService = workers;
            queueChunksService = queue;
            queueAcceptancePaused = false;
        }
    }

    /**
     * Worker pool with layer-aware dequeue order.  All batches share one
     * executor and each queue pass submits its batches in layer order (biomes,
     * then structures, then heightmap) — but the batches of the NEXT pass land
     * behind every background batch of the earlier passes, because a plain
     * FIFO never reorders.  The background layers are far more expensive per
     * chunk than biome sampling (structure placement runs the whole placement
     * pipeline; the heightmap fast path even batches one region per batch), so
     * on large viewports the freshly exposed biome work — the only layer the
     * visible map is waiting for — could sit behind tens of seconds of queued
     * background batches: the map appeared frozen until the next drag happened
     * to cancel enough of the backlog for it to surface.  Tasks therefore
     * carry a rank (biome 0, heightmap 1, everything else 2) and the executor
     * dequeues the lowest rank first, FIFO within a rank, so a freshly queued
     * biome batch always jumps ahead of not-yet-started background batches.
     * Already-running batches are untouched (cancellation stays cooperative),
     * and background layers cannot starve: once the viewport's biome layer is
     * sampled, no new rank-0 work is queued and the background ranks drain.
     */
    private ExecutorService createWorkerExecutor() {
        final ThreadPoolExecutor executor = new ThreadPoolExecutor(
                config.numThreads(),
                config.numThreads(),
                0L,
                TimeUnit.MILLISECONDS,
                new PriorityBlockingQueue<>(),
                Executors.defaultThreadFactory()
        ) {
            @Override
            protected <T> RunnableFuture<T> newTaskFor(Runnable runnable, T value) {
                if (runnable instanceof PrioritizedWorkTask task) {
                    return new PrioritizedFutureTask<>(task.runnable(), task.rank(), task.seq());
                }
                return super.newTaskFor(runnable, value);
            }
        };
        executor.prestartAllCoreThreads();
        return executor;
    }

    /**
     * Layer rank for the worker queue: the biome layer is what every render
     * mode displays and what the viewport fill waits on; the heightmap feeds
     * the hillshade overlay and comes next; everything else (structures,
     * intersections) is pure background.
     */
    private static int workLayerRank(long flags) {
        if (flags == PreviewStorage.FLAG_BIOME) {
            return 0;
        }
        if (flags == PreviewStorage.FLAG_HEIGHT) {
            return 1;
        }
        return 2;
    }

    /**
     * Submit wrapper carrying the layer rank and a monotonic sequence number;
     * the executor's queue orders by (rank, seq).
     */
    private record PrioritizedWorkTask(int rank, long seq, Runnable runnable) implements Runnable {
        @Override
        public void run() {
            runnable.run();
        }
    }

    /**
     * Future ordered by (rank, seq): a lower rank dequeues first and equal
     * ranks keep their submission order, so the viewport-center spiral order
     * survives within a layer.
     */
    private static final class PrioritizedFutureTask<T> extends FutureTask<T> implements Comparable<PrioritizedFutureTask<?>> {
        private final int rank;
        private final long seq;

        PrioritizedFutureTask(Runnable runnable, int rank, long seq) {
            super(runnable, null);
            this.rank = rank;
            this.seq = seq;
        }

        @Override
        public int compareTo(PrioritizedFutureTask<?> o) {
            final int c = Integer.compare(rank, o.rank);
            return c != 0 ? c : Long.compare(seq, o.seq);
        }
    }

    /**
     * Rebuilds only the stride-dependent sampling infrastructure (chunk
     * sampler and preview storage) after a zoom step crossed a sampling-stride
     * boundary, keeping everything the stride does not parameterize alive: the
     * worldgen context with its registries and noise infrastructure (by far
     * the most expensive part of a setup), the preview color data, the worker
     * pools and any world-scoped task borrowing them.
     *
     * <p>In-flight batches sample through the old sampler and write into the
     * old-density storage, so they cannot survive the swap: the epoch bump
     * makes every queued batch's write-side guard drop its results, cancelled
     * tasks exit cooperatively at their next check, and the abort flag stops a
     * mid-flight queue pass during layer preparation.  The flag is left set
     * on purpose — queueRangeWrapper clears it when the next pass starts.  The
     * queue handshake and dedup guards are reset so the render loop re-queues
     * the viewport against the fresh storage (empty, or disk-cached for this
     * zoom level — the cache file name is per pixelsPerChunk, so the density
     * of any restored data always matches the new stride).
     *
     * <p>Must run on the render thread (the storage load may touch screens,
     * same contract as postChangeWorldGenState).  Returns {@code false} when
     * there is nothing to rebuild in place; the caller then falls back to the
     * full teardown path.
     */
    public synchronized boolean rebuildSamplerAndStorage() {
        if (suspended || !isSetup() || sampleUtils == null || previewStorageCacheManager == null
                || worldOptions == null || dimensionType == null
                || executorService == null || queueChunksService == null) {
            return false;
        }

        invalidateQueueOwner(true);
        synchronized (currentBatches) {
            currentBatches.forEach(WorkBatch::cancel);
            currentBatches.clear();
        }
        List<Future<?>> allFutures = new ArrayList<>();
        synchronized (futures) {
            allFutures.addAll(queueFutures);
            allFutures.addAll(futures);
            queueFutures.clear();
            futures.clear();
        }
        for (Future<?> f : allFutures) {
            f.cancel(false);
        }
        // The storage swap invalidates any drag-tier state: the fresh
        // storage carries no coarse marks and the sampler below is
        // full-resolution.
        dragTierEpoch.incrementAndGet();
        samplingTier = new SamplingTier(
                configuredSampler(), null, null, configuredSampler().level(), true, dragTierEpoch.get());

        try {
            previewStorage = previewStorageCacheManager.loadPreviewStorage(worldOptions.seed(), yMin(), yMax());
        } catch (RuntimeException e) {
            // Do not reopen the queue with a new sampler and the old-density storage.
            LOGGER.warn("Preview storage swap failed; requesting a full rebuild", e);
            return false;
        }
        synchronized (queueStateLock) {
            queueAcceptancePaused = false;
        }
        return true;
    }

    /** Close acceptance before cancelling futures or swapping world-scoped state. */
    private void invalidateQueueOwner(boolean advanceEpoch) {
        synchronized (queueStateLock) {
            queueAcceptancePaused = true;
            shouldEarlyAbortQueuing = true;
            if (advanceEpoch) sessionEpoch.incrementAndGet();
            queueOwner = null;
            queueIsRunning = false;
            pendingTopLeft = null;
            pendingBottomRight = null;
            lastQueuedTopLeft = null;
            lastQueuedBotRight = null;
        }
    }

    private void shutdownExecutors() {
        if (executorService == null) {
            return;
        }

        invalidateQueueOwner(true);

        synchronized (currentBatches) {
            currentBatches.forEach(WorkBatch::cancel);
            currentBatches.clear();
        }

        List<Future<?>> allFutures = new ArrayList<>();
        synchronized (futures) {
            allFutures.addAll(queueFutures);
            allFutures.addAll(futures);
            queueFutures.clear();
            futures.clear();
        }
        for (Future<?> f : allFutures) {
            f.cancel(false);
        }

        executorService.shutdown();
        queueChunksService.shutdown();

        boolean interrupted = false;
        try {
            // One shared deadline instead of two serial 10s waits: this runs on
            // the render thread, so the worst case used to be a 20s freeze.
            final long deadline = System.nanoTime()
                    + TimeUnit.SECONDS.toNanos(SHUTDOWN_TIMEOUT_SECONDS);
            boolean terminated = awaitBoth(deadline);
            if (!terminated) {
                // Cancellation is cooperative and StructStartWorkUnit has no
                // checkpoint inside the vanilla structure pipeline, so a slow
                // worker can outlive the soft shutdown. Interrupt it before the
                // caller closes the resource manager / level it is reading.
                executorService.shutdownNow();
                queueChunksService.shutdownNow();
                terminated = awaitBoth(System.nanoTime() + TimeUnit.SECONDS.toNanos(2));
                if (!terminated) {
                    LOGGER.warn("Worker threads still alive after a hard stop; continuing teardown");
                }
            }
        } catch (InterruptedException e) {
            interrupted = true;
            LOGGER.warn("Interrupted while awaiting executor termination");
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Waits for both pools until the given {@link System#nanoTime()} deadline. */
    private boolean awaitBoth(long deadlineNanos) throws InterruptedException {
        final boolean executorDone = awaitUntil(executorService, deadlineNanos);
        final boolean queueDone = awaitUntil(queueChunksService, deadlineNanos);
        return executorDone && queueDone;
    }

    private static boolean awaitUntil(ExecutorService executor, long deadlineNanos)
            throws InterruptedException {
        final long remaining = deadlineNanos - System.nanoTime();
        if (remaining <= 0) {
            return executor.isTerminated();
        }
        return executor.awaitTermination(remaining, TimeUnit.NANOSECONDS);
    }

    /**
     * Waits for the pools a previous {@link #suspend()} left draining.
     *
     * <p>{@code suspend()} deliberately returns without waiting (it runs on
     * the render thread when the settings screen opens, and a structure unit
     * has no cancellation checkpoint), so the wait moves to the point that
     * actually closes the shared worldgen resources.  By then the user has
     * usually spent long enough in the settings screen that termination has
     * already happened; a unit that still ignores cancellation is interrupted
     * before the caller proceeds to close the context.
     */
    private void awaitSuspendedPools() {
        final List<ExecutorService> pools = suspendedPools;
        if (pools.isEmpty()) {
            return;
        }
        suspendedPools = List.of();
        final long deadline = System.nanoTime()
                + TimeUnit.SECONDS.toNanos(SHUTDOWN_TIMEOUT_SECONDS);
        boolean terminated = true;
        for (ExecutorService pool : pools) {
            try {
                terminated &= awaitUntil(pool, deadline);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                terminated = false;
                break;
            }
        }
        if (terminated) {
            return;
        }
        LOGGER.warn("Suspended worker pools still draining during teardown; interrupting them");
        for (ExecutorService pool : pools) {
            pool.shutdownNow();
        }
        final long interruptDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        for (ExecutorService pool : pools) {
            try {
                if (!awaitUntil(pool, interruptDeadline)) {
                    LOGGER.warn("Worker thread still alive after interrupting a suspended pool; continuing teardown");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    public void cancel() {
        synchronized (runtimeSetupLock) { activeRuntimeSetup = null; }
        invalidateQueueOwner(false);
        // Resuming from a suspended state must go through the full teardown
        // (this method), so clear the flag before anything else.
        suspended = false;
        // End any active drag session before the teardown: the sweep drops the
        // coarse marks (with the fine marks of the chunks the drag touched) so
        // the storage persisted below cannot carry coarse completions into the
        // next session, and the coarse-touched chunks re-sample on first sight.
        exitDragTier();
        shutdownExecutors();
        // Pools left draining by an earlier suspend() must be gone before the
        // worldgen context below is closed; normally this is a no-op because
        // the user spent time in the settings screen before closing.
        awaitSuspendedPools();

        RuntimeException closeError = null;
        try {
            final Executor serverThreadPoolExecutor = WorldPreview.get().serverThreadPoolExecutor();
            if (worldgenContext != null) {
                try {
                    if (serverThreadPoolExecutor != null) {
                        CompletableFuture.runAsync(() -> {
                            try {
                                worldgenContext.close();
                            } catch (Exception e) {
                                throw new RuntimeException(e);
                            }
                        }, serverThreadPoolExecutor).get();
                    } else {
                        worldgenContext.close();
                    }
                } catch (Exception e) {
                    closeError = new RuntimeException(e);
                }
            }

            // Never persist while the drag tier is active: the storage holds
            // coarse values whose completion marks are not serialized, so a
            // reload would show blocky fill until each chunk is re-sampled.
            // After an exit the marks are already swept (synchronously, in
            // exitDragTier), so whatever the storage holds is self-healing on
            // the next viewport pass and safe to persist.
            // Also skip the store entirely when nothing was written since the
            // storage was loaded (or last saved): the on-disk file already
            // holds exactly these bytes, and rewriting it costs a full zip
            // pass plus a "Saving preview" screen flash.  The dirty snapshot
            // is advanced by writeCacheFile() only after a successful store,
            // so a skipped/failed write simply retries on the next close.
            if (previewStorageCacheManager != null && worldOptions != null
                    && !isFillModeActive()
                    && previewStorage != null && previewStorage.isDirtySinceSaved()) {
                previewStorageCacheManager.storePreviewStorage(worldOptions.seed(), previewStorage);
            }
        } finally {
            // WorkManager owns the shared preview sampler lifecycle (the context
            // relinquished ownership at setup time), so close it explicitly here
            // even if worldgenContext.close() failed.
            if (sampleUtils != null) {
                try {
                    sampleUtils.close();
                } catch (Exception e) {
                    if (closeError == null) {
                        closeError = new RuntimeException(e);
                    } else {
                        closeError.addSuppressed(e);
                    }
                }
            }

            worldOptions = null;
            levelStem = null;
            dimensionType = null;
            chunkGenerator = null;
            sampleUtils = null;
            worldgenContext = null;
            previewStorage = null;
            biomeHolderIdCache = null;
            synchronized (queueStateLock) {
                lastQueuedTopLeft = null;
                lastQueuedBotRight = null;
                lastY = Integer.MIN_VALUE;
            }
            // Reset drag-session state with the worldgen teardown: a fresh
            // setup must start full-resolution regardless of how the screen
            // was closed.  The display's drag-state flip only fires on
            // transitions, so a drag still held at close time would otherwise
            // leave the next session in deferred mode with no edge to clear it.
            deferLayersWhileDragging = false;
            // The teardown invalidates any drag session with it: bump the tier
            // epoch (so no in-flight coarse batch can pass a stale check) and
            // install a fresh full-resolution snapshot.
            dragTierEpoch.incrementAndGet();
            samplingTier = new SamplingTier(
                    configuredSampler(), null, null, configuredSampler().level(), true, dragTierEpoch.get());
            invalidateQueueOwner(false);
            synchronized (futures) {
                futures.clear();
                queueFutures.clear();
            }
            executorService = null;
            queueChunksService = null;
            previewStorageCacheManager = null;
        }

        if (closeError != null) {
            throw closeError;
        }
    }

    /**
     * Suspend sampling: stop new work, kill the worker pools, but keep the
     * worldgen state (previewStorage / worldgenContext / sampleUtils /
     * previewData / biomeHolderIdCache / sessionEpoch) intact so the preview can
     * be resumed cheaply via {@link #resumeAfterSuspend()} instead of going
     * through a full {@link #cancel()} + worldgen rebuild.
     *
     * <p>Deliberately does NOT bump {@link #sessionEpoch()}: analysis session
     * lineage, terrain export provenance and cache fingerprints stay valid
     * across the suspension.  While suspended, {@link #queueRange} is a no-op
     * (no executor), so nothing writes to the retained previewStorage.</p>
     */
    public synchronized void suspend() {
        invalidateQueueOwner(false);
        if (executorService == null) {
            // Already in the torn-down state (cancel() ran, or a previous
            // suspend).  Just mark suspended so resume paths know to check
            // the worldgen state.
            suspended = true;
            return;
        }

        // Cooperative early-out for units still running: they observe
        // WorkUnit#isPaused() and abort at the next boundary.
        pause();

        synchronized (currentBatches) {
            currentBatches.forEach(WorkBatch::cancel);
            currentBatches.clear();
        }

        List<Future<?>> allFutures = new ArrayList<>();
        synchronized (futures) {
            allFutures.addAll(queueFutures);
            allFutures.addAll(futures);
            queueFutures.clear();
            futures.clear();
        }
        for (Future<?> f : allFutures) {
            f.cancel(false);
        }

        executorService.shutdown();
        queueChunksService.shutdown();

        // Do NOT await termination here: suspend() runs on the render thread
        // when the settings screen opens or a tab is switched, and a vanilla
        // structure-generation unit has no cooperative checkpoint, so the old
        // code could block the UI for up to 10 s.  The pools are recorded and
        // awaited by the next cancel() — the teardown that actually closes the
        // worldgen context/resources and therefore must not race live workers.
        // Resuming in the meantime is safe: the retained storage and worldgen
        // context are reused, cancelled batches drop their results under the
        // epoch/completion guards, and sampling writes are idempotent.
        final List<ExecutorService> draining = new ArrayList<>(suspendedPools.size() + 2);
        draining.addAll(suspendedPools);
        draining.add(executorService);
        draining.add(queueChunksService);
        suspendedPools = draining;

        // The old queue can still be draining. Detach it atomically with respect
        // to wrapper entry and exit so it cannot clear a resumed pass's state.
        synchronized (queueStateLock) {
            queueIsRunning = false;
            executorService = null;
            queueChunksService = null;
        }
        // Leave the drag tier with the teardown: restore the
        // full-resolution sampler and sweep the coarse marks SYNCHRONOUSLY
        // (exitDragTier) so a resumed session refines whatever the drag
        // sampled coarsely.  The display-side drag state dies with the screen
        // instance; carrying the flag over would leave the resumed session in
        // deferred mode with no edge to clear it.
        exitDragTier();
        deferLayersWhileDragging = false;
        suspended = true;
    }

    /**
     * Resume sampling after {@link #suspend()}.  The worker pools are rebuilt
     * exactly like {@link #postChangeWorldGenState()} does; the retained
     * previewStorage and worldgen context are reused as-is.
     *
     * @return false when there is no resumable worldgen state (the caller
     *         should fall back to a full settings update / rebuild).
     */
    /** Applies the live GPU acceleration setting without rebuilding worldgen state. */
    public void applyGpuPolicy() {
        GpuPolicy.configure(config.gpuAcceleration);
    }

    public synchronized boolean resumeAfterSuspend() {
        suspended = false;
        if (sampleUtils == null || worldgenContext == null) {
            return false;
        }

        // Construct/prestart outside queueStateLock, then publish both pools together.
        final ExecutorService workers = createWorkerExecutor();
        final ExecutorService queue = Executors.newSingleThreadExecutor();
        synchronized (queueStateLock) {
            executorService = workers;
            queueChunksService = queue;
            shouldEarlyAbortQueuing = false;
            queueIsRunning = false;
            queueOwner = null;
            pendingTopLeft = null;
            pendingBottomRight = null;
            lastQueuedTopLeft = null;
            lastQueuedBotRight = null;
            queueAcceptancePaused = false;
        }
        return true;
    }

    private boolean requeueOnYOnlyChange() {
        if (config.buildFullVertChunk) {
            return false;
        }
        return true;
    }

    public void queueRange(BlockPos topLeftBlock, BlockPos bottomRightBlock) {
        final ChunkPos topLeft = ChunkPos.containing(topLeftBlock);
        final ChunkPos bottomRight = ChunkPos.containing(bottomRightBlock);
        final QueuePass pass;
        synchronized (queueStateLock) {
            if (queueAcceptancePaused || executorService == null || sampleUtils == null
                    || queueChunksService == null || executorService.isShutdown()
                    || queueChunksService.isShutdown()) {
                return;
            }
            // Dedup the latest accepted request, not an older drain iteration.
            // resetQueuedRange/forceQueueRange deliberately invalidate this guard.
            if (topLeft.equals(lastQueuedTopLeft) && bottomRight.equals(lastQueuedBotRight)
                    && (topLeftBlock.getY() == lastY || !requeueOnYOnlyChange())) {
                return;
            }
            lastQueuedTopLeft = topLeft;
            lastQueuedBotRight = bottomRight;
            lastY = topLeftBlock.getY();
            pendingTopLeft = topLeftBlock.immutable();
            pendingBottomRight = bottomRightBlock.immutable();
            if (queueOwner != null) {
                shouldEarlyAbortQueuing = true;
                return;
            }
            pass = new QueuePass();
            queueOwner = pass; // reserve before submit; isQueueRunning remains false
        }

        // No queueStateLock -> futures edge: teardown also needs futures.
        synchronized (futures) {
            synchronized (queueStateLock) {
                if (!ownsQueue(pass)) {
                    releaseQueueOwner(pass, true);
                    return;
                }
            }
            try {
                queueFutures.removeIf(Future::isDone);
                queueFutures.add(pass.queue.submit(() -> queueRangeWrapper(pass)));
            } catch (RuntimeException e) {
                // Only release our reservation; a lifecycle transition may already
                // have installed another owner while this submit was in progress.
                synchronized (queueStateLock) {
                    releaseQueueOwner(pass, true);
                }
                if (!(e instanceof RejectedExecutionException)) {
                    throw e;
                }
            }
        }
    }

    // These helpers require queueStateLock; none takes another monitor.
    private boolean ownsQueue(QueuePass pass) {
        return queueOwner == pass && !queueAcceptancePaused && pass.current()
                && !pass.queue.isShutdown() && !pass.workers.isShutdown();
    }

    private void releaseQueueOwner(QueuePass pass, boolean retryable) {
        if (queueOwner != pass) return;
        queueOwner = null;
        queueIsRunning = false;
        pendingTopLeft = null;
        pendingBottomRight = null;
        if (retryable) {
            lastQueuedTopLeft = null;
            lastQueuedBotRight = null;
        }
    }

    private void resetQueuedRange(QueuePass pass) {
        synchronized (queueStateLock) {
            // Never clear a newer owner's or a newer pending request's dedup.
            if (queueOwner == pass && pass.current() && pendingTopLeft == null) {
                lastQueuedTopLeft = null;
                lastQueuedBotRight = null;
            }
        }
    }

    /**
     * Re-issues a range bypassing the last-queued dedup guard.  Used by the
     * display's viewport safety net when visible chunks are missing completed
     * sampling (lost pending handoff, failed batch, ...).
     */
    public void forceQueueRange(BlockPos topLeftBlock, BlockPos bottomRightBlock) {
        resetQueuedRange();
        queueRange(topLeftBlock, bottomRightBlock);
    }

    /**
     * Clears the last-queued dedup guard so the next {@link #queueRange} call
     * re-issues the range even when it is unchanged.  Used when the render mode
     * changes to a storage layer that may never have been sampled for the
     * current viewport: the biome layer is queued by every pass, but e.g. the
     * y-intersection layer is only written while its feature toggle is enabled.
     */
    public void resetQueuedRange() {
        synchronized (queueStateLock) {
            lastQueuedTopLeft = null;
            lastQueuedBotRight = null;
        }
    }

    /**
     * Deferred detail-layer queuing while the user is dragging the map: drag
     * passes queue only the viewport biome layer (the cheapest layer, and the
     * one the map renders first), so newly revealed area appears almost
     * synchronously with the cursor; the heightmap/structure layers wait for
     * drag release.  Release flips the flag back and clears the last-queued
     * dedup guard, because the drag's biome-only passes already recorded the
     * viewport range and the unchanged range must still be re-queued for its
     * deferred layers.
     */
    public synchronized void setDeferredLayersWhileDragging(boolean dragging) {
        // The drag fast-mode (deferred detail layers + coarse biome sampling)
        // is a single feature behind one switch: with dragDownsamples off,
        // drag frames behave like any other frame.
        final boolean deferred = dragging && config.dragDownsamples;
        if (deferLayersWhileDragging == deferred) {
            return;
        }
        deferLayersWhileDragging = deferred;
        if (deferred) {
            enterDragTier();
        } else {
            exitDragTier();
            resetQueuedRange();
        }
    }

    /**
     * Ensures the drag owns the SINGLE sampling tier even when initial fill
     * already enabled deferred detail layers. The deferred flag alone does not
     * identify which sampling mode owns the current tier.
     */
    public synchronized void ensureDragTierWhileDragging() {
        if (!config.dragDownsamples || !isSetup()) {
            return;
        }
        deferLayersWhileDragging = true;
        enterDragTier();
    }

    /**
     * Enters the staged initial fill at {@code startLevel}.
     *
     * <p>{@code PreviewDisplay} picks the start level from the viewport size
     * (an adaptive sample budget) and advances through the chain with
     * {@link #advanceInitialFill()} until the configured sampler is reached.
     * Detail layers are deferred meanwhile, exactly like during a drag.
     *
     * @return true when a staged fill was installed; false when nothing has to
     *         be refined (already at target density, manager not set up, or
     *         another staged mode is active)
     */
    public synchronized boolean enterInitialFill(FillLevel startLevel) {
        if (!isSetup() || !config.dragDownsamples) {
            return false;
        }
        final SamplingTier current = samplingTier;
        if (current != null && !current.finalStage()) {
            return false;
        }
        final FillLevel target = targetFillLevel();
        if (startLevel.atLeast(target)) {
            return false;
        }
        deferLayersWhileDragging = true;
        dragTierEpoch.incrementAndGet();
        synchronized (currentBatches) {
            currentBatches.forEach(WorkBatch::cancel);
        }
        samplingTier = new SamplingTier(
                samplerFor(startLevel, false), null, null, startLevel, false, dragTierEpoch.get());
        shouldEarlyAbortQueuing = true;
        resetQueuedRange();
        return true;
    }

    /**
     * Leaves the drag-tier coarse mode by refining what the drag sampled
     * instead of discarding it.
     *
     * <p>The drag tier samples one quart per chunk (the {@link FillLevel#SINGLE}
     * lattice).  The plain release path drops those marks, so the next pass
     * re-samples the whole viewport in one configured-density pass — on a large
     * area revealed by a fast drag that pass is slow to put anything on screen.
     * This transition keeps the drag's SINGLE marks as the refinement
     * prerequisite and moves the tier to the quarter lattice, so the display
     * can drive the usual staged chain ({@link #advanceInitialFill()} then
     * {@link #finishInitialFill()}) and show the quarter image first.</p>
     *
     * @param startLevel the start level chosen for a hypothetical initial fill
     *                   of the same viewport; the drag already covered
     *                   {@link FillLevel#SINGLE}, so a coarser choice is
     *                   raised to {@link FillLevel#QUARTER}
     * @return true when the refinement stage was installed; false when no drag
     *         tier is active or a single target pass is cheap enough (the
     *         caller then takes the plain release path)
     */
    public synchronized boolean enterDragReleaseFill(FillLevel startLevel) {
        final SamplingTier current = samplingTier;
        if (current == null || current.finalStage() || current.isRefinement()
                || current.level() != FillLevel.SINGLE || !config.dragDownsamples) {
            return false;
        }
        final FillLevel target = targetFillLevel();
        if (startLevel.atLeast(target)) {
            return false;
        }
        // The drag's coarse pass already covers SINGLE: refining straight from
        // there is one quarter pass cheaper than restarting the chain.
        final FillLevel level = FillLevel.QUARTER;
        final boolean finalStage = level.atLeast(target);
        dragTierEpoch.incrementAndGet();
        synchronized (currentBatches) {
            currentBatches.forEach(WorkBatch::cancel);
        }
        samplingTier = new SamplingTier(
                samplerFor(level, true),
                samplerFor(level, false),
                FillLevel.SINGLE,
                level,
                finalStage,
                dragTierEpoch.get()
        );
        shouldEarlyAbortQueuing = true;
        resetQueuedRange();
        return true;
    }

    /**
     * Advances the staged initial fill to the next lattice level.
     *
     * <p>The new stage samples only the lattice points the previous stage left
     * out (3 for single→quarter, 12 for quarter→full), so the whole chain
     * costs exactly one full-resolution pass while producing intermediate
     * images on the way.  Chunks that lack the previous stage's completion —
     * because they entered the viewport after it finished — fall back to that
     * level's plain sampler instead of the refinement, which would leave their
     * remaining cells untouched.
     *
     * <p>Staged marks are intentionally kept (not swept): they are the
     * evidence the next stage checks for its prerequisite, and
     * {@link #finishInitialFill()} drops them once the chain is done.
     *
     * @return true when a new stage was installed, false when the chain is
     *         already at the target level
     */
    public synchronized boolean advanceInitialFill() {
        final SamplingTier current = samplingTier;
        if (current == null || current.finalStage()) {
            return false;
        }
        final FillLevel nextLevel = current.level().next();
        if (nextLevel == current.level()) {
            return false;
        }
        final FillLevel target = targetFillLevel();
        final boolean finalStage = nextLevel.atLeast(target);
        final FillLevel level = finalStage ? target : nextLevel;
        dragTierEpoch.incrementAndGet();
        synchronized (currentBatches) {
            currentBatches.forEach(WorkBatch::cancel);
        }
        samplingTier = new SamplingTier(
                samplerFor(level, true),
                samplerFor(level, false),
                current.level(),
                level,
                finalStage,
                dragTierEpoch.get()
        );
        shouldEarlyAbortQueuing = true;
        resetQueuedRange();
        return true;
    }

    /**
     * Ends the staged initial fill and restores the configured sampler.
     *
     * <p>A completed chain keeps its fine completion bits and only drops the
     * staged marks — its data is at target resolution by then.  An abandoned
     * chain additionally drops the fine bits of the staged chunks so they are
     * re-sampled at full resolution on the next pass.
     */
    public synchronized void finishInitialFill() {
        final SamplingTier current = samplingTier;
        if (current == null || (current.finalStage() && !current.isRefinement())) {
            return;
        }
        final boolean abandoned = !current.finalStage();
        if (abandoned) {
            dragTierEpoch.incrementAndGet();
            synchronized (currentBatches) {
                currentBatches.forEach(WorkBatch::cancel);
            }
            shouldEarlyAbortQueuing = true;
        }
        samplingTier = new SamplingTier(
                configuredSampler(), null, null, configuredSampler().level(), true, dragTierEpoch.get());
        final PreviewStorage storage = previewStorage;
        if (storage != null) {
            synchronized (completedSynchro) {
                if (abandoned) {
                    storage.clearStagedCompletions();
                } else {
                    storage.clearStagedMarks();
                    // The chain finished: drop estimate marks whose chunks were
                    // scanned exactly in the meantime, so they do not
                    // accumulate for the rest of the session.
                    storage.clearSupersededEstimateMarks();
                }
            }
        }
        resetQueuedRange();
    }

    /**
     * Enters the drag-tier coarse sampling mode: one immutable snapshot swaps
     * in a single-quart sampler (one biome sample per chunk instead of
     * sixteen) marked as the first fill stage with a fresh tier epoch, so
     * every unit the queue thread binds from this snapshot is classified
     * coarse off the SAME read that handed it the coarse sampler.  In-flight
     * batches are cancelled so they cannot mix fine results into the coarse
     * pass (chunks they already completed keep their fine marks and are
     * skipped by the queue probe).
     */
    private synchronized void enterDragTier() {
        if (!config.dragDownsamples || !isSetup()) {
            return;
        }
        final SamplingTier current = samplingTier;
        if (current != null && current.level() == FillLevel.SINGLE && !current.isRefinement()
                && current.sampler() instanceof SingleQuartSampler) {
            return;
        }
        dragTierEpoch.incrementAndGet();
        synchronized (currentBatches) {
            currentBatches.forEach(WorkBatch::cancel);
        }
        samplingTier = new SamplingTier(
                new SingleQuartSampler(), null, null, FillLevel.SINGLE, false, dragTierEpoch.get());
        // Stop an in-flight pass at its next layer boundary; the display's
        // next throttled drag frame re-issues the viewport with the new flags.
        shouldEarlyAbortQueuing = true;
        resetQueuedRange();
    }

    /**
     * Leaves a staged sampling mode: one immutable snapshot swaps the
     * configured sampler back in, every batch of the stage is invalidated
     * (cancel + tier-epoch bump only when the stage is abandoned), and the
     * stage's completion marks are swept SYNCHRONOUSLY under
     * {@link #completedSynchro} — the same lock every completion grant takes —
     * so the sweep cannot miss a mark and the queue probe re-issues the
     * touched area for full-resolution sampling on the very next pass.  A
     * batch whose results were computed for the old tier re-checks the epoch
     * under that lock and discards itself instead.  Idempotent no-op when no
     * staged mode is active.
     */
    private void exitDragTier() {
        final SamplingTier current = samplingTier;
        if (current == null || (current.finalStage() && !current.isRefinement())) {
            return;
        }
        final boolean staged = !current.finalStage();
        samplingTier = new SamplingTier(
                configuredSampler(), null, null, configuredSampler().level(), true, dragTierEpoch.get());
        if (staged) {
            dragTierEpoch.incrementAndGet();
            synchronized (currentBatches) {
                currentBatches.forEach(WorkBatch::cancel);
            }
            shouldEarlyAbortQueuing = true;
        }
        final PreviewStorage storage = previewStorage;
        if (storage != null) {
            synchronized (completedSynchro) {
                if (staged) {
                    storage.clearStagedCompletions();
                } else {
                    storage.clearStagedMarks();
                }
            }
        }
    }

    /**
     * True when no queue pass is reserved and every tracked future is terminal.
     * Release finished tracking here too: a stationary viewport may never queue
     * another pass, and its completed units still own their sampling results.
     */
    public boolean isIdle() {
        // A submitted but not yet started pass is not idle.
        if (queueOwner != null) {
            return false;
        }
        final boolean drained;
        synchronized (futures) {
            futures.removeIf(Future::isDone);
            drained = futures.isEmpty();
        }
        // Never nest these monitors: submission registers batches only after
        // releasing futures. Removing tracking does not mutate a unit's result.
        synchronized (currentBatches) {
            currentBatches.removeIf(WorkBatch::isFinished);
        }
        return drained && queueOwner == null;
    }

    /**
     * Pause in-flight preview sampling. Workers cooperatively honor {@link WorkUnit#isPaused()}.
     */
    public void pause() {
        synchronized (currentBatches) {
            for (WorkBatch batch : currentBatches) {
                for (WorkUnit unit : batch.workUnits) {
                    unit.pause();
                }
            }
        }
    }

    /**
     * Resume previously paused preview sampling.
     */
    public void resume() {
        synchronized (currentBatches) {
            for (WorkBatch batch : currentBatches) {
                for (WorkUnit unit : batch.workUnits) {
                    unit.resume();
                }
            }
        }
    }

    // Suspend replaces both pools without changing the worldgen epoch. Capture all
    // three at acceptance, never re-stamp already constructed units at submit time.
    final class QueuePass {
        final long epoch = sessionEpoch.get();
        final ExecutorService workers = executorService;
        final ExecutorService queue = queueChunksService;

        boolean current() {
            return epoch == sessionEpoch.get() && workers == executorService && queue == queueChunksService;
        }

        boolean active() {
            return !shouldEarlyAbortQueuing && current();
        }
    }

    private void queueRangeWrapper(QueuePass pass) {
        try {
            while (true) {
                final BlockPos topLeftBlock;
                final BlockPos bottomRightBlock;
                synchronized (queueStateLock) {
                    if (!ownsQueue(pass)) {
                        releaseQueueOwner(pass, true);
                        return;
                    }
                    if (pendingTopLeft == null) {
                        // Empty check and release are atomic with request acceptance.
                        releaseQueueOwner(pass, false);
                        return;
                    }
                    topLeftBlock = pendingTopLeft;
                    bottomRightBlock = pendingBottomRight;
                    pendingTopLeft = null;
                    pendingBottomRight = null;
                    shouldEarlyAbortQueuing = false;
                    queueIsRunning = true;
                }
                try {
                    queueRangeReal(topLeftBlock, bottomRightBlock, pass);
                } catch (Throwable e) {
                    LOGGER.error("Queue pass failed for {}, {}", topLeftBlock, bottomRightBlock, e);
                    resetQueuedRange(pass);
                }
                // The SAME owner atomically claims the latest pending range on
                // the next iteration. Never call public queueRange to re-stamp it.
            }
        } finally {
            synchronized (queueStateLock) {
                // A stale wrapper cannot release or reset a new lifecycle's owner.
                releaseQueueOwner(pass, true);
            }
        }
    }

    public void queueRangeReal(BlockPos topLeftBlock, BlockPos bottomRightBlock) {
        queueRangeReal(topLeftBlock, bottomRightBlock, new QueuePass());
    }

    /**
     * Prunes batches that have run to any exit (success, failure, cancellation
     * or stale discard) from the tracked set, and cancels + removes the
     * in-flight batches whose work units all target chunks outside the given
     * range.  Batches with at least one unit inside the range keep running —
     * their unfinished chunks are re-issued by the next queue pass through the
     * usual isChunkSampled probe, while their finished chunks simply complete.
     *
     * <p>Retained batches are additionally trimmed at unit granularity: units
     * whose chunks (or covered area) left the range, or whose y level is not
     * queued by this pass, are cancelled so the worker skips them at the next
     * unit boundary.  Without the trim, a batch kept alive by a single
     * still-visible chunk would run all of its off-screen units to completion,
     * and since the executor is FIFO those stale batches occupy the worker
     * pool ahead of the freshly queued viewport batches — a fast drag across
     * uncharted area then takes seconds longer to fill than the initial load,
     * which starts from an empty tracked set.
     *
     * <p>Pruning finished batches is what keeps the differential-cancel scheme
     * closed: a finished batch would otherwise stay in the list forever
     * (counting as active for the preload busy-check) and its chunks would
     * poison the in-flight set (a failed batch must be re-queueable; a
     * successful batch's chunks are covered by the completed-bit probe).
     */
    private void cancelBatchesOutsideRange(ChunkPos topLeft, ChunkPos bottomRight, List<Integer> queuedYs) {
        final List<WorkBatch> toCancel = new ArrayList<>();
        synchronized (currentBatches) {
            final List<WorkBatch> retained = new ArrayList<>(currentBatches.size());
            for (WorkBatch batch : currentBatches) {
                if (batch.isFinished()) {
                    continue;
                }
                if (batch.isCanceled()) {
                    // Canceled but still draining: let the next pass forget it.
                    continue;
                }
                if (batchOverlapsRange(batch, topLeft, bottomRight)) {
                    retained.add(batch);
                    for (WorkUnit unit : batch.workUnits) {
                        if (unit.isCanceled()) {
                            continue;
                        }
                        if (!unitOverlapsRange(unit, topLeft, bottomRight)
                                || (unit.flags() == PreviewStorage.FLAG_BIOME
                                    && !queuedYs.contains(unit.y()))) {
                            unit.cancel();
                        }
                    }
                } else {
                    toCancel.add(batch);
                }
            }
            if (toCancel.isEmpty() && retained.size() == currentBatches.size()) {
                return;
            }
            currentBatches.clear();
            currentBatches.addAll(retained);
        }
        // Cancel and drop futures outside the batch locks: WorkBatch.cancel and
        // Future.cancel are safe to call unlocked (flags are volatile), and the
        // workers observe them at their next cooperative check.
        for (WorkBatch batch : toCancel) {
            batch.cancel();
        }
        synchronized (futures) {
            // Cancelled batches' futures simply run out cooperatively (their
            // process() sees isCanceled and returns early); overlapping batches'
            // futures must survive. Pruning done futures keeps the tracked set
            // bounded across passes.
            futures.removeIf(Future::isDone);
        }
    }

    /**
     * True when the unit's sampled chunk area intersects the range.  Region
     * units (fast heightmap/intersection) anchor their chunk at a 16-aligned
     * corner but sample a whole {@code coverageChunks x coverageChunks} area
     * from it, so the overlap test must expand their anchor by that span — an
     * anchor just outside the viewport with most of its region inside must
     * count as overlapping, or every drag pass would cancel and re-queue the
     * region from scratch.
     */
    private static boolean unitOverlapsRange(WorkUnit unit, ChunkPos topLeft, ChunkPos bottomRight) {
        final ChunkPos c = unit.chunk();
        final int cover = unit.coverageChunks() - 1;
        return c.x() + cover >= topLeft.x() && c.x() <= bottomRight.x()
                && c.z() + cover >= topLeft.z() && c.z() <= bottomRight.z();
    }

    private static boolean batchOverlapsRange(WorkBatch batch, ChunkPos topLeft, ChunkPos bottomRight) {
        for (WorkUnit unit : batch.workUnits) {
            if (unitOverlapsRange(unit, topLeft, bottomRight)) {
                return true;
            }
        }
        return false;
    }

    void queueRangeReal(BlockPos topLeftBlock, BlockPos bottomRightBlock, QueuePass pass) {
        if (!pass.current()) {
            return;
        }

        final Instant start = Instant.now();
        final ChunkPos topLeft = ChunkPos.containing(topLeftBlock);
        final ChunkPos bottomRight = ChunkPos.containing(bottomRightBlock);

        // Differential cancel: a pan only moves the viewport by a few chunks, so
        // most in-flight batches still overlap the new range. Cancelling those
        // threw away their in-progress sampling (units only receive the
        // completed bit when they run uninterrupted), so every re-queue during
        // a drag restarted nearly the whole viewport from scratch. Instead,
        // cancel only the batches whose chunks all fall outside the new range;
        // overlapping batches keep running, and the queueForLevel probe below
        // re-issues exactly the chunks those batches have not completed yet.
        // Retained batches are also trimmed at unit granularity (see
        // cancelBatchesOutsideRange): without it, batches kept alive by one
        // still-visible chunk finish their off-screen units first, and the
        // FIFO executor runs them ahead of the freshly queued viewport work.
        cancelBatchesOutsideRange(topLeft, bottomRight, collectQueuedYs(topLeftBlock.getY()));

        if (!pass.current()) {
            return;
        }

        // Calculate new batches
        final List<ChunkPos> chunks = new ArrayList<>(ChunkPos.rangeClosed(topLeft, bottomRight).toList());
        // Drag deferral: while dragging, this pass queues only the viewport
        // biome layer (the detail layers wait for drag release, see
        // setDeferredLayersWhileDragging), and the fill order runs from the
        // viewport center outward so the area under the cursor materializes
        // first instead of trailing the drag direction row by row.
        final boolean deferDetailLayers = deferLayersWhileDragging;
        if (deferDetailLayers) {
            final int centerChunkX = (topLeft.x() + bottomRight.x()) >> 1;
            final int centerChunkZ = (topLeft.z() + bottomRight.z()) >> 1;
            chunks.sort(java.util.Comparator.comparingInt((ChunkPos c) ->
                    Math.max(Math.abs(centerChunkX - c.x()), Math.abs(centerChunkZ - c.z()))));
        }
        int units = 0;
        // Batches created by THIS pass (for the queue log): currentBatches also
        // holds retained in-flight batches from earlier passes.
        final int batchCountBefore;
        synchronized (currentBatches) {
            batchCountBefore = currentBatches.size();
        }

        // Capability flags of the adapter the compat registry selected for this
        // chunk generator.  Consulting them is what makes mod detection
        // observable: a mod-specific adapter is only selected while its mod is
        // installed and not disabled, so an absent/disabled mod falls back to
        // the vanilla adapter, whose flags are both true.
        final caeruleusTait.world.preview.compat.ChunkGeneratorAdapter adapter =
                sampleUtils == null ? null : sampleUtils.chunkGeneratorAdapter();
        final boolean structuresSupported = adapter == null || adapter.supportsStructures();
        final boolean heightmapSupported = adapter == null || adapter.supportsHeightmap();

        // Main biomes
        if (!pass.active()) {
            // Early abort: no batches were created for this range.  Clear the
            // dedup guard so the same range can be re-queued later (e.g. after
            // drag release).  Without this, lastQueuedTopLeft/BotRight would
            // still hold this range, and the dedup check in queueRange() would
            // skip it even though the work was never completed.
            resetQueuedRange(pass);
            return;
        }
        units += queueForLevel(pass, chunks, topLeftBlock.getY(), 4096, PreviewStorage.FLAG_BIOME,
                this::workUnitFactory, biomeRequiredLevel(), true);

        // Structures
        if (config.sampleStructures && structuresSupported && pass.active() && !deferDetailLayers) {
            units += queueForLevel(pass, chunks, 0, 256, PreviewStorage.FLAG_STRUCT_START, (pos, y) -> new StructStartWorkUnit(this, sampleUtils, pos, previewData));
        }

        // Height map. Also sampled when the noise-view terrain overlay is on:
        // the overlay needs the surface height of every visible column even if
        // the user never opened the heightmap view.  The terrain palette reads
        // absolute elevation for its land/water split and colour bands, so it
        // asks for the exact scan as well: the router estimate is a lower bound
        // (terrain sits above it, by about a dozen blocks on average), so on
        // its own it drops most lowland below sea level and paints forests as
        // water.  The estimate still prefills the frame while this scan runs.
        final boolean wantHeightLayer = config.sampleHeightmap || config.noiseTerrainOverlay
                || config.biomeTerrainPalette;
        // The biome view does not draw the height layer, but its hover,
        // measure and coordinate readouts read it; this opt-in keeps the cheap
        // estimate running when no exact height pass would.
        final boolean wantBiomeEstimate = config.surfaceEstimateFill
                && (config.surfaceEstimateBiomeView || config.biomeTerrainShading
                        || config.biomeTerrainPalette);
        final boolean wantHeightChunks = wantHeightLayer || wantBiomeEstimate;
        if (wantHeightChunks && heightmapSupported && pass.active() && sampleUtils.noiseGeneratorSettings() != null && !deferDetailLayers) {
            LongSet queuedChunks = new LongOpenHashSet(chunks.size());
            List<ChunkPos> heightMapChunks = new ArrayList<>(chunks.size());
            final int sectionSizeExponent = PreviewSection.SHIFT - PreviewSection.QUART_TO_SECTION_SHIFT;
            final int numChunks = PreviewSection.SECTION_SIZE >> (sectionSizeExponent - 4);
            for (ChunkPos c : chunks) {
                ChunkPos shifted = new ChunkPos((c.x() >> 4) << 4, (c.z() >> 4) << 4);
                if (queuedChunks.add(shifted.pack())) {
                    heightMapChunks.add(shifted);
                }
            }

            // Cheap prefiller: while the exact scan below is still working
            // through the viewport, put the router's surface estimate into the
            // same height channel so the map shows relief instead of empty
            // space.  Estimate marks are invisible to the queue probe, so the
            // exact pass still runs for every one of these chunks and replaces
            // the values.  Queued first because it is roughly an order of
            // magnitude cheaper per column than the Y scan.
            //
            // With no height layer requested, the estimate is the only writer
            // of this channel and the biome-view shading draws from it, so it
            // keeps the height-layer rank: it runs ahead of structures and
            // intersections instead of behind them.
            if (config.surfaceEstimateFill) {
                units += queueEstimateLevel(pass, heightMapChunks, numChunks);
            }

            if (wantHeightLayer) {
                units += queueForLevel(pass, heightMapChunks, 0, 1, PreviewStorage.FLAG_HEIGHT, (pos, y) -> {
                    final SamplingTier tier = samplingTier;
                    return bindTier(new HeightmapWorkUnit(this, tier.sampler(), sampleUtils, pos, numChunks, previewData), tier);
                });
            }
        } else if (wantHeightLayer && heightmapSupported && pass.active() && !deferDetailLayers) {
            units += queueForLevel(pass, chunks, 0, 64, PreviewStorage.FLAG_HEIGHT, (pos, y) -> {
                final SamplingTier tier = samplingTier;
                return bindTier(new SlowHeightmapWorkUnit(this, tier.sampler(), sampleUtils, pos, previewData), tier);
            });
        }

        // Intersections
        if (config.sampleIntersections && pass.active() && sampleUtils.noiseGeneratorSettings() != null && !deferDetailLayers) {
            LongSet queuedChunks = new LongOpenHashSet(chunks.size());
            List<ChunkPos> intersectChunks = new ArrayList<>(chunks.size());
            final int sectionSizeExponent = PreviewSection.SHIFT - PreviewSection.QUART_TO_SECTION_SHIFT;
            final int numChunks = PreviewSection.SECTION_SIZE >> (sectionSizeExponent - 4);
            for (ChunkPos c : chunks) {
                ChunkPos shifted = new ChunkPos((c.x() >> 4) << 4, (c.z() >> 4) << 4);
                if (queuedChunks.add(shifted.pack())) {
                    intersectChunks.add(shifted);
                }
            }
            units += queueForLevel(pass, intersectChunks, 0, 1, PreviewStorage.FLAG_INTERSECT, (pos, y) -> {
                final SamplingTier tier = samplingTier;
                return bindTier(new IntersectionWorkUnit(this, tier.sampler(), sampleUtils, pos, numChunks, previewData, Y_BLOCK_STRIDE), tier);
            });
        } else if (config.sampleIntersections && pass.active() && !deferDetailLayers) {
            units += queueForLevel(pass, chunks, 0, 64, PreviewStorage.FLAG_INTERSECT, (pos, y) -> {
                final SamplingTier tier = samplingTier;
                return bindTier(new SlowIntersectionWorkUnit(this, tier.sampler(), sampleUtils, pos, previewData, yMin(), yMax(), Y_BLOCK_STRIDE), tier);
            });
        }

        // Now sample adjacent levels
        if (config.backgroundSampleVertChunk && !config.buildFullVertChunk && !deferDetailLayers) {
            for (int y : genAdjacentYLevels(topLeftBlock.getY())) {
                if (!pass.active()) {
                    break;
                }
                units += queueForLevel(pass, chunks, y, 4096, PreviewStorage.FLAG_BIOME, this::workUnitFactory, biomeRequiredLevel());
            }
        }

        final Instant end = Instant.now();
        // currentBatches holds retained in-flight batches from previous passes
        // plus the ones this pass created; report both so the log line keeps
        // meaning "how much sampling is in flight" rather than implying every
        // listed batch was just queued.
        final int retainedBatches;
        final int newBatchCount;
        synchronized (currentBatches) {
            retainedBatches = currentBatches.size();
            newBatchCount = Math.max(0, retainedBatches - batchCountBefore);
        }
        LOGGER.info(
                "Queued {} chunks for generation using {} new batches ({} in flight) [{} ms] {}",
                units,
                newBatchCount,
                retainedBatches,
                Duration.between(start, end).abs().toMillis(),
                shouldEarlyAbortQueuing ? "{early abort}" : ""
        );
    }

    private WorkUnit workUnitFactory(ChunkPos pos, int y) {
        final SamplingTier tier = samplingTier;
        final ChunkSampler sampler = chooseSamplerForChunk(tier, pos, y);
        if (config.buildFullVertChunk) {
            return bindTier(new FullChunkWorkUnit(this, sampler, pos, sampleUtils, previewData, yMin(), yMax(), Y_BLOCK_STRIDE), tier);
        } else {
            return bindTier(new LayerChunkWorkUnit(this, sampler, pos, sampleUtils, previewData, y), tier);
        }
    }

    /**
     * Refinement stages only sample the lattice points the previous stage left
     * out.  A chunk that entered the viewport after that stage finished has no
     * prerequisite completion, so it falls back to the plain sampler of the
     * same density — the refinement would leave its remaining cells untouched.
     */
    private ChunkSampler chooseSamplerForChunk(SamplingTier tier, ChunkPos pos, int y) {
        if (!tier.isRefinement() || hasFillPrerequisite(tier, pos, y)) {
            return tier.sampler();
        }
        return tier.fallbackSampler();
    }

    private boolean hasFillPrerequisite(SamplingTier tier, ChunkPos pos, int y) {
        final PreviewStorage storage = previewStorage;
        if (storage == null || tier.prerequisite() == null) {
            return true;
        }
        // Full-column units mark their primary biome section at Y=0, not at the viewed Y.
        return storage.isChunkSampledAtLeast(
                QuartPos.fromSection(pos.x()),
                QuartPos.fromBlock(config.buildFullVertChunk ? 0 : y),
                QuartPos.fromSection(pos.z()),
                PreviewStorage.FLAG_BIOME,
                tier.prerequisite()
        );
    }

    /** Completion a biome pass at the current tier must demand before skipping a chunk. */
    private FillLevel biomeRequiredLevel() {
        final SamplingTier tier = samplingTier;
        return tier == null ? FillLevel.FULL : requiredLevel(tier);
    }

    /**
     * Binds a freshly constructed unit to the sampling tier it was built
     * from: the unit's sampler and its staged classification come from the
     * SAME immutable snapshot read, and a staged unit freezes the snapshot's
     * epoch so its batch is discarded if the tier moves before the results
     * are applied.  Nothing is re-read here, so a concurrent stage edge can
     * never produce a unit that sampled through a staged sampler but is
     * classified as final.
     */
    private WorkUnit bindTier(WorkUnit unit, SamplingTier tier) {
        unit.setFillStage(tier.level(), tier.finalStage(), tier.epoch());
        return unit;
    }

    /**
     * The y levels this pass queues biome units for: the viewport layer plus,
     * with background vertical sampling enabled, its adjacent layers.
     * Full-vertical batching anchors its units at y == 0.
     */
    private List<Integer> collectQueuedYs(int y) {
        if (config.buildFullVertChunk) {
            return List.of(0);
        }
        if (!config.backgroundSampleVertChunk) {
            return List.of(y);
        }
        // While dragging, the deferred pass queues only the viewport layer;
        // the unit trim must not cancel background layers this pass did not
        // queue (they would be cancel/requeue-churned on every drag pass).
        if (deferLayersWhileDragging) {
            return List.of(y);
        }
        final List<Integer> ys = new ArrayList<>(genAdjacentYLevels(y));
        ys.add(y);
        return ys;
    }

    /**
     * Chunk keys (packed) of the units in in-flight (unfinished, non-cancelled)
     * batches whose layer flag and y level match the level being queued.
     * Units of a retained batch continue sampling across a differential
     * re-queue; queueForLevel skips these chunks so the pass only submits work
     * that nothing else is doing.
     *
     * <p>The y match uses the same quantization the storage probe uses
     * ({@code QuartPos.fromBlock(probeY)}), so the in-flight set and the
     * completed-bit probe always agree on which layer a chunk belongs to.
     * Without it, a LayerChunk unit sampled for one y level would suppress
     * queuing for every other y level of the same chunk (rolling the map's
     * Y level or the background vertical-sampling loop would starve).
     *
     * <p>Finished batches are excluded: a failed batch's chunks must be
     * re-queueable by the next pass, and a successful batch's chunks are
     * already covered by the isChunkSampled probe.
     */
    private LongOpenHashSet collectInflightChunks(long flag, int probeY) {
        final LongOpenHashSet keys;
        synchronized (currentBatches) {
            if (currentBatches.isEmpty()) {
                return new LongOpenHashSet(0);
            }
            keys = new LongOpenHashSet(currentBatches.size() * 4);
            for (WorkBatch batch : currentBatches) {
                if (batch.isFinished() || batch.isCanceled()) {
                    continue;
                }
                for (WorkUnit unit : batch.workUnits) {
                    // Units cancelled by the pass trim (chunk left the range,
                    // or its y level is no longer queued) must not block
                    // re-queueing: the chunk is unsampled, and if the viewport
                    // comes back over it the next pass has to submit it again.
                    // Substitute units (the surface-estimate prefiller) are
                    // excluded as well: their data is provisional, so the exact
                    // pass must keep seeing the chunk as unsampled and sample
                    // it — counting them here would leave the estimate in place
                    // forever.
                    if (!unit.isCanceled() && !unit.isSubstituteSampling()
                            && unit.flags() == flag && unit.y() == probeY) {
                        keys.add(unit.chunk().pack());
                    }
                }
            }
        }
        return keys;
    }

    /**
     * In-flight counterpart of the estimate probe: anchors whose surface
     * estimate was submitted but has not completed yet.  The exact-pass
     * variant deliberately excludes substitute units; here they are the only
     * ones that matter, because a viewport re-queue before the queued estimate
     * runs would otherwise stack a second identical pass on top of it.
     */
    private LongOpenHashSet collectInflightEstimates() {
        final LongOpenHashSet keys;
        synchronized (currentBatches) {
            if (currentBatches.isEmpty()) {
                return new LongOpenHashSet(0);
            }
            keys = new LongOpenHashSet(currentBatches.size() * 2);
            for (WorkBatch batch : currentBatches) {
                if (batch.isFinished() || batch.isCanceled()) {
                    continue;
                }
                for (WorkUnit unit : batch.workUnits) {
                    if (!unit.isCanceled() && unit.isSubstituteSampling()
                            && unit.flags() == PreviewStorage.FLAG_HEIGHT && unit.y() == 0) {
                        keys.add(unit.chunk().pack());
                    }
                }
            }
        }
        return keys;
    }

    int queueForLevel(QueuePass pass, List<ChunkPos> chunks, int y, int maxBatchSize, long flag,
                      BiFunction<ChunkPos, Integer, WorkUnit> workUnitFactoryFunc) {
        // Detail layers (structures, heightmap, intersections) are only ever
        // filled at their target density; the staged fill drives the biome
        // layer alone.
        return queueForLevel(pass, chunks, y, maxBatchSize, flag, workUnitFactoryFunc, FillLevel.FULL);
    }

    int queueForLevel(QueuePass pass, List<ChunkPos> chunks, int y, int maxBatchSize, long flag,
                      BiFunction<ChunkPos, Integer, WorkUnit> workUnitFactoryFunc, FillLevel required) {
        return queueForLevel(pass, chunks, y, maxBatchSize, flag, workUnitFactoryFunc, required, false);
    }

    int queueForLevel(QueuePass pass, List<ChunkPos> chunks, int y, int maxBatchSize, long flag,
                      BiFunction<ChunkPos, Integer, WorkUnit> workUnitFactoryFunc, FillLevel required,
                      boolean visibleBiomes) {
        if (!pass.active()) return 0;
        WorkUnit[] toQueue = new WorkUnit[chunks.size()];
        int size = 0;
        // Chunks already being sampled by a retained in-flight batch (same
        // layer, same y): a differential re-queue keeps those batches running,
        // so re-submitting their chunks would duplicate the sampling work and
        // steal throughput from the newly exposed edge chunks.  Built once per
        // level; empty (and thus never consulted) when no batches are in flight.
        final int probeY = config.buildFullVertChunk ? 0 : y;
        final LongOpenHashSet inflight = collectInflightChunks(flag, probeY);
        // No completedSynchro here: the probe below is a read-only storage
        // lookup (isChunkSampledAtLeast never creates blocks or sections), and units
        // are only constructed on a probe miss, outside any lock.  The old
        // code held completedSynchro while constructing units, which itself
        // takes section monitors, so dropping the outer lock cannot introduce
        // a deadlock.  A batch completing a chunk between the probe and
        // queueing at worst causes one redundant re-sample (sampling is
        // idempotent); the secondary isCompleted() check after construction
        // covers the cheap direction of that race.
        // Note: FullChunkWorkUnit anchors its primary section at y == 0, so
        // probe at 0 when full-vertical batching is enabled.  Every other call
        // site passes y == 0 or builds layer units anchored at y.
        for (ChunkPos chunkPos : chunks) {
            if (!pass.active()) return 0;
            // Cheap read-only probe: skip chunks that already reached the
            // completion level this pass needs, without constructing a
            // WorkUnit (its constructor does storage.section4: layer-map
            // monitor + PreviewBlock monitor + possible section creation).
            if (previewStorage.isChunkSampledAtLeast(
                    QuartPos.fromSection(chunkPos.x()),
                    QuartPos.fromBlock(probeY),
                    QuartPos.fromSection(chunkPos.z()),
                    flag,
                    required
            )) {
                continue;
            }
            // Skip chunks an in-flight batch of this layer is already sampling.
            if (!inflight.isEmpty() && inflight.contains(chunkPos.pack())) {
                continue;
            }
            WorkUnit workUnit = workUnitFactoryFunc.apply(chunkPos, y);
            if (workUnit.isCompleted()) {
                continue;
            }
            toQueue[size++] = workUnit;
        }

        if (size == 0 || !pass.active()) {
            return 0;
        }

        // Sort once around the center of the missing chunks. On a differential
        // queue this can be the newly exposed edge, not the viewport center.
        if (size > 2) {
            // Compute viewport center from chunk positions
            long sumX = 0, sumZ = 0;
            for (int i = 0; i < size; i++) {
                sumX += toQueue[i].chunk().x();
                sumZ += toQueue[i].chunk().z();
            }
            final int centerX = (int)(sumX / size);
            final int centerZ = (int)(sumZ / size);

            // Sort by Chebyshev distance (square ring pattern) with deterministic
            // secondary keys (X then Z) to satisfy the Java comparator contract.
            // Using random for same-band ordering violates transitivity/reflexivity
            // and causes IllegalArgumentException: Comparison method violates its
            // general contract!
            java.util.Arrays.sort(toQueue, 0, size, (a, b) -> {
                int distA = Math.max(Math.abs(a.chunk().x() - centerX), Math.abs(a.chunk().z() - centerZ));
                int distB = Math.max(Math.abs(b.chunk().x() - centerX), Math.abs(b.chunk().z() - centerZ));
                if (distA != distB) return Integer.compare(distA, distB);
                // Same band: deterministic order by X then Z for stability
                int xDiff = Integer.compare(a.chunk().x(), b.chunk().x());
                if (xDiff != 0) return xDiff;
                return Integer.compare(a.chunk().z(), b.chunk().z());
            });
        }

        if (!pass.active()) return 0;
        // A worker publishes only after its entire batch finishes. Give the visible
        // biome layer one short center-first wave, then resume throughput-sized
        // batches. Background levels and single-region work keep their old sizes.
        final int threads = Math.max(1, config.numThreads());
        final int batchSize = maxBatchSize == 1 ? 1 : Math.max(16, Math.min(maxBatchSize, size / (threads * 2)));
        final int firstSize = 16;
        final int firstBatches = visibleBiomes && batchSize > firstSize ? threads : 0;
        final int remaining = size - firstBatches * firstSize;
        // Spread the tail across up to eight waves for load balancing. Keep
        // at least 16 units per batch unless the caller's hard cap requires more batches.
        final int tailBatches = firstBatches == 0 ? (remaining - 1) / batchSize + 1
                : Math.max(Math.min(threads * 8, remaining / firstSize), (remaining - 1) / maxBatchSize + 1);
        final WorkBatch[] batches = new WorkBatch[firstBatches + tailBatches];
        int offset = 0;
        for (int i = 0; i < batches.length; ++i) {
            final int count = firstBatches == 0 ? Math.min(size - offset, batchSize)
                    : i < firstBatches ? firstSize : (size - offset - 1) / (batches.length - i) + 1;
            if (batchSize == 1) {
                batches[i] = new WorkBatch(List.of(toQueue[offset]), completedSynchro, previewData);
            } else {
                final List<WorkUnit> units = new ArrayList<>(count);
                for (int j = 0; j < count; ++j) units.add(toQueue[offset + j]);
                batches[i] = new WorkBatch(units, completedSynchro, previewData);
            }
            offset += count;
        }

        if (!pass.active()) return 0;
        // Only abandon local work. Once submission starts, register every accepted
        // batch so differential cancellation and in-flight probes can see it.
        // Write-side staleness guard: batches capture the epoch at queue time
        // and refuse to write results that outlive their worldgen context.
        // Attached BEFORE submission so no task can ever run with the guard
        // uninstalled (isStale() is false while the supplier is unattached),
        // and so the submit happens-before edge publishes the supplier to
        // the worker thread.
        for (WorkBatch batch : batches) {
            batch.attachEpochGuard(sessionEpoch::get, pass.epoch);
            // A batch carrying any staged unit is invalidated together with
            // its stage: the guard captures the tier epoch frozen in the unit
            // itself, so a batch whose units were bound before the stage
            // moved is stale no matter when it is submitted or finishes
            // relative to the stage edge.  The final gate is
            // WorkBatch.process, which re-checks this guard (and the worldgen
            // epoch) under completedSynchro before applying results.
            for (WorkUnit unit : batch.workUnits) {
                if (unit.isStagedSampling()) {
                    batch.attachTierGuard(dragTierEpoch::get, unit.tierEpoch());
                    break;
                }
            }
        }
        ExecutorService submittedExecutor = null;
        int accepted = 0;
        try {
            synchronized (futures) {
                // Capture the pool identity so a suspend/resume between submit and
                // registration cannot leave a canceled old-pool batch in-flight.
                submittedExecutor = executorService;
                if (submittedExecutor == null || submittedExecutor.isShutdown() || !pass.active()) {
                    return 0;
                }
                for (WorkBatch batch : batches) {
                    // Layer rank and sequence preserve layer priority and spiral order.
                    final long flags = batch.workUnits.get(0).flags();
                    final Future<?> future = submittedExecutor.submit(
                            new PrioritizedWorkTask(workLayerRank(flags), workerSubmitSeq.getAndIncrement(), batch::process));
                    ++accepted;
                    futures.add(future);
                }
            }
        } finally {
            // Also track a partially accepted prefix; let the original submit failure
            // reach the wrapper. Never acquire currentBatches while holding futures.
            if (accepted > 0) {
                registerSubmittedBatches(pass, submittedExecutor, Arrays.asList(batches).subList(0, accepted));
            }
        }

        return size;
    }

    /**
     * Queues the surface-estimate prefiller for the given heightmap chunks.
     *
     * <p>Deliberately simpler than {@link #queueForLevel}: it owns no real
     * completion state, so there is nothing to probe for "sampled".  It does
     * consult the estimate marks, though: a chunk already estimated at this
     * lattice density is skipped, so repeated viewport queues (dragging)
     * cannot re-estimate the same area over and over.</p>
     *
     * @return number of work units queued
     */
    int queueEstimateLevel(QueuePass pass, List<ChunkPos> chunks, int numChunks) {
        if (!pass.active()) return 0;
        if (chunks.isEmpty()) {
            return 0;
        }
        final SamplingTier tier = samplingTier;
        final FillLevel level = tier.level();
        final LongOpenHashSet inflight = collectInflightEstimates();
        final List<ChunkPos> ordered = new ArrayList<>(chunks.size());
        int minChunkX = Integer.MAX_VALUE;
        int maxChunkX = Integer.MIN_VALUE;
        int minChunkZ = Integer.MAX_VALUE;
        int maxChunkZ = Integer.MIN_VALUE;
        for (ChunkPos chunkPos : chunks) {
            if (!pass.active()) return 0;
            if (inflight.contains(chunkPos.pack())) {
                continue;
            }
            // Exact data wins: a chunk that already carries its real height
            // completion must not pay for another estimate pass.
            if (previewStorage.isChunkSampled(
                    QuartPos.fromSection(chunkPos.x()),
                    QuartPos.fromBlock(0),
                    QuartPos.fromSection(chunkPos.z()),
                    PreviewStorage.FLAG_HEIGHT)) {
                continue;
            }
            // The same chunk at the same lattice density is already estimated:
            // the drag path re-queues the viewport every ~50 ms, and without
            // this check every re-queue would re-estimate the whole map.
            if (previewStorage.isChunkEstimatedAt(
                    QuartPos.fromSection(chunkPos.x()),
                    QuartPos.fromSection(chunkPos.z()),
                    level)) {
                continue;
            }
            ordered.add(chunkPos);
            minChunkX = Math.min(minChunkX, chunkPos.x());
            maxChunkX = Math.max(maxChunkX, chunkPos.x());
            minChunkZ = Math.min(minChunkZ, chunkPos.z());
            maxChunkZ = Math.max(maxChunkZ, chunkPos.z());
        }
        if (ordered.isEmpty()) {
            return 0;
        }

        // Group the units by SurfaceEstimateField region before batching.
        // Each worker thread owns one region cache, and a batch is processed
        // by one thread: if its units are spread over many regions the field
        // is rebuilt at every border crossing, while region-clustered batches
        // fill each 512x512-block grid once.  Regions are visited from the
        // viewport centre outward, so the prefill still starts under the
        // cursor even though the batches are region-shaped.
        final int centerChunkX = (minChunkX + maxChunkX) >> 1;
        final int centerChunkZ = (minChunkZ + maxChunkZ) >> 1;
        ordered.sort((a, b) -> compareEstimateRegions(a, b, centerChunkX, centerChunkZ));

        // Keep each field region on one worker, including partially cached
        // regions whose surviving anchors no longer fill a four-unit batch.
        final int batchSize = 4;
        final List<WorkBatch> batches = new ArrayList<>((ordered.size() + batchSize - 1) / batchSize);
        List<WorkUnit> current = null;
        int batchRegionX = 0;
        int batchRegionZ = 0;
        for (ChunkPos chunkPos : ordered) {
            if (!pass.active()) return 0;
            final int regionX = Math.floorDiv(chunkPos.x(), ESTIMATE_REGION_CHUNKS);
            final int regionZ = Math.floorDiv(chunkPos.z(), ESTIMATE_REGION_CHUNKS);
            if (current == null || current.size() >= batchSize
                    || regionX != batchRegionX || regionZ != batchRegionZ) {
                if (current != null) batches.add(new WorkBatch(current, completedSynchro, previewData));
                current = new ArrayList<>(batchSize);
                batchRegionX = regionX;
                batchRegionZ = regionZ;
            }
            final SurfaceEstimateWorkUnit unit = new SurfaceEstimateWorkUnit(
                    this, tier.sampler(), sampleUtils, chunkPos, numChunks, previewData);
            bindTier(unit, tier);
            current.add(unit);
        }
        // WorkBatch snapshots its task group in the constructor, after the last anchor is added.
        if (current != null) batches.add(new WorkBatch(current, completedSynchro, previewData));

        // Rank 1 (same layer as the exact height pass) but submitted first:
        // the executor orders by (rank, sequence), so within the height layer
        // these run ahead of the exact batches queued right after them.  With
        // no height pass to precede (biome view), rank 1 still places the
        // estimate ahead of structures and intersections (rank 2): the
        // biome-view shading draws from it, so it is visible work.
        final int rank = workLayerRank(PreviewStorage.FLAG_HEIGHT);
        ExecutorService submittedExecutor = null;
        int accepted = 0;
        try {
            synchronized (futures) {
                submittedExecutor = executorService;
                if (submittedExecutor == null || submittedExecutor.isShutdown() || !pass.active()) {
                    return 0;
                }
                for (WorkBatch batch : batches) {
                    // Region construction above always creates nonempty batches.
                    batch.attachEpochGuard(sessionEpoch::get, pass.epoch);
                    for (WorkUnit unit : batch.workUnits) {
                        if (unit.isStagedSampling()) {
                            batch.attachTierGuard(dragTierEpoch::get, unit.tierEpoch());
                            break;
                        }
                    }
                    final Future<?> future = submittedExecutor.submit(
                            new PrioritizedWorkTask(rank, workerSubmitSeq.getAndIncrement(), batch::process));
                    ++accepted;
                    futures.add(future);
                }
            }
        } finally {
            // Do not register the rejected batch or the never-submitted tail.
            if (accepted > 0) {
                registerSubmittedBatches(pass, submittedExecutor, batches.subList(0, accepted));
            }
        }
        return ordered.size();
    }

    /** Called only after releasing futures, including when a later submit fails. */
    private void registerSubmittedBatches(QueuePass pass, ExecutorService submittedExecutor,
                                          List<WorkBatch> batches) {
        synchronized (currentBatches) {
            currentBatches.addAll(batches);
            // Suspend preserves the epoch but replaces pools; an in-place rebuild
            // preserves pools but advances the epoch. Both invalidate late registration.
            if (!pass.current() || submittedExecutor.isShutdown()) {
                batches.forEach(WorkBatch::cancel);
            }
        }
    }

    /**
     * Orders estimate units so one batch stays inside as few field regions as
     * possible, while regions nearest the viewport centre are queued first.
     */
    private static int compareEstimateRegions(ChunkPos a, ChunkPos b,
                                              int centerChunkX, int centerChunkZ) {
        final int centerRegionX = Math.floorDiv(centerChunkX, ESTIMATE_REGION_CHUNKS);
        final int centerRegionZ = Math.floorDiv(centerChunkZ, ESTIMATE_REGION_CHUNKS);
        final int arx = Math.floorDiv(a.x(), ESTIMATE_REGION_CHUNKS);
        final int arz = Math.floorDiv(a.z(), ESTIMATE_REGION_CHUNKS);
        final int brx = Math.floorDiv(b.x(), ESTIMATE_REGION_CHUNKS);
        final int brz = Math.floorDiv(b.z(), ESTIMATE_REGION_CHUNKS);
        final int aDistance = Math.max(Math.abs(arx - centerRegionX), Math.abs(arz - centerRegionZ));
        final int bDistance = Math.max(Math.abs(brx - centerRegionX), Math.abs(brz - centerRegionZ));
        if (aDistance != bDistance) {
            return Integer.compare(aDistance, bDistance);
        }
        if (arx != brx) {
            return Integer.compare(arx, brx);
        }
        if (arz != brz) {
            return Integer.compare(arz, brz);
        }
        if (a.x() != b.x()) {
            return Integer.compare(a.x(), b.x());
        }
        return Integer.compare(a.z(), b.z());
    }

    private List<Integer> genAdjacentYLevels(int y) {
        final int yMin = yMin();
        final int yMax = yMax();

        final List<Integer> res = new ArrayList<>();

        final int max = dimensionType.height() / Y_BLOCK_STRIDE + 1; // Full height
        for (int i = 1; i <= max; ++i) {
            int y1 = y + i * Y_BLOCK_STRIDE;
            int y2 = y - i * Y_BLOCK_STRIDE;
            if (y2 >= yMin) {
                res.add(y2);
            }
            if (y1 <= yMax) {
                res.add(y1);
            }
            if (y1 > yMax && y2 < yMin) {
                break;
            }
        }

        return res;
    }

    public int yMin() {
        return dimensionType == null ? 0 : dimensionType.minY();
    }

    public int yMax() {
        return yMin() + (dimensionType == null ? 256 : dimensionType.height());
    }

    /**
     * Sea level of the current dimension, used by the noise-view terrain
     * overlay to classify water columns. Falls back to the vanilla overworld
     * default for the window before worldgen setup completes.
     */
    public int seaLevel() {
        return chunkGenerator != null ? chunkGenerator.getSeaLevel() : 63;
    }

    /**
     * Whether the current dimension's worldgen fluid is water.
     * <p>
     * The terrain overlay classifies "below sea level" as water, which only
     * holds where the dimension actually fills its basins with water. The
     * Nether's default fluid is lava and its sea level is 32, so without this
     * check every nether column whose surface sits below y=32 would be tinted
     * as an ocean and outlined along the y=32 height contour; the End reports
     * sea level 0 and would tint its void floor.
     * </p>
     */
    public boolean hasWaterSea() {
        final SampleUtils utils = sampleUtils;
        final NoiseGeneratorSettings settings = utils == null ? null : utils.noiseGeneratorSettings();
        return settings == null || settings.defaultFluid().is(Blocks.WATER);
    }

    public PreviewStorage previewStorage() {
        return previewStorage;
    }

    public boolean isSetup() {
        return executorService != null;
    }

    /**
     * Returns the total number of batches currently queued or being processed.
     */
    public int activeBatchCount() {
        synchronized (currentBatches) {
            return (int) currentBatches.stream().filter(b -> !b.isCanceled() && !b.isFinished()).count();
        }
    }

    /**
     * Returns the total number of work units in all active batches.
     */
    public int activeWorkUnitCount() {
        synchronized (currentBatches) {
            return currentBatches.stream()
                    .filter(b -> !b.isCanceled() && !b.isFinished())
                    .mapToInt(b -> b.workUnits.size())
                    .sum();
        }
    }

    /**
     * Returns the number of configured sampling threads.
     */
    public int threadCount() {
        return config.numThreads();
    }

    /**
     * Returns whether the queue is currently running.
     */
    public boolean isQueueRunning() {
        return queueIsRunning;
    }

    public WorldPreviewConfig config() {
        return config;
    }

    /**
     * This resource manager can access images in datapacks, while the
     * one provided in the GUI Minecraft class can't.
     */
    public ResourceManager sampleResourceManager() {
        return sampleUtils.resourceManager();
    }

    public SampleUtils sampleUtils() {
        return sampleUtils;
    }

    /**
     * Identity cache of biome holder to biome2Id id for the current
     * {@link PreviewData}, or {@code null} while no worldgen state is active.
     * Read-only for consumers; lifecycle is owned by changeWorldGenState/cancel.
     */
    public @Nullable Map<Holder<Biome>, Short> biomeHolderIdCache() {
        return biomeHolderIdCache;
    }

    public WorldgenContext worldgenContext() {
        return worldgenContext;
    }

    /** Opens an analysis session backed by the current world sampler. */
    public AnalysisSession openAnalysisSession(AnalysisRequest request) {
        // Analysis must not observe the drag tier's coarse marks or coarse
        // values mid-session: end any active drag session first so the marks
        // are dropped and the next pass refines at full resolution.  The
        // display state dies with the screen, so clear the deferred flag too.
        exitDragTier();
        deferLayersWhileDragging = false;
        if (sampleUtils == null || previewStorage == null || worldgenContext == null) {
            throw new IllegalStateException("world generation state is not initialized");
        }
        if (request.seed() != worldgenContext.seed()) {
            throw new IllegalArgumentException("request seed does not match active preview context; use a seed-scoped context");
        }
        // Independent storage: analysis must not write into live preview storage.
        PreviewStorage analysisStorage = new PreviewStorage(
                worldgenContext.dimensionType().minY(),
                worldgenContext.dimensionType().minY() + worldgenContext.dimensionType().height()
        );
        return openAnalysisSession(request, worldgenContext, analysisStorage, false);
    }

    /** Opens an analysis session using a caller-owned, seed-specific context. */
    public AnalysisSession openAnalysisSession(AnalysisRequest request, WorldgenContext context) {
        return openAnalysisSession(request, context, true);
    }

    /**
     * Opens an analysis session.
     *
     * @param ownsContext when true, the session will close {@code context} on session close.
     *                    Live-preview sessions must pass false so WorkManager retains ownership.
     */
    public AnalysisSession openAnalysisSession(AnalysisRequest request, WorldgenContext context, boolean ownsContext) {
        if (context == null) throw new IllegalArgumentException("analysis context is unavailable");
        if (request.seed() != context.seed()) {
            throw new IllegalArgumentException("request seed does not match analysis context");
        }
        PreviewStorage storage = ownsContext
                ? new PreviewStorage(context.dimensionType().minY(), context.dimensionType().minY() + context.dimensionType().height())
                : previewStorage;
        if (storage == null) {
            storage = new PreviewStorage(context.dimensionType().minY(), context.dimensionType().minY() + context.dimensionType().height());
        }
        return openAnalysisSession(request, context, storage, ownsContext);
    }

    private AnalysisSession openAnalysisSession(AnalysisRequest request, WorldgenContext context,
                                                PreviewStorage storage) {
        // Shared live-preview context must not be closed by the analysis session.
        return openAnalysisSession(request, context, storage, context != worldgenContext);
    }

    private AnalysisSession openAnalysisSession(AnalysisRequest request, WorldgenContext context,
                                                PreviewStorage storage, boolean ownsContext) {
        if (previewData == null) {
            throw new IllegalStateException("preview data is not initialized");
        }
        TaskScheduler scheduler = new TaskScheduler(Math.max(1, config.numThreads()));
        try {
            // Live-preview sessions may reuse already-sampled biome/height facts
            // from the shared preview storage instead of recomputing them.
            AnalysisSession session = new AnalysisSession(
                    request, context, scheduler, storage, previewData, ownsContext,
                    ownsContext ? null : previewStorage);
            // Lineage: remember which worldgen epoch + identity produced this
            // session so stale results can be detected before they are used.
            session.attachOrigin(sessionEpoch.get(), context.identity().shortKey());
            return session;
        } catch (java.io.IOException error) {
            scheduler.close();
            throw new IllegalStateException("unable to create analysis sampler", error);
        }
    }

    /** Converts an existing viewport into an analysis request without changing viewport queueing.
     *
     * <p>Consumes the previously-inert config fields {@code analysisDefaultSampleStep}
     * (values &gt; 1 force a fixed sampling step in blocks; 1 keeps the zoom-adaptive
     * default) and {@code analysisMaxRegionBlocks} (caps the analyzed area so the
     * sample count stays within the configured budget).</p>
     */
    public AnalysisRequest analysisRequest(BlockPos topLeftBlock, BlockPos bottomRightBlock) {
        if (worldOptions == null || levelStem == null) {
            throw new IllegalStateException("world generation state is not initialized");
        }
        String dimension = levelStem.type().unwrapKey()
                .map(key -> key.identifier().toString())
                .orElseThrow(() -> new IllegalStateException("world dimension has no identifier"));

        // Region cap: clamp the requested area to analysisMaxRegionBlocks (block area).
        BlockPos clampedTopLeft = topLeftBlock;
        BlockPos clampedBottomRight = bottomRightBlock;
        long maxSide = (long) Math.floor(Math.sqrt(Math.max(1.0, (double) config.analysisMaxRegionBlocks)));
        long width = (long) bottomRightBlock.getX() - topLeftBlock.getX();
        long height = (long) bottomRightBlock.getZ() - topLeftBlock.getZ();
        if (width > maxSide || height > maxSide) {
            long centerX = ((long) topLeftBlock.getX() + bottomRightBlock.getX()) / 2L;
            long centerZ = ((long) topLeftBlock.getZ() + bottomRightBlock.getZ()) / 2L;
            int half = (int) Math.min(maxSide / 2L, Integer.MAX_VALUE / 4L);
            clampedTopLeft = new BlockPos((int) (centerX - half), topLeftBlock.getY(), (int) (centerZ - half));
            clampedBottomRight = new BlockPos((int) (centerX + half), topLeftBlock.getY(), (int) (centerZ + half));
            LOGGER.info("Analysis region clamped to {}x{} blocks (analysisMaxRegionBlocks={})",
                    maxSide, maxSide, config.analysisMaxRegionBlocks);
        }

        int step = config.analysisDefaultSampleStep > 1
                ? config.analysisDefaultSampleStep
                : Math.max(1, renderSettings.quartStride() * 4);
        return new AnalysisRequest(
                worldOptions.seed(),
                dimension,
                Region.of(clampedTopLeft.getX(), clampedTopLeft.getZ(), clampedBottomRight.getX(), clampedBottomRight.getZ()),
                clampedTopLeft.getY(),
                step,
                config.sampleHeightmap,
                config.sampleIntersections,
                config.storeNoiseSamples);
    }
}
