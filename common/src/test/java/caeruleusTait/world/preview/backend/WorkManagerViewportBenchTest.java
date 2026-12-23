// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend;

import caeruleusTait.world.preview.RenderSettings;
import caeruleusTait.world.preview.WorldPreview;
import caeruleusTait.world.preview.WorldPreviewConfig;
import caeruleusTait.world.preview.backend.color.PreviewData;
import caeruleusTait.world.preview.backend.sampler.FullQuartSampler;
import caeruleusTait.world.preview.backend.storage.PreviewSection;
import caeruleusTait.world.preview.backend.storage.PreviewStorage;
import caeruleusTait.world.preview.backend.worker.FullChunkWorkUnit;
import caeruleusTait.world.preview.backend.worker.LayerChunkWorkUnit;
import caeruleusTait.world.preview.backend.worker.SampleUtils;
import caeruleusTait.world.preview.backend.worker.WorkBatch;
import caeruleusTait.world.preview.backend.worker.WorkUnit;
import caeruleusTait.world.preview.backend.worker.gpu.GpuHeightScan26;
import caeruleusTait.world.preview.backend.worker.gpu.GpuPolicy;
import caeruleusTait.world.preview.domain.task.TaskState;
import caeruleusTait.world.preview.testing.TestBootstrap;
import it.unimi.dsi.fastutil.objects.Object2ShortOpenHashMap;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.QuartPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterList;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.Isolated;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Real headless CPU chain: queueRange -> production single queue pool ->
 * production ranked worker pool -> real Layer/FullChunkWorkUnit.work ->
 * WorkBatch.process -> storage values, completion bits and write versions.
 * No work unit, result application, comparator, batch size or worker policy is replaced.
 *
 * <p>Only world/server setup is bypassed, as in SampleUtilsBatchTest: inject a
 * real vanilla source, seeded RandomState and uncached climate sampler. Bootstrap,
 * fixture/worldgen construction, worker prestart and the reference verification
 * are outside the timers; request enqueue, preparation, sampling and publishing
 * are inside. Every repeat has empty storage, so this is not a cache-hit benchmark.
 * GPU policy is OFF unless explicitly running the separate Vulkan comparison.</p>
 *
 * <p>Performance selector: {@code *WorkManagerViewportBenchTest.benchmarkViewportCpuChain}.
 * Set {@code worldpreview.viewportBench=true} in the TEST JVM (Gradle does not
 * automatically forward daemon -D properties). Defaults: 32 chunks (8x4), seed 42,
 * Y=64, full quart lattice, 2 warmups, 5 measured repeats, production thread count.
 * Properties under {@code worldpreview.viewportBench.}: chunks=32..16384 (powers of two),
 * threads, warmup (>=1), repeats (>=3), timeoutSeconds (default 120),
 * raw=false, fullVertical=false, pan=false. Raw/full modes default to four
 * chunks and accept 1..64; full vertical uses -64..320 inclusive, step 8.
 * duringPreparation=true instead injects a pan at constructor 64 of 4096.
 * Pan schedules an actual smaller, disjoint viewport request at +50ms and records
 * the actual request timestamp and queue/worker state, even if the old work has
 * already finished. Gated correctness regressions are NOT performance samples.</p>
 *
 * <p>Observation limits: first/all completion timestamps are publish-edge
 * observations from notifyWrite(), not individual completion-bit store times.
 * A read-only completion probe is included in the timed worker path. Large
 * static biome runs also record one ChunkPos per unit on the sampling thread
 * so the oracle can replay vanilla R-tree tie breaking in each worker's order.
 * Total drain observes all queue AND worker futures, not isIdle alone (its
 * queue-start window is covered below). Constructor metrics count the real
 * WorkUnit constructor's section4 calls on the queue thread and time that storage
 * call, not the entire private factory. Construction timestamps come from real
 * WorkUnit.taskCreatedAtNanos. Batch-registration timestamps are after submit;
 * there is no claim to separate sort, submission, sampler CPU time or scheduler
 * latency. Epoch-stale batches and off-latest-viewport units are distinct counts;
 * neither is inferred from cancellation. No thread-CPU/allocation number is invented.</p>
 *
 * <p>FullChunkWorkUnit grants completion ONLY at its primary Y=0 biome section;
 * all other layers and raw channels are validated by every cell and writeVersion,
 * not by demanding completion bits production never grants there.</p>
 */
@Isolated("Owns WorldPreview singleton and CPU/GPU system policy for this fixture")
@Execution(ExecutionMode.SAME_THREAD)
class WorkManagerViewportBenchTest {
    private static final long SEED = 42L;
    private static final int Y_MIN = -64;
    private static final int Y_MAX = 320;
    private static final int VIEW_Y = 64;
    private static final String PREFIX = "worldpreview.viewportBench";
    private static final long[] CHANNELS = {
            PreviewStorage.FLAG_BIOME,
            PreviewStorage.FLAG_NOISE_TEMPERATURE, PreviewStorage.FLAG_NOISE_HUMIDITY,
            PreviewStorage.FLAG_NOISE_CONTINENTALNESS, PreviewStorage.FLAG_NOISE_EROSION,
            PreviewStorage.FLAG_NOISE_DEPTH, PreviewStorage.FLAG_NOISE_WEIRDNESS
    };
    private static final double[] RAW_FACTORS = {1, 1, 0.5, 1, 0.5, 0.75};

    private static HolderLookup.Provider lookup;
    private static NoiseGeneratorSettings noiseSettings;
    private static MultiNoiseBiomeSource biomeSource;
    private static Climate.ParameterList<Holder<Biome>> parameters;
    private WorldPreview previousPreview;
    private String previousGpuProperty;
    private boolean previousGpuAllowed;

    @BeforeAll
    static void bootstrap() {
        // Deliberately fail rather than GPU-assumption-skip ordinary CPU coverage.
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        lookup = VanillaRegistries.createWorldLookup();
        noiseSettings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
        parameters = new MultiNoiseBiomeSourceParameterList(MultiNoiseBiomeSourceParameterList.Preset.OVERWORLD,
                lookup.lookupOrThrow(Registries.BIOME)).parameters();
        biomeSource = MultiNoiseBiomeSource.createFromList(parameters);
    }

    @BeforeEach
    void installCpuFixture() throws Exception {
        previousPreview = WorldPreview.get();
        previousGpuProperty = System.getProperty(GpuPolicy.PROPERTY);
        previousGpuAllowed = (Boolean) get(GpuPolicy.class, null, "allowed");
        TestBootstrap.installWorldPreview(false);
        System.setProperty(GpuPolicy.PROPERTY, "false");
        GpuPolicy.configure(false);
    }

    @AfterEach
    void restoreGlobals() throws Exception {
        try {
            if (previousGpuProperty == null) System.clearProperty(GpuPolicy.PROPERTY);
            else System.setProperty(GpuPolicy.PROPERTY, previousGpuProperty);
            GpuPolicy.configure(previousGpuAllowed);
        } finally {
            set(WorldPreview.class, null, "INSTANCE", previousPreview);
        }
    }

    @Test
    void queueStartWindowStillRequiresEveryTargetCellAndCompletion() throws Exception {
        try (Fixture f = new Fixture(new Mode(false, false), 1, false)) {
            final Viewport target = new Viewport(-1, -1, 2, 2);
            final Gate queueStart = f.gate();
            f.queuePool.submit(queueStart::stopHere);
            queueStart.awaitEntered();
            final Watch watch = f.watch(target);
            f.manager.queueRange(target.topLeft(), target.bottomRight());
            assertFalse(f.manager.isQueueRunning(), "wrapper cannot have started behind the gate");
            assertFalse(f.allFuturesDone(), "queue future, not isIdle, covers the start window");
            assertEquals(0, watch.completed(f.storage));
            assertEquals(0, f.storage.writeCounter());
            queueStart.release();
            f.awaitDrain();
            f.verify(watch);
            assertEquals(target.chunks(), f.storage.constructorCalls.get());
            assertEquals(target.chunks(), f.units().size());
            assertTrue(f.units().stream().allMatch(u -> u.state() == TaskState.COMPLETED));
        }
    }

    @Test
    void latestSmallViewportSurvivesAnOldRequestStillConstructing() throws Exception {
        try (Fixture f = new Fixture(new Mode(false, false), 1, false)) {
            final Viewport old = new Viewport(-2, -2, 4, 4);
            final Viewport latest = new Viewport(80, -40, 2, 1);
            final Gate preparing = f.gate();
            f.storage.prepareViewport = old;
            f.storage.prepareGate = preparing;
            final Watch watch = f.watch(latest);
            f.manager.queueRange(old.topLeft(), old.bottomRight());
            preparing.awaitEntered(); // Inside a real WorkUnit ctor; old preparation is unfinished.
            assertTrue(f.manager.isQueueRunning());
            f.manager.queueRange(latest.topLeft(), latest.bottomRight());
            assertEquals(latest.topLeft(), get(WorkManager.class, f.manager, "pendingTopLeft"));
            assertEquals(latest.bottomRight(), get(WorkManager.class, f.manager, "pendingBottomRight"));
            assertEquals(true, get(WorkManager.class, f.manager, "shouldEarlyAbortQueuing"));
            preparing.release();
            f.awaitDrain();
            f.verify(watch);
            assertNull(get(WorkManager.class, f.manager, "pendingTopLeft"));
            assertNull(get(WorkManager.class, f.manager, "pendingBottomRight"));
            final int constructed = f.storage.constructorCalls.get();
            assertEquals(latest.chunks() + 1, constructed, "stop after the constructor already in progress");
            assertEquals(0, f.stats(latest).offLatestUnits(), "obsolete work must not be submitted");
            System.out.printf(Locale.ROOT,
                    "[WP-VIEWPORT] correctness phase=pending-during-construction,constructors=%d,latest_chunks=%d,"
                            + "registered_old_units=%d%n", constructed, latest.chunks(), f.stats(latest).offLatestUnits());
        }
    }

    @Test
    void returningToOriginalRangeWhilePreparingKeepsTheLatestRequest() throws Exception {
        try (Fixture f = new Fixture(new Mode(false, false), 1, false)) {
            final Viewport target = new Viewport(-2, -2, 4, 4);
            final Viewport away = new Viewport(80, -40, 2, 1);
            final Watch watch = f.watch(target);
            final Gate preparing = f.gate();
            f.storage.prepareViewport = target;
            f.storage.prepareGate = preparing;
            f.manager.queueRange(target.topLeft(), target.bottomRight());
            preparing.awaitEntered();
            f.manager.queueRange(away.topLeft(), away.bottomRight());
            f.manager.queueRange(target.topLeft(), target.bottomRight());
            assertEquals(target.topLeft(), get(WorkManager.class, f.manager, "pendingTopLeft"));
            preparing.release();
            f.awaitDrain();
            f.verify(watch);
            assertEquals(1 + target.chunks(), f.storage.constructorCalls.get());
            assertEquals(target.chunks(), f.units().size());
            assertEquals(0, f.stats(target).offLatestUnits());
        }
    }

    @Test
    void latestViewportCancelsAlreadySubmittedOldWorkWithoutFalseCompletion() throws Exception {
        try (Fixture f = new Fixture(new Mode(false, false), 1, true)) {
            final Viewport old = new Viewport(-2, -2, 4, 4);
            final Viewport latest = new Viewport(80, -40, 2, 1);
            final Gate sampling = f.gate();
            final Gate registered = f.gate();
            final CountDownLatch latestConstruction = new CountDownLatch(1);
            f.storage.latestViewport = latest;
            f.storage.latestConstruction = latestConstruction;
            f.history.firstRegistrationGate = registered;
            ((GatedSampleUtils) f.utils).viewport = old;
            ((GatedSampleUtils) f.utils).sampleGate = sampling;
            final Watch watch = f.watch(latest);
            f.manager.queueRange(old.topLeft(), old.bottomRight());

            // Unlike the constructor regression, publish AFTER the real old
            // batch has been submitted. Hold one real sample and registration
            // separately so cancellation has a deterministic in-flight target.
            sampling.awaitEntered();
            registered.awaitEntered();
            final List<WorkBatch> oldBatches = f.history.firstRegistered;
            assertFalse(oldBatches.isEmpty());
            f.manager.queueRange(latest.topLeft(), latest.bottomRight());
            assertEquals(latest.topLeft(), get(WorkManager.class, f.manager, "pendingTopLeft"));
            registered.release();
            assertTrue(latestConstruction.await(20, TimeUnit.SECONDS), "latest pass must reach real construction");
            assertTrue(oldBatches.stream().allMatch(WorkBatch::isCanceled), "disjoint old batches must be canceled");
            assertTrue(oldBatches.stream().flatMap(b -> b.workUnits.stream()).allMatch(WorkUnit::isCanceled));
            sampling.release();

            f.awaitDrain();
            f.verify(watch);
            assertTrue(oldBatches.stream().flatMap(b -> b.workUnits.stream()).anyMatch(WorkUnit::wasInterrupted),
                    "the held real sample must leave an interrupted, incomplete old unit");
            assertEquals(0, new Watch(old, f.mode).completed(f.storage),
                    "canceled/partial old work must not acquire a completion bit");
            assertNull(get(WorkManager.class, f.manager, "pendingTopLeft"));
            assertNull(get(WorkManager.class, f.manager, "pendingBottomRight"));
            assertEquals(old.chunks() + latest.chunks(), f.storage.constructorCalls.get());
            final Stats stats = f.stats(latest);
            assertEquals(old.chunks(), stats.canceledUnits());
            assertEquals(old.chunks(), stats.offLatestUnits());
            assertEquals(0, stats.epochStaleBatches(), "viewport obsolescence is not worldgen-epoch staleness");
            System.out.printf(Locale.ROOT,
                    "[WP-VIEWPORT] correctness latest_chunks=%d,old_canceled_units=%d,interrupted_units=%d%n",
                    latest.chunks(), stats.canceledUnits(), stats.interruptedUnits());
        }
    }

    @Test
    void epochGuardDiscardsRealSampledResultsWithoutValuesCompletionsOrVersions() throws Exception {
        try (Fixture f = new Fixture(new Mode(false, false), 1, true)) {
            final Viewport target = new Viewport(-1, -1, 2, 2);
            final Gate sample = f.gate();
            ((GatedSampleUtils) f.utils).viewport = target;
            ((GatedSampleUtils) f.utils).sampleGate = sample;
            f.manager.queueRange(target.topLeft(), target.bottomRight());
            sample.awaitEntered();
            assertTrue(f.history.registered.await(20, TimeUnit.SECONDS));
            // Test-only invalidation of the real guard, NOT a measured viewport switch.
            synchronized (get(WorkManager.class, f.manager, "completedSynchro")) {
                ((AtomicLong) get(WorkManager.class, f.manager, "sessionEpoch")).incrementAndGet();
            }
            sample.release();
            f.awaitDrain();
            assertEquals(1, f.stats(target).epochStaleBatches());
            assertTrue(f.units().stream().allMatch(u -> u.state() == TaskState.COMPLETED),
                    "discard must follow real successful sampling, not apply-only synthetic results");
            assertEquals(0, f.storage.writeCounter());
            assertEquals(0, new Watch(target, f.mode).completed(f.storage));
            for (int cx = target.x(); cx < target.x() + target.width(); cx++) {
                for (int cz = target.z(); cz < target.z() + target.height(); cz++) {
                    final ChunkPos chunk = new ChunkPos(cx, cz);
                    assertEquals(0, f.storage.section4(chunk, VIEW_Y, PreviewStorage.FLAG_BIOME).writeVersion());
                    for (BlockPos p : new FullQuartSampler().blocksForChunk(chunk, VIEW_Y)) {
                        assertEquals(Short.MIN_VALUE, f.storage.getBiome4(p), "stale value at " + p);
                    }
                }
            }
            f.assertNoGpu();
        }
    }

    @Test
    void benchmarkViewportCpuChain() throws Exception {
        Assumptions.assumeTrue(Boolean.getBoolean(PREFIX), "opt in with -Dworldpreview.viewportBench=true in test JVM");
        final Mode mode = new Mode(Boolean.getBoolean(PREFIX + ".raw"),
                Boolean.getBoolean(PREFIX + ".fullVertical"));
        final boolean heavy = mode.raw() || mode.fullVertical();
        final int chunks = integer("chunks", heavy ? 4 : 32, heavy ? 1 : 32, heavy ? 64 : 16384);
        if (!heavy) assertEquals(1, Integer.bitCount(chunks), "expected a power of two");
        final int warmup = integer("warmup", 2, 1, 100);
        final int repeats = integer("repeats", 5, 3, 100);
        final int threads = integer("threads", WorldPreviewConfig.defaults().numThreads(), 1, 1024);
        final boolean pan = Boolean.getBoolean(PREFIX + ".pan");
        // A fixed +50ms pan often misses preparation entirely. This alternative injects
        // a same-thread request at a reproducible constructor boundary, without a wait.
        final boolean duringPreparation = Boolean.getBoolean(PREFIX + ".duringPreparation");
        assertFalse(duringPreparation && (pan || mode.raw() || mode.fullVertical()));
        final int width = heavy ? (chunks % 8 == 0 ? 8 : chunks) : 1 << (Integer.numberOfTrailingZeros(chunks) + 1) / 2;
        final int height = chunks / width;
        final Viewport initial = duringPreparation ? new Viewport(-32, -32, 64, 64)
                : new Viewport(-width / 2, -height / 2, width, height);
        final Viewport target = pan || duringPreparation
                ? new Viewport(80, -40, Math.min(4, Math.max(1, chunks / 4)), 1) : initial;
        final long[] all = new long[repeats];
        final long[] drain = new long[repeats];
        System.out.printf(Locale.ROOT,
                "[WP-VIEWPORT] scope=real-queue-to-publish,cpu_only=true,seed=%d,mode=%s,initial_chunks=%d,"
                        + "latest_chunks=%d,pan=%s,warmup=%d,repeats=%d,completion_clock=notifyWrite_observed,"
                        + "constructor_clock=section4_only,sort_submit_split=unavailable,thread_cpu=unavailable%n",
                SEED, mode.label(), initial.chunks(), target.chunks(), pan, warmup, repeats);
        if (duringPreparation) System.out.println("[WP-VIEWPORT] injected_pan=queue_thread_constructor_64");
        for (int run = -warmup; run < repeats; run++) {
            try (Fixture f = new Fixture(mode, threads, false, initial == target && !heavy && chunks > 64)) {
                final Watch watch = f.watch(target);
                watch.onlyTarget = initial == target;
                final AtomicReference<SwitchEvent> event = new AtomicReference<>();
                final Runnable requestLatest = () -> {
                    final long actual = System.nanoTime();
                    event.set(new SwitchEvent(actual, f.manager.isQueueRunning(),
                            f.workers.getActiveCount(), f.workers.getQueue().size()));
                    f.manager.queueRange(target.topLeft(), target.bottomRight());
                };
                if (duringPreparation) f.storage.constructorPan = requestLatest;
                final long start = System.nanoTime();
                f.manager.queueRange(initial.topLeft(), initial.bottomRight());
                final Future<?> scheduled = pan ? f.events.schedule(requestLatest, 50, TimeUnit.MILLISECONDS) : null;
                if (scheduled != null) scheduled.get(f.timeoutSeconds, TimeUnit.SECONDS);
                final long drainedAt = f.awaitDrain();
                // Neither reference sampling nor exhaustive value/version verification is timed.
                f.verify(watch);
                final Stats stats = f.stats(target);
                final SwitchEvent switched = event.get();
                final long latestRequest = switched == null ? start : switched.atNanos();
                assertTrue(watch.firstNanos > 0 && watch.halfNanos >= watch.firstNanos);
                assertTrue(watch.ninetyNanos >= watch.halfNanos && watch.allNanos >= watch.ninetyNanos);
                assertTrue(watch.centerNanos >= watch.firstNanos && watch.centerNanos <= watch.allNanos);
                assertTrue(drainedAt >= watch.allNanos);
                assertTrue(watch.firstNanos >= latestRequest, "disjoint target cannot complete before its request");
                final String phase = run < 0 ? "warmup" : "measure";
                final int index = run < 0 ? run + warmup + 1 : run + 1;
                System.out.printf(Locale.ROOT,
                        "[WP-VIEWPORT] repeat phase=%s,index=%d,mode=%s,threads=%d,initial_chunks=%d,latest_chunks=%d,"
                                + "first_ns=%d,all_ns=%d,drain_ns=%d,latest_first_ns=%d,latest_all_ns=%d,"
                                + "center_ns=%d,half_ns=%d,ninety_ns=%d,first_chunks=%d,observer_ns=%d,"
                                + "switch_actual_ns=%d,switch_queue_running=%s,switch_active_workers=%d,switch_worker_backlog=%d,"
                                + "constructor_calls=%d,constructor_storage_ns=%d,first_construct_ns=%d,last_construct_ns=%d,"
                                + "first_registered_ns=%d,last_registered_ns=%d,batches=%d,units=%d,canceled_units=%d,"
                                + "interrupted_units=%d,off_latest_units=%d,epoch_stale_batches=%d,writes=%d,verified_cells=%d%n",
                        phase, index, mode.label(), f.manager.threadCount(), initial.chunks(), target.chunks(),
                        watch.firstNanos - start, watch.allNanos - start, drainedAt - start,
                        watch.firstNanos - latestRequest, watch.allNanos - latestRequest,
                        watch.centerNanos - latestRequest, watch.halfNanos - latestRequest,
                        watch.ninetyNanos - latestRequest, watch.firstChunks, watch.observerNanos,
                        switched == null ? -1 : switched.atNanos() - start,
                        switched != null && switched.queueRunning(), switched == null ? 0 : switched.activeWorkers(),
                        switched == null ? 0 : switched.backlog(), f.storage.constructorCalls.get(),
                        f.storage.constructorStorageNanos.get(), stats.firstConstructNanos() - start,
                        stats.lastConstructNanos() - start, f.history.firstRegistrationNanos - start,
                        f.history.lastRegistrationNanos - start, stats.batches(), stats.units(), stats.canceledUnits(),
                        stats.interruptedUnits(), stats.offLatestUnits(), stats.epochStaleBatches(),
                        f.storage.writeCounter(), (long) target.chunks() * 16 * mode.layers() * mode.channels());
                if (run >= 0) {
                    all[run] = watch.allNanos - latestRequest;
                    drain[run] = drainedAt - start;
                }
            }
        }
        summary("latest_all_ns", all);
        summary("initial_to_drain_ns", drain);
    }

    /**
     * Staged additions (existing tests/properties above remain unchanged).
     * -Dworldpreview.viewportBench.staged=true selects benchmarkStagedViewportCpuChain.
     * .staged.chunks=8580|33540|both (default both), .staged.compression=false|true
     * (default false); existing threads/warmup/repeats/timeoutSeconds also apply.
     * Only the two single-Y biome CPU cases are measured. No GUI cadence is simulated:
     * advance immediately AFTER real queue/worker futures drain. Times are observed
     * storage-publication edges, NOT GPU uploads, frame times or individual bit stores.
     * Staged SampleUtils delegates every call to super; its per-thread trace and
     * O(newly-published-chunks) observer overhead are included, not subtracted.
     * Full independent value, marker, sample-lattice and version checks run off-clock.
     */
    @Test
    void stagedFullVerticalAtViewY64ReusesPrerequisitesAndFallsBackOnlyForMissingChunks() {
        assertAll("full-column staged, both storage policies",
                () -> fullVerticalStagedRegression(false), () -> fullVerticalStagedRegression(true));
    }

    private void fullVerticalStagedRegression(boolean compression) throws Exception {
            try (Fixture f = stagedFixture(true, 1, compression)) {
                final StagedRun run = new StagedRun(f);
                // A crosses both negative/positive chunk and section boundaries.
                // B joins QUARTER without SINGLE; C joins FULL without QUARTER.
                final Viewport a = new Viewport(-1, -1, 2, 1);
                final Viewport ab = new Viewport(-1, -1, 3, 1);
                final Viewport abc = new Viewport(-1, -1, 4, 1);
                assertTrue(f.manager.enterInitialFill(FillLevel.SINGLE));
                run.stage(a, FillLevel.SINGLE, false);
                run.verifyStage();
                assertTrue(f.storage.isChunkSampledAtLeast(-4, 0, -4,
                        PreviewStorage.FLAG_BIOME, FillLevel.SINGLE));
                assertFalse(f.storage.isChunkSampledAtLeast(-4, QuartPos.fromBlock(VIEW_Y), -4,
                        PreviewStorage.FLAG_BIOME, FillLevel.SINGLE),
                        "full-column completion is anchored at 0, NOT requested view Y=64");
                assertFalse(f.storage.isChunkSampledAtLeast(4, 0, -4,
                        PreviewStorage.FLAG_BIOME, FillLevel.SINGLE), "B has no prerequisite");
                assertTrue(f.manager.advanceInitialFill());
                run.stage(ab, FillLevel.QUARTER, false);
                run.verifyStage();
                assertFalse(f.storage.isChunkSampledAtLeast(8, 0, -4,
                        PreviewStorage.FLAG_BIOME, FillLevel.QUARTER), "C has no prerequisite");
                assertTrue(f.manager.advanceInitialFill());
                run.stage(abc, FillLevel.FULL, true);
                run.verifyStage();
                run.finishAndVerify();
                // [2*49, (2*3+4)*49, (3*12+16)*49] including newly exposed chunks.
                run.assertSampling();
            }
    }

    @Test
    void stagedSingleLayerUsesRefineAndMissingPrerequisiteFallback() throws Exception {
        try (Fixture f = stagedFixture(false, 2, true)) {
            final StagedRun run = new StagedRun(f);
            assertTrue(f.manager.enterInitialFill(FillLevel.SINGLE));
            run.stage(new Viewport(-1, -1, 2, 1), FillLevel.SINGLE, false);
            run.verifyStage();
            assertTrue(f.manager.advanceInitialFill());
            run.stage(new Viewport(-1, -1, 3, 1), FillLevel.QUARTER, false);
            run.verifyStage();
            assertTrue(f.manager.advanceInitialFill());
            run.stage(new Viewport(-1, -1, 4, 1), FillLevel.FULL, true);
            run.verifyStage();
            run.finishAndVerify();
            run.assertSampling();
        }
    }

    @Test
    void benchmarkStagedViewportCpuChain() throws Exception {
        Assumptions.assumeTrue(Boolean.getBoolean(PREFIX + ".staged"),
                "opt in with -Dworldpreview.viewportBench.staged=true in TEST JVM");
        final String selection = System.getProperty(PREFIX + ".staged.chunks", "both");
        assertTrue(List.of("both", "8580", "33540").contains(selection));
        final String compressed = System.getProperty(PREFIX + ".staged.compression", "false");
        assertTrue(List.of("false", "true").contains(compressed));
        final boolean compression = Boolean.parseBoolean(compressed);
        final int warmup = integer("warmup", 2, 1, 100);
        final int repeats = integer("repeats", 5, 3, 100);
        final int threads = integer("threads", WorldPreviewConfig.defaults().numThreads(), 1, 1024);
        for (int chunks : new int[]{8580, 33540}) {
            if (!selection.equals("both") && !selection.equals(Integer.toString(chunks))) continue;
            final Viewport target = chunks == 8580 ? new Viewport(-65, -33, 130, 66)
                    : new Viewport(-129, -65, 258, 130);
            final FillLevel start = chunks == 8580 ? FillLevel.QUARTER : FillLevel.SINGLE;
            final long[] drains = new long[repeats];
            final long[] covers = new long[repeats];
            for (int repeat = -warmup; repeat < repeats; repeat++) {
                try (Fixture f = stagedFixture(false, threads, compression)) {
                    final StagedRun run = new StagedRun(f);
                    assertTrue(f.manager.enterInitialFill(start));
                    for (FillLevel level = start;; level = level.next()) {
                        run.stage(target, level, level == FillLevel.FULL);
                        if (level == FillLevel.FULL) break;
                        assertTrue(f.manager.advanceInitialFill());
                    }
                    final long stagedDrain = run.last().drainedAt;
                    final long totalDrain = stagedDrain; // first request through final queue + worker futures;
                    // includes advance + small boundary checks, excludes setup/enter/finish/reference verification
                    // Exhaustive verification is deliberately AFTER all timed stages.
                    run.verifyStage();
                    run.finishAndVerify();
                    run.assertSampling();
                    final long origin = run.firstRequestNanos;
                    for (StageObservation stage : run.stages) {
                        System.out.printf(Locale.ROOT,
                                "[WP-VIEWPORT-STAGED] phase=%s,index=%d,chunks=%d,compression=%s,threads=%d,"
                                        + "level=%s,request_ns=%d,first_publish_ns=%d,center_publish_ns=%d,"
                                        + "cover_publish_ns=%d,stage_drain_ns=%d,actual_doSample=%d,expected_doSample=%d,"
                                        + "published_chunks=%d,publishes=%d,observer_ns=%d,clock=storage_publish_observed_not_frame%n",
                                repeat < 0 ? "warmup" : "measure", repeat < 0 ? repeat + warmup + 1 : repeat + 1,
                                chunks, compression, f.manager.threadCount(), stage.level,
                                stage.requestedAt - origin, stage.firstAt - stage.requestedAt,
                                stage.centerAt - stage.requestedAt, stage.coverAt - stage.requestedAt,
                                stage.drainedAt - stage.requestedAt, stage.actualCalls(), stage.expectedCalls,
                                stage.published, stage.publications, stage.observerNanos);
                    }
                    System.out.printf(Locale.ROOT,
                            "[WP-VIEWPORT-STAGED] chunks=%d,staged_worker_drain_ns=%d,total_drain_ns=%d,"
                                    + "verified_cells=%d,sampling_trace=all_actual_scalar_calls,verification=off_clock,"
                                    + "setup_prestart_reference_excluded=true,gui_waits=false%n",
                            chunks, stagedDrain - origin, totalDrain - origin, (long) chunks * 16);
                    if (repeat >= 0) {
                        drains[repeat] = totalDrain - origin;
                        covers[repeat] = run.last().coverAt - origin;
                    }
                }
            }
            summary("staged_" + chunks + "_final_cover_publish_ns", covers);
            summary("staged_" + chunks + "_total_drain_ns", drains);
        }
    }

    private static Fixture stagedFixture(boolean fullVertical, int threads, boolean compression) throws Exception {
        return new Fixture(new Mode(false, fullVertical), threads, false, false, true, compression);
    }

    /** Immutable trace entry: records the ACTUAL doSample position, never a predicted sampler call. */
    private record SampleCall(int stage, BlockPos position) {}
    private static final class SampleTrace {
        final List<SampleCall> calls = new ArrayList<>(); // owned by one worker; read only after drain
        final List<ChunkPos> unpublished = new ArrayList<>();
        ChunkPos lastChunk;
        StageObservation lastStage;
        void beginPublication(StageObservation stage, ChunkPos chunk) {
            if (lastStage != stage) {
                if (!unpublished.isEmpty()) throw new AssertionError("previous stage never published");
                lastStage = stage;
                lastChunk = null;
            }
            if (!chunk.equals(lastChunk)) {
                unpublished.add(chunk);
                lastChunk = chunk;
            }
        }
    }

    /** Minimal observation wrapper; no fake result, sampler, cache or CPU/GPU policy. */
    private static final class StagedSampleUtils extends SampleUtils {
        ConcurrentLinkedQueue<SampleTrace> traces; // Unsafe bypass: initialized explicitly by fixture
        volatile StageObservation stage;
        private StagedSampleUtils() throws IOException { super(null, null, null, null, null, null, null); }
        private final static ThreadLocal<SampleTrace> CURRENT_TRACE = new ThreadLocal<>();
        private final static ThreadLocal<StagedSampleUtils> CURRENT_OWNER = new ThreadLocal<>();
        SampleTrace trace() {
            if (CURRENT_OWNER.get() != this) {
                final SampleTrace trace = new SampleTrace();
                traces.add(trace);
                CURRENT_OWNER.set(this);
                CURRENT_TRACE.set(trace);
            }
            return CURRENT_TRACE.get();
        }
        @Override public BiomeResult doSample(BlockPos position) {
            final StageObservation current = stage;
            if (current == null) throw new AssertionError("sample outside armed stage");
            final SampleTrace trace = trace();
            trace.beginPublication(current, ChunkPos.containing(position));
            trace.calls.add(new SampleCall(current.index, position.immutable()));
            return super.doSample(position);
        }
        void published() {
            final SampleTrace trace = trace();
            final StageObservation current = stage;
            if (current == null || trace.unpublished.isEmpty()) throw new AssertionError("untraced publish");
            current.published(trace.unpublished);
            trace.unpublished.clear();
            trace.lastChunk = null;
        }
    }

    /** Each callback visits ONLY chunks sampled by that worker since its last publish.
     * No viewport scan or total-section cardinality walk occurs in the timed path.
     * Completion probes are read-only, target-density aware, and anchored at primary Y.
     */
    private static final class StageObservation {
        final int index;
        final Viewport viewport;
        final Mode mode;
        final FillLevel level;
        final boolean finalStage;
        final PreviewStorage storage;
        final java.util.BitSet seen;
        final StagedSampleUtils sampler;
        long expectedCalls;
        volatile long requestedAt, firstAt, centerAt, coverAt, drainedAt, observerNanos;
        int published, publications;
        StageObservation(int index, Viewport viewport, Fixture f, FillLevel level, boolean finalStage) {
            this.index = index;
            this.viewport = viewport;
            this.mode = f.mode;
            this.level = level;
            this.finalStage = finalStage;
            this.storage = f.storage;
            this.sampler = (StagedSampleUtils) f.utils;
            seen = new java.util.BitSet(viewport.chunks());
        }
        synchronized void published(List<ChunkPos> chunks) {
            final long begin = System.nanoTime();
            boolean center = false;
            for (ChunkPos chunk : chunks) {
                if (!viewport.contains(chunk)) throw new AssertionError("publish outside stage viewport");
                final int bit = (chunk.x() - viewport.x()) * viewport.height() + chunk.z() - viewport.z();
                if (seen.get(bit)) throw new AssertionError("duplicate chunk publication");
                if (!storage.isChunkSampledAtLeast(chunk.x() * 4, QuartPos.fromBlock(mode.completionY()),
                        chunk.z() * 4, PreviewStorage.FLAG_BIOME, finalStage ? FillLevel.FULL : level)) {
                    throw new AssertionError("notifyWrite before production completion");
                }
                seen.set(bit);
                published++;
                center |= chunk.x() == viewport.x() + viewport.width() / 2
                        && chunk.z() == viewport.z() + viewport.height() / 2;
            }
            final long now = System.nanoTime();
            if (firstAt == 0) firstAt = now;
            if (center) centerAt = now;
            if (published == viewport.chunks()) coverAt = now;
            publications++;
            observerNanos += now - begin;
        }
        long actualCalls() {
            long count = 0;
            for (SampleTrace trace : sampler.traces) {
                for (SampleCall call : trace.calls) if (call.stage() == index) count++;
            }
            return count;
        }
    }

    private static final class StagedRun {
        final Fixture fixture;
        final List<StageObservation> stages = new ArrayList<>();
        final List<org.junit.jupiter.api.function.Executable> samplingChecks = new ArrayList<>();
        long firstRequestNanos;
        StagedRun(Fixture fixture) { this.fixture = fixture; }
        StageObservation last() { return stages.get(stages.size() - 1); }
        void stage(Viewport viewport, FillLevel level, boolean finalStage) throws Exception {
            final StageObservation observation = new StageObservation(stages.size(), viewport, fixture, level, finalStage);
            final StagedSampleUtils utils = (StagedSampleUtils) fixture.utils;
            stages.add(observation);
            utils.stage = observation;
            fixture.storage.stagedSampler = utils;
            final long start = System.nanoTime();
            if (firstRequestNanos == 0) firstRequestNanos = start;
            observation.requestedAt = start;
            fixture.manager.queueRange(viewport.topLeft(), viewport.bottomRight());
            observation.drainedAt = fixture.awaitDrain();
            // Read/scan assertions and actual trace counts below are OUTSIDE this stage's timer.
            assertEquals(viewport.chunks(), observation.published, "observer must see every chunk exactly once");
            assertTrue(observation.firstAt >= start && observation.centerAt >= observation.firstAt);
            assertTrue(observation.coverAt >= observation.centerAt && observation.drainedAt >= observation.coverAt);
            for (SampleTrace trace : utils.traces) assertTrue(trace.unpublished.isEmpty());
        }
        void recordSamplingChecks(StageObservation stage) {
            final Map<BlockPos, Integer> masks = new java.util.HashMap<>();
            for (SampleTrace trace : stage.sampler.traces) {
                for (SampleCall call : trace.calls) {
                    if (call.stage() != stage.index) continue;
                    final BlockPos p = call.position();
                    final int offset = ((p.getX() & 15) / 4) * 4 + (p.getZ() & 15) / 4;
                    assertEquals(0, (p.getX() | p.getZ() | p.getY()) & 3, "quart-aligned real call");
                    final BlockPos key = new BlockPos(p.getX() >> 4, p.getY(), p.getZ() >> 4);
                    final int previous = masks.getOrDefault(key, 0);
                    if ((previous & (1 << offset)) != 0) {
                        samplingChecks.add(() -> fail("duplicate actual sample at " + p + " in " + stage.level));
                    }
                    masks.put(key, previous | (1 << offset));
                }
            }
            final StageObservation prior = stage.index == 0 ? null : stages.get(stage.index - 1);
            for (int x = stage.viewport.x(); x < stage.viewport.x() + stage.viewport.width(); x++) {
                for (int z = stage.viewport.z(); z < stage.viewport.z() + stage.viewport.height(); z++) {
                    final boolean prerequisite = prior != null && prior.viewport.contains(new ChunkPos(x, z));
                    final int wanted = latticeMask(stage.level) & ~(prerequisite ? latticeMask(prior.level) : 0);
                    stage.expectedCalls += (long) Integer.bitCount(wanted) * fixture.mode.layers();
                    for (int y = fixture.mode.firstY(); y <= fixture.mode.lastY(); y += WorkManager.Y_BLOCK_STRIDE) {
                        final BlockPos key = new BlockPos(x, y, z);
                        final Integer recorded = masks.remove(key);
                        final int actual = recorded == null ? 0 : recorded;
                        if (actual != wanted) samplingChecks.add(() -> assertEquals(wanted, actual,
                                "actual lattice at " + key + " stage " + stage.level + ", prerequisite=" + prerequisite));
                    }
                }
            }
            assertTrue(masks.isEmpty(), "no sample outside requested chunks/Y range");
            final long actualCalls = stage.actualCalls();
            samplingChecks.add(() -> assertEquals(stage.expectedCalls, actualCalls,
                    "stage " + stage.level + " actual doSample count; full-column prerequisites must probe Y=0"));
        }
        void assertSampling() {
            for (StageObservation stage : stages) recordSamplingChecks(stage);
            assertAll("staged sampling (including missing prerequisites)", samplingChecks);
        }
        void verifyStage() throws Exception { verifyStaged(this, false); }
        void finishAndVerify() throws Exception {
            assertFalse(fixture.manager.advanceInitialFill(), "target stage must be terminal");
            fixture.manager.finishInitialFill();
            // Complete final stage keeps deferred flag until the display toggles it off.
            fixture.manager.setDeferredLayersWhileDragging(false);
            verifyStaged(this, true);
            final int constructors = fixture.storage.constructorCalls.get();
            final long writes = fixture.storage.writeCounter();
            final long samples = ((StagedSampleUtils) fixture.utils).traces.stream().mapToLong(t -> t.calls.size()).sum();
            fixture.manager.queueRange(last().viewport.topLeft(), last().viewport.bottomRight());
            fixture.awaitDrain();
            assertEquals(constructors, fixture.storage.constructorCalls.get(), "final completion skips constructors");
            assertEquals(writes, fixture.storage.writeCounter(), "unchanged final viewport does not publish");
            assertEquals(samples, ((StagedSampleUtils) fixture.utils).traces.stream().mapToLong(t -> t.calls.size()).sum());
        }
    }

    private static int latticeMask(FillLevel level) {
        return switch (level) {
            case SINGLE -> 1;
            case QUARTER -> (1 << 0) | (1 << 2) | (1 << 8) | (1 << 10);
            case FULL -> 0xffff;
        };
    }

    /** Replays EVERY actual point in each actual worker's order with its own independent
     * vanilla RTree (including state carried across stages). No "any nearby biome" oracle.
     * Expected fan-out is calculated here, NOT by calling production expandRaw/apply.
     * This is biome terrain, not a heightmap: no height/intersection work is requested.
     */
    private static void verifyStaged(StagedRun run, boolean finished) throws Exception {
        final Fixture f = run.fixture;
        final StageObservation last = run.last();
        final Viewport viewport = last.viewport;
        final short[] expected = new short[Math.multiplyExact(viewport.chunks(), f.mode.layers() * 16)];
        Arrays.fill(expected, Short.MIN_VALUE);
        final Climate.Sampler reference = RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), SEED, noiseSettings)
                .createClimateSampler(SamplerContext.EMPTY_UNCACHED);
        final var traces = ((StagedSampleUtils) f.utils).traces;
        final Map<SampleTrace, net.minecraft.world.level.biome.NoiseBiomeResolver> resolvers = new java.util.IdentityHashMap<>();
        for (SampleTrace trace : traces) {
            final var source = MultiNoiseBiomeSource.createFromList(new Climate.ParameterList<>(parameters.values()));
            resolvers.put(trace, source.createResolver(reference));
        }
        for (StageObservation stage : run.stages) {
            for (SampleTrace trace : traces) {
                final var resolver = resolvers.get(trace);
                for (SampleCall call : trace.calls) {
                    if (call.stage() != stage.index) continue;
                    final BlockPos p = call.position();
                    final short id = f.previewData.biome2Id().getShort(resolver.getNoiseBiome(
                            QuartPos.fromBlock(p.getX()), QuartPos.fromBlock(p.getY()), QuartPos.fromBlock(p.getZ()))
                            .unwrapKey().orElseThrow().identifier().toString());
                    assertTrue(id >= 0);
                    final int span = stage.level == FillLevel.SINGLE ? 4 : stage.level == FillLevel.QUARTER ? 2 : 1;
                    final int cx = p.getX() >> 4, cz = p.getZ() >> 4;
                    assertTrue(viewport.contains(new ChunkPos(cx, cz)));
                    final int base = (((cx - viewport.x()) * viewport.height() + cz - viewport.z())
                            * f.mode.layers() + (p.getY() - f.mode.firstY()) / WorkManager.Y_BLOCK_STRIDE) * 16;
                    final int qx = (p.getX() & 15) / 4, qz = (p.getZ() & 15) / 4;
                    for (int dx = 0; dx < span; dx++) for (int dz = 0; dz < span; dz++) {
                        expected[base + (qx + dx) * 4 + qz + dz] = id;
                    }
                }
            }
        }
        final Map<PreviewSection, Long> versions = new java.util.IdentityHashMap<>();
        for (StageObservation stage : run.stages) {
            for (int x = stage.viewport.x(); x < stage.viewport.x() + stage.viewport.width(); x++) {
                for (int z = stage.viewport.z(); z < stage.viewport.z() + stage.viewport.height(); z++) {
                    for (int y = f.mode.firstY(); y <= f.mode.lastY(); y += WorkManager.Y_BLOCK_STRIDE) {
                        versions.merge(f.storage.section4(new ChunkPos(x, z), y, PreviewStorage.FLAG_BIOME), 1L, Long::sum);
                    }
                }
            }
        }
        for (int x = viewport.x(); x < viewport.x() + viewport.width(); x++) {
            for (int z = viewport.z(); z < viewport.z() + viewport.height(); z++) {
                final ChunkPos chunk = new ChunkPos(x, z);
                for (int y = f.mode.firstY(); y <= f.mode.lastY(); y += WorkManager.Y_BLOCK_STRIDE) {
                    final PreviewSection section = f.storage.section4(chunk, y, PreviewStorage.FLAG_BIOME);
                    final boolean primary = y == f.mode.completionY();
                    assertEquals(f.manager.config().enableCompression,
                            section.getClass().getName().contains("PreviewSectionCompressed"),
                            "requested compression policy must reach real section construction");
                    boolean coarse = false, quarter = false, full = false;
                    for (StageObservation stage : run.stages) {
                        if (!stage.viewport.contains(chunk)) continue;
                        coarse |= !stage.finalStage && stage.level == FillLevel.SINGLE;
                        quarter |= !stage.finalStage && stage.level == FillLevel.QUARTER;
                        full |= stage.finalStage;
                    }
                    if (finished) { coarse = false; quarter = false; }
                    final int bit = (chunk.x() - ((x * 4 & PreviewSection.MASK) >> 2)) * PreviewSection.SECTION_SIZE
                            + chunk.z() - ((z * 4 & PreviewSection.MASK) >> 2);
                    assertEquals(primary && coarse, ((java.util.BitSet) get(PreviewSection.class, section, "coarseCompleted")).get(bit));
                    assertEquals(primary && quarter, ((java.util.BitSet) get(PreviewSection.class, section, "quarterCompleted")).get(bit));
                    assertEquals(primary && full, ((java.util.BitSet) get(PreviewSection.class, section, "completed")).get(bit));
                    assertEquals(primary && (coarse || quarter || full), section.isCompleted(chunk));
                    assertEquals(primary && (coarse || quarter || full), section.isCompletedAtLeast(chunk, FillLevel.SINGLE));
                    assertEquals(primary && (quarter || full), section.isCompletedAtLeast(chunk, FillLevel.QUARTER));
                    assertEquals(primary && full, section.isCompletedAtLeast(chunk, FillLevel.FULL));
                    assertEquals(primary && full && !coarse && !quarter, section.isCompletedFine(chunk));
                    assertFalse(section.isCompletedEstimate(chunk), "no height estimate requested");
                    assertEquals(0, ((byte[]) get(PreviewSection.class, section, "estimateLevels"))[bit],
                            "no hidden estimate mark behind a final completion");
                    final int base = (((x - viewport.x()) * viewport.height() + z - viewport.z()) * f.mode.layers()
                            + (y - f.mode.firstY()) / WorkManager.Y_BLOCK_STRIDE) * 16;
                    for (int qx = 0; qx < 4; qx++) for (int qz = 0; qz < 4; qz++) {
                        final short wanted = expected[base + qx * 4 + qz];
                        assertNotEquals(Short.MIN_VALUE, wanted, "oracle covers every cell");
                        assertEquals(wanted, f.storage.getRawData4(x * 4 + qx, QuartPos.fromBlock(y), z * 4 + qz,
                                PreviewStorage.FLAG_BIOME), "independent biome cell at " + x + "/" + y + "/" + z + "/" + qx + "/" + qz);
                    }
                }
            }
        }
        for (var entry : versions.entrySet()) assertEquals(entry.getValue().longValue(), entry.getKey().writeVersion(),
                "exact version per applied WorkResult, not per sample/batch");
        assertEquals(run.stages.stream().mapToLong(s -> s.publications).sum(), f.storage.writeCounter());
        assertEquals(run.stages.stream().mapToInt(s -> s.viewport.chunks()).sum(), f.storage.constructorCalls.get());
        assertEquals(f.units().size(), f.storage.constructorCalls.get());
        for (WorkUnit unit : f.units()) {
            assertEquals(f.mode.fullVertical() ? FullChunkWorkUnit.class : LayerChunkWorkUnit.class, unit.getClass());
            assertEquals(TaskState.COMPLETED, unit.state());
            assertFalse(unit.wasInterrupted());
            // Advancing stages cancels already-finished old batches in production;
            // isCanceled alone therefore does NOT mean partial work or stale publish.
        }
        f.assertNoGpu();
    }

    /** Same production queue, 49-layer units, storage and observers on both sides.
     * Only the scanner and compiled kernels persist across the independent cold-storage runs.
     * One completed dispatch per unit is mandatory on the Vulkan arm: never report fallback as GPU. */
    @Test
    void benchmarkFullColumnDispatch() throws Exception {
        Assumptions.assumeTrue(Boolean.getBoolean(PREFIX + ".dispatch"), "explicit Vulkan comparison only");
        int chunks = integer("chunks", 16, 1, 128);
        int threads = integer("threads", 4, 1, 16);
        int warmup = integer("warmup", 3, 1, 64);
        int repeats = integer("repeats", 10, 3, 64);
        int width = chunks % 8 == 0 ? 8 : chunks;
        Viewport viewport = new Viewport(0, 0, width, chunks / width);
        Mode mode = new Mode(true, true);
        try (Fixture device = new Fixture(mode, 1, false)) {
            System.setProperty(GpuPolicy.PROPERTY, "true");
            try (GpuHeightScan26 scanner = GpuHeightScan26.create(device.utils)) {
                assertNotNull(scanner, "a real Vulkan scanner is required for the opt-in comparison");
                System.setProperty(GpuPolicy.PROPERTY, "false");
                for (int round = -warmup; round < repeats; round++) {
                    long[] times = new long[2];
                    for (int slot = 0; slot < 4; slot++) {
                        boolean vulkan = (slot == 1 || slot == 2) ^ ((round & 1) != 0);
                        try (Fixture f = new Fixture(mode, threads, false, false, false, true, true)) {
                            DispatchProbe probe = (DispatchProbe) f.utils;
                            if (vulkan) {
                                // Exercise the original dispatcher, not the cached CPU preference.
                                // Dispatch counts below reject any accidental scalar fallback.
                                set(SampleUtils.class, probe, "batchClimateSupported", false);
                                set(SampleUtils.class, probe, "gpuHeightScan", scanner);
                                set(SampleUtils.class, probe, "gpuHeightScanTried", true);
                            }
                            System.setProperty(GpuPolicy.PROPERTY, Boolean.toString(vulkan));
                            Watch watch = f.watch(viewport);
                            watch.onlyTarget = true;
                            long start = System.nanoTime();
                            f.manager.queueRange(viewport.topLeft(), viewport.bottomRight());
                            long end = f.awaitDrain();
                            times[vulkan ? 1 : 0] += watch.allNanos - start;
                            assertEquals(vulkan ? chunks : 0, probe.dispatches.get());
                            assertTrue(end >= watch.allNanos && watch.allNanos > start);
                            if (!vulkan) f.assertNoGpu();
                            f.verifyOutput(watch);
                            System.out.printf(Locale.ROOT,
                                    "[WP-DISPATCH] phase=%s,round=%d,slot=%d,gpu=%b,threads=%d,chunks=%d,dispatches=%d,"
                                            + "first_ns=%d,all_ns=%d,drain_ns=%d,verified_cells=%d%n",
                                    round < 0 ? "warmup" : "measure", round, slot, vulkan, f.manager.threadCount(),
                                    chunks, probe.dispatches.get(), watch.firstNanos - start, watch.allNanos - start,
                                    end - start, chunks * 16 * mode.layers() * mode.channels());
                        } finally {
                            System.setProperty(GpuPolicy.PROPERTY, "false");
                        }
                    }
                    if (round >= 0) System.out.printf(Locale.ROOT,
                            "[WP-DISPATCH-PAIR] round=%d,points_per_chunk=%d,cpu_ns=%d,vulkan_ns=%d%n",
                            round, 16 * mode.layers(), times[0], times[1]);
                }
            }
        } finally {
            System.setProperty(GpuPolicy.PROPERTY, "false");
        }
    }

    private static final class DispatchProbe extends SampleUtils {
        AtomicInteger dispatches;
        private DispatchProbe() throws IOException { super(null, null, null, null, null, null, null); }

        @Override public BiomeResult[] doSampleAll(List<BlockPos> positions, java.util.function.BooleanSupplier canceled) {
            BiomeResult[] result = super.doSampleAll(positions, canceled);
            if (result != null) dispatches.incrementAndGet();
            return result;
        }
    }

    private record Mode(boolean raw, boolean fullVertical) {
        int layers() { return fullVertical ? (Y_MAX - Y_MIN) / WorkManager.Y_BLOCK_STRIDE + 1 : 1; }
        int channels() { return raw ? CHANNELS.length : 1; }
        int firstY() { return fullVertical ? Y_MIN : VIEW_Y; }
        int lastY() { return fullVertical ? Y_MAX : VIEW_Y; }
        int completionY() { return fullVertical ? 0 : VIEW_Y; }
        String label() { return (fullVertical ? "full-vertical" : "layer") + (raw ? "-raw" : "-biome"); }
    }

    /** Width/height are counts of CHUNKS, not blocks, pixels or a 32x32 square. */
    private record Viewport(int x, int z, int width, int height) {
        int chunks() { return width * height; }
        BlockPos topLeft() { return new BlockPos(x * 16, VIEW_Y, z * 16); }
        BlockPos bottomRight() { return new BlockPos((x + width) * 16 - 1, VIEW_Y, (z + height) * 16 - 1); }
        boolean contains(ChunkPos chunk) {
            return chunk.x() >= x && chunk.x() < x + width && chunk.z() >= z && chunk.z() < z + height;
        }
    }

    private record SwitchEvent(long atNanos, boolean queueRunning, int activeWorkers, int backlog) {}
    private record Stats(int batches, int units, int canceledUnits, int interruptedUnits, int offLatestUnits,
                         int epochStaleBatches, long firstConstructNanos, long lastConstructNanos) {}

    @Test
    void panObserverDoesNotTimestampCenterBeforeFirstTargetPublication() {
        final Viewport target = new Viewport(80, -40, 1, 1);
        final ChunkPos chunk = new ChunkPos(target.x(), target.z());
        final Watch watch = new Watch(target, new Mode(false, false));
        final PreviewStorage storage = new PreviewStorage(Y_MIN, Y_MAX) {
            @Override public boolean isChunkSampledFine(int x, int y, int z, long flags) {
                boolean observed = super.isChunkSampledFine(x, y, z, flags);
                // An old batch's notification sees no target chunks. Publish the
                // target just after that read, before a separate center probe.
                if (!observed) section4(chunk, VIEW_Y, flags).markCompleted(chunk);
                return observed;
            }
        };
        watch.published(storage);
        assertEquals(0, watch.firstNanos);
        assertEquals(0, watch.centerNanos);
        watch.published(storage);
        assertTrue(watch.firstNanos > 0);
        assertEquals(1, watch.firstChunks);
        assertEquals(watch.firstNanos, watch.centerNanos);
        assertEquals(watch.firstNanos, watch.allNanos);
    }

    /** One observation per published batch; never creates a section or writes a completion. */
    private static final class Watch {
        final Viewport viewport;
        final Mode mode;
        boolean onlyTarget;
        volatile long firstNanos;
        volatile long centerNanos;
        volatile long halfNanos;
        volatile long ninetyNanos;
        volatile long allNanos;
        volatile long observerNanos;
        volatile int firstChunks;
        Watch(Viewport viewport, Mode mode) { this.viewport = viewport; this.mode = mode; }
        int completed(PreviewStorage storage) {
            int count = 0;
            for (int x = viewport.x(); x < viewport.x() + viewport.width(); x++) {
                for (int z = viewport.z(); z < viewport.z() + viewport.height(); z++) {
                    if (storage.isChunkSampledFine(x * 4, QuartPos.fromBlock(mode.completionY()),
                            z * 4, PreviewStorage.FLAG_BIOME)) count++;
                }
            }
            return count;
        }
        synchronized void published(PreviewStorage storage) {
            if (allNanos != 0) return;
            final long start = System.nanoTime();
            // Only the cold, single-viewport run can use the whole layer's bit count.
            // Pan cases can contain completed chunks that belong to the old viewport.
            final int count = onlyTarget ? storage.completedChunkCount(mode.completionY(), PreviewStorage.FLAG_BIOME)
                    : completed(storage);
            // An old viewport can notify while the first target batch is publishing.
            // If this scan saw no target, defer its center to the target's own notification.
            final boolean center = count > 0 && centerNanos == 0 && storage.isChunkSampledFine(
                    (viewport.x() + viewport.width() / 2) * 4, QuartPos.fromBlock(mode.completionY()),
                    (viewport.z() + viewport.height() / 2) * 4, PreviewStorage.FLAG_BIOME);
            final long now = System.nanoTime();
            observerNanos += now - start;
            if (count > 0 && firstNanos == 0) {
                firstNanos = now;
                firstChunks = count;
            }
            if (center) centerNanos = now;
            if (count * 2 >= viewport.chunks() && halfNanos == 0) halfNanos = now;
            if (count * 10 >= viewport.chunks() * 9 && ninetyNanos == 0) ninetyNanos = now;
            if (count == viewport.chunks()) allNanos = now;
        }
    }

    /** Real storage underneath; test hooks do not replace sections, writes or versions. */
    private static final class ObservedStorage extends PreviewStorage {
        final AtomicInteger constructorCalls = new AtomicInteger();
        final AtomicLong constructorStorageNanos = new AtomicLong();
        volatile Thread queueThread;
        volatile Watch watch;
        volatile StagedSampleUtils stagedSampler;
        Viewport prepareViewport;
        Gate prepareGate;
        Viewport latestViewport;
        CountDownLatch latestConstruction;
        Runnable constructorPan;
        ObservedStorage() { super(Y_MIN, Y_MAX); }
        @Override
        public PreviewSection section4(ChunkPos chunk, int y, long flags) {
            if (Thread.currentThread() != queueThread) return super.section4(chunk, y, flags);
            if (constructorCalls.incrementAndGet() == 64 && constructorPan != null) constructorPan.run();
            if (prepareGate != null && prepareViewport.contains(chunk)) prepareGate.stopOnce();
            if (latestConstruction != null && latestViewport.contains(chunk)) latestConstruction.countDown();
            final long start = System.nanoTime();
            try { return super.section4(chunk, y, flags); }
            finally { constructorStorageNanos.addAndGet(System.nanoTime() - start); }
        }
        @Override
        public void notifyWrite() {
            super.notifyWrite();
            final Watch current = watch;
            if (current != null) current.published(this);
            final StagedSampleUtils sampler = stagedSampler;
            if (sampler != null) sampler.published();
        }
    }

    /** Preserve the actual currentBatches list semantics, retaining history across pruning. */
    private static final class BatchHistory extends ArrayList<WorkBatch> {
        final List<WorkBatch> history = new ArrayList<>();
        final CountDownLatch registered = new CountDownLatch(1);
        volatile List<WorkBatch> firstRegistered = List.of();
        volatile long firstRegistrationNanos;
        volatile long lastRegistrationNanos;
        Gate firstRegistrationGate;
        @Override
        public boolean addAll(Collection<? extends WorkBatch> batches) {
            final boolean changed = super.addAll(batches);
            history.addAll(batches); // Caller holds this list's production monitor.
            final long now = System.nanoTime();
            lastRegistrationNanos = now;
            if (firstRegistrationNanos == 0) {
                firstRegistrationNanos = now;
                firstRegistered = List.copyOf(batches);
                registered.countDown();
                if (firstRegistrationGate != null) firstRegistrationGate.stopHere();
            }
            return changed;
        }
        synchronized List<WorkBatch> snapshot() { return List.copyOf(history); }
    }

    /** Only used in deterministic regressions; benchmark SampleUtils is not subclassed. */
    private static final class GatedSampleUtils extends SampleUtils {
        Viewport viewport;
        Gate sampleGate;
        private GatedSampleUtils() throws IOException { super(null, null, null, null, null, null, null); }
        @Override
        public BiomeResult doSample(BlockPos pos) {
            if (sampleGate != null && viewport.contains(ChunkPos.containing(pos))) sampleGate.stopOnce();
            return super.doSample(pos);
        }
    }

    private static final class Gate {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch released = new CountDownLatch(1);
        final AtomicBoolean claimed = new AtomicBoolean();
        void stopOnce() { if (claimed.compareAndSet(false, true)) stopHere(); }
        void stopHere() {
            entered.countDown();
            try {
                if (!released.await(20, TimeUnit.SECONDS)) throw new AssertionError("fixture gate was not released");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("fixture gate interrupted", e);
            }
        }
        void awaitEntered() throws InterruptedException {
            assertTrue(entered.await(20, TimeUnit.SECONDS), "real pipeline must reach the fixture gate");
        }
        void release() { released.countDown(); }
    }

    // LayerChunkWorkUnit uses the full sampler as-is. Record just its calls, not
    // the generated data, and leave raw/full-vertical admission and pan cases alone.
    private static final class OrderedFullSampler extends FullQuartSampler {
        final ConcurrentLinkedQueue<List<ChunkPos>> orders = new ConcurrentLinkedQueue<>();
        private final ThreadLocal<List<ChunkPos>> order = ThreadLocal.withInitial(() -> {
            List<ChunkPos> chunks = new ArrayList<>();
            orders.add(chunks);
            return chunks;
        });

        @Override public List<BlockPos> blocksForChunk(ChunkPos chunk, int y) {
            order.get().add(chunk);
            return super.blocksForChunk(chunk, y);
        }
    }

    private static final class Fixture implements AutoCloseable {
        final Mode mode;
        final WorkManager manager;
        final ObservedStorage storage;
        final BatchHistory history = new BatchHistory();
        final List<Gate> gates = new ArrayList<>();
        final SampleUtils utils;
        final OrderedFullSampler orderedSampler;
        final PreviewData previewData;
        final int timeoutSeconds = integer("timeoutSeconds", 120, 10, 600);
        ThreadPoolExecutor workers;
        ExecutorService queuePool;
        ScheduledExecutorService events;

        Fixture(Mode mode, int threads, boolean gatedSampler) throws Exception {
            this(mode, threads, gatedSampler, false);
        }

        Fixture(Mode mode, int threads, boolean gatedSampler, boolean recordOrder) throws Exception {
            this(mode, threads, gatedSampler, recordOrder, false, false);
        }

        Fixture(Mode mode, int threads, boolean gatedSampler, boolean recordOrder,
                boolean staged, boolean compression) throws Exception {
            this(mode, threads, gatedSampler, recordOrder, staged, compression, false);
        }

        Fixture(Mode mode, int threads, boolean gatedSampler, boolean recordOrder,
                boolean staged, boolean compression, boolean dispatch) throws Exception {
            this.mode = mode;
            orderedSampler = recordOrder ? new OrderedFullSampler() : null;
            final WorldPreviewConfig cfg = WorldPreviewConfig.defaults();
            cfg.setNumThreads(threads); // Same public setting/clamp as production, not a new executor policy.
            cfg.gpuAcceleration = false;
            cfg.enableCompression = compression;
            cfg.storeNoiseSamples = mode.raw();
            cfg.buildFullVertChunk = mode.fullVertical();
            cfg.backgroundSampleVertChunk = false;
            cfg.sampleStructures = false;
            cfg.sampleHeightmap = false;
            cfg.sampleIntersections = false;
            cfg.surfaceEstimateFill = false;
            cfg.surfaceEstimateBiomeView = false;
            cfg.biomeTerrainShading = false;
            cfg.biomeTerrainPalette = false;
            cfg.noiseTerrainOverlay = false;
            final RenderSettings render = RenderSettings.defaults();
            render.setPixelsPerChunk(4);
            manager = new WorkManager(render, cfg);
            set(WorldPreview.class, WorldPreview.get(), "cfg", cfg);
            set(WorldPreview.class, WorldPreview.get(), "renderSettings", render);
            set(WorldPreview.class, WorldPreview.get(), "workManager", manager);
            storage = new ObservedStorage();
            previewData = previewData();
            utils = dispatch ? allocate(DispatchProbe.class) : staged ? allocate(StagedSampleUtils.class)
                    : gatedSampler ? allocate(GatedSampleUtils.class) : allocate(SampleUtils.class);
            if (staged) ((StagedSampleUtils) utils).traces = new ConcurrentLinkedQueue<>();
            if (dispatch) ((DispatchProbe) utils).dispatches = new AtomicInteger();
            final RandomState state = RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), SEED, noiseSettings);
            set(SampleUtils.class, utils, "biomeSource", biomeSource);
            set(SampleUtils.class, utils, "randomState", state);
            set(SampleUtils.class, utils, "noiseGeneratorSettings", noiseSettings);
            set(SampleUtils.class, utils, "climateSampler", state.createClimateSampler(SamplerContext.EMPTY_UNCACHED));
            set(SampleUtils.class, utils, "chunkGenerator", new NoiseBasedChunkGenerator(biomeSource,
                    lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(NoiseGeneratorSettings.OVERWORLD)));
            set(SampleUtils.class, utils, "cfg", cfg);
            set(WorkManager.class, manager, "sampleUtils", utils);
            set(WorkManager.class, manager, "previewStorage", storage);
            set(WorkManager.class, manager, "previewData", previewData);
            set(WorkManager.class, manager, "biomeHolderIdCache", new java.util.concurrent.ConcurrentHashMap<>());
            // Do not touch LevelStem's static initialization for this headless fixture.
            set(WorkManager.class, manager, "dimensionType", lookup.lookupOrThrow(Registries.DIMENSION_TYPE)
                    .getOrThrow(ResourceKey.create(Registries.DIMENSION_TYPE, Identifier.parse("minecraft:overworld"))).value());
            final Class<?> tier = Class.forName(WorkManager.class.getName() + "$SamplingTier");
            final var ctor = tier.getDeclaredConstructors()[0];
            ctor.setAccessible(true);
            set(WorkManager.class, manager, "samplingTier", ctor.newInstance(
                    orderedSampler == null ? new FullQuartSampler() : orderedSampler,
                    null, null, FillLevel.FULL, true, 0L));
            set(WorkManager.class, manager, "currentBatches", history);
            assertEquals(Y_MIN, manager.yMin());
            assertEquals(Y_MAX, manager.yMax());
            assertFalse(GpuPolicy.enabled());
            try {
                workers = (ThreadPoolExecutor) invoke(manager, "createWorkerExecutor");
                set(WorkManager.class, manager, "executorService", workers);
                assertInstanceOf(PriorityBlockingQueue.class, workers.getQueue());
                final ThreadFactory factory = Executors.defaultThreadFactory();
                queuePool = Executors.newSingleThreadExecutor(command -> {
                    final Thread thread = factory.newThread(command);
                    storage.queueThread = thread; // Identifies constructor calls without changing the queue policy.
                    return thread;
                });
                set(WorkManager.class, manager, "queueChunksService", queuePool);
                events = Executors.newSingleThreadScheduledExecutor();
            } catch (Exception | Error e) {
                try { close(); } catch (Exception | Error cleanup) { e.addSuppressed(cleanup); }
                throw e;
            }
        }

        Gate gate() { final Gate gate = new Gate(); gates.add(gate); return gate; }
        Watch watch(Viewport viewport) { final Watch watch = new Watch(viewport, mode); storage.watch = watch; return watch; }
        List<WorkUnit> units() { return history.snapshot().stream().flatMap(b -> b.workUnits.stream()).toList(); }

        @SuppressWarnings("unchecked")
        private List<Future<?>> futures(String field) throws Exception {
            final List<Future<?>> workerFutures = (List<Future<?>>) get(WorkManager.class, manager, "futures");
            synchronized (workerFutures) {
                return List.copyOf((List<Future<?>>) get(WorkManager.class, manager, field));
            }
        }

        boolean allFuturesDone() throws Exception {
            final List<Future<?>> queue = futures("queueFutures");
            return !queue.isEmpty() && queue.stream().allMatch(Future::isDone)
                    && futures("futures").stream().allMatch(Future::isDone);
        }

        long awaitDrain() throws Exception {
            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
            assertFalse(futures("queueFutures").isEmpty(), "must have accepted a real queueRange request");
            for (;;) {
                // Join the drain owner, then resnapshot its worker futures. A
                // start-window isQueueRunning() check alone would miss the owner.
                for (Future<?> future : futures("queueFutures")) join(future, deadline);
                for (Future<?> future : futures("futures")) join(future, deadline);
                if (allFuturesDone() && !manager.isQueueRunning()
                        && get(WorkManager.class, manager, "pendingTopLeft") == null
                        && get(WorkManager.class, manager, "pendingBottomRight") == null) {
                    final long now = System.nanoTime();
                    final List<Future<?>> finishedWorkers = futures("futures");
                    assertTrue(manager.isIdle()); // Secondary check only; may release completed tracking.
                    for (WorkBatch batch : history.snapshot()) assertTrue(batch.isFinished());
                    for (Future<?> future : finishedWorkers) {
                        assertEquals(WorkManager.class.getName() + "$PrioritizedFutureTask", future.getClass().getName());
                        assertEquals(0, get(future.getClass(), future, "rank"), "only rank-0 biome batches requested");
                    }
                    return now;
                }
                assertTrue(System.nanoTime() < deadline, "queue/pending handshake did not drain");
            }
        }

        void verify(Watch watch) throws Exception {
            assertNoGpu();
            verifyOutput(watch);
        }

        void verifyOutput(Watch watch) throws Exception {
            assertEquals(watch.viewport.chunks(), watch.completed(storage), "ALL requested chunks need fine completion");
            assertTrue(watch.firstNanos > 0 && watch.allNanos >= watch.firstNanos, "must observe real publication");
            assertTrue(storage.writeCounter() > 0, "WorkBatch must notify the real storage");
            assertTrue(units().stream().allMatch(u -> u.getClass()
                    == (mode.fullVertical() ? FullChunkWorkUnit.class : LayerChunkWorkUnit.class)));
            assertTrue(units().stream().noneMatch(u -> u.state() == TaskState.FAILED), "no isolated unit failure hidden by isIdle");
            // Independent seeded vanilla resolver, not another WorkUnit/apply pass.
            final Climate.Sampler reference = RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), SEED, noiseSettings)
                    .createClimateSampler(SamplerContext.EMPTY_UNCACHED);
            final Viewport v = watch.viewport;
            final Map<PreviewSection, Integer> expectedVersions = new java.util.IdentityHashMap<>();
            final Collection<List<ChunkPos>> orders;
            if (orderedSampler != null) {
                orders = orderedSampler.orders;
            } else {
                List<ChunkPos> chunks = new ArrayList<>();
                for (int x = v.x(); x < v.x() + v.width(); x++) {
                    for (int z = v.z(); z < v.z() + v.height(); z++) chunks.add(new ChunkPos(x, z));
                }
                orders = List.of(chunks);
            }
            final java.util.Set<ChunkPos> visited = new java.util.HashSet<>();
            for (List<ChunkPos> order : orders) {
                // RTree retains a thread's last leaf when distances tie. Rebuild its
                // index for each worker rather than accepting any equidistant biome.
                final var source = orderedSampler == null ? biomeSource
                        : MultiNoiseBiomeSource.createFromList(new Climate.ParameterList<>(parameters.values()));
                final var resolver = source.createResolver(reference);
                for (ChunkPos chunk : order) {
                    assertTrue(v.contains(chunk) && visited.add(chunk), "unexpected or duplicate chunk " + chunk);
                    for (int y = mode.firstY(); y <= mode.lastY(); y += WorkManager.Y_BLOCK_STRIDE) {
                        for (int channel = 0; channel < mode.channels(); channel++) {
                            final PreviewSection section = storage.section4(chunk, y, CHANNELS[channel]);
                            assertTrue(section.writeVersion() > 0, "written section at " + chunk + "/" + y + "/" + channel);
                            expectedVersions.merge(section, 1, Integer::sum);
                            // Only the primary BIOME section gets a completion bit.
                            assertEquals(channel == 0 && y == mode.completionY(), section.isCompletedFine(chunk),
                                    "production completion scope at " + chunk + "/" + y + "/" + channel);
                        }
                        for (BlockPos p : new FullQuartSampler().blocksForChunk(chunk, y)) {
                            final int qx = QuartPos.fromBlock(p.getX());
                            final int qy = QuartPos.fromBlock(p.getY());
                            final int qz = QuartPos.fromBlock(p.getZ());
                            final String key = resolver.getNoiseBiome(qx, qy, qz).unwrapKey().orElseThrow().identifier().toString();
                            final short expectedBiome = previewData.biome2Id().getShort(key);
                            assertTrue(expectedBiome >= 0, "fixture must map every vanilla biome: " + key);
                            assertEquals(expectedBiome, storage.getRawData4(qx, qy, qz, CHANNELS[0]), "biome at " + p);
                            if (mode.raw()) {
                                final float[] raw = {
                                        reference.temperature().sampleValue(p.getX(), y, p.getZ()),
                                        reference.humidity().sampleValue(p.getX(), y, p.getZ()),
                                        reference.continentalness().sampleValue(p.getX(), y, p.getZ()),
                                        reference.erosion().sampleValue(p.getX(), y, p.getZ()),
                                        reference.depth().sampleValue(p.getX(), y, p.getZ()),
                                        reference.weirdness().sampleValue(p.getX(), y, p.getZ())
                                };
                                for (int c = 0; c < raw.length; c++) {
                                    assertEquals(rawShort(raw[c], RAW_FACTORS[c]),
                                            storage.getRawData4(qx, qy, qz, CHANNELS[c + 1]), "raw channel " + c + " at " + p);
                                }
                            }
                        }
                    }
                }
            }
            assertEquals(v.chunks(), visited.size(), "must verify every target chunk");
            // In this disjoint, cold-storage fixture every target unit publishes
            // exactly once. Counts are per real WorkResult, not per cell/batch.
            for (var entry : expectedVersions.entrySet()) {
                assertEquals(entry.getValue().longValue(), entry.getKey().writeVersion(), "exact per-result section version");
            }
        }

        Stats stats(Viewport latest) throws Exception {
            final List<WorkBatch> batches = history.snapshot();
            int unitCount = 0, canceled = 0, interrupted = 0, outside = 0, stale = 0;
            long first = Long.MAX_VALUE, last = Long.MIN_VALUE;
            for (WorkBatch batch : batches) {
                if ((Long) get(WorkBatch.class, batch, "epochAtQueue") != manager.epoch()) stale++;
                for (WorkUnit unit : batch.workUnits) {
                    unitCount++;
                    if (unit.isCanceled()) canceled++;
                    if (unit.wasInterrupted()) interrupted++;
                    if (!latest.contains(unit.chunk())) outside++;
                    final long created = (Long) get(WorkUnit.class, unit, "taskCreatedAtNanos");
                    first = Math.min(first, created);
                    last = Math.max(last, created);
                }
            }
            return new Stats(batches.size(), unitCount, canceled, interrupted, outside, stale, first, last);
        }

        void assertNoGpu() throws Exception {
            assertFalse(GpuPolicy.enabled());
            assertEquals(false, get(SampleUtils.class, utils, "gpuHeightScanTried"), "CPU chain must not try device creation");
            assertNull(get(SampleUtils.class, utils, "gpuHeightScan"));
        }

        @Override
        public void close() throws Exception {
            gates.forEach(Gate::release); // Release every correctness gate even when an assertion fails.
            if (events != null) events.shutdownNow();
            try {
                // Do not call manager.cancel()/SampleUtils.close(): the minimal
                // injected sampler owns no level, server, device or runtime to close.
                if (workers != null && queuePool != null) invoke(manager, "shutdownExecutors");
            } finally {
                if (queuePool != null) queuePool.shutdownNow();
                if (workers != null) workers.shutdownNow();
                if (events != null) assertTrue(events.awaitTermination(10, TimeUnit.SECONDS), "event thread leaked");
                if (queuePool != null) assertTrue(queuePool.awaitTermination(10, TimeUnit.SECONDS), "queue thread leaked");
                if (workers != null) assertTrue(workers.awaitTermination(10, TimeUnit.SECONDS), "worker threads leaked");
            }
        }
    }

    private static PreviewData previewData() {
        final Object2ShortOpenHashMap<String> biomes = new Object2ShortOpenHashMap<>();
        biomes.defaultReturnValue((short) -1);
        final var names = biomeSource.possibleBiomes().stream()
                .map(holder -> holder.unwrapKey().orElseThrow().identifier().toString()).sorted().toList();
        for (String name : names) biomes.put(name, (short) biomes.size());
        assertFalse(biomes.isEmpty());
        final Object2ShortOpenHashMap<String> structures = new Object2ShortOpenHashMap<>();
        structures.defaultReturnValue((short) -1);
        return new PreviewData(new PreviewData.BiomeData[0], new PreviewData.StructureData[0],
                biomes, structures, List.of(), Map.of());
    }

    private static short rawShort(float value, double factor) {
        final long scaled = (long) (value * factor * (double) Short.MAX_VALUE);
        final short result = (short) Math.min(Short.MAX_VALUE, Math.max(Short.MIN_VALUE, scaled));
        return result == Short.MIN_VALUE ? (short) (Short.MIN_VALUE + 1) : result;
    }

    private static int integer(String suffix, int fallback, int min, int max) {
        final int result = Integer.parseInt(System.getProperty(PREFIX + "." + suffix, Integer.toString(fallback)));
        if (result < min || result > max) throw new IllegalArgumentException(PREFIX + "." + suffix + " must be " + min + ".." + max);
        return result;
    }

    private static void summary(String metric, long[] values) {
        final long[] sorted = values.clone();
        Arrays.sort(sorted);
        System.out.printf(Locale.ROOT, "[WP-VIEWPORT] summary metric=%s,repeats=%d,min=%d,median=%d,max=%d%n",
                metric, values.length, sorted[0], sorted[sorted.length / 2], sorted[sorted.length - 1]);
    }

    private static void join(Future<?> future, long deadline) throws Exception {
        final long remaining = deadline - System.nanoTime();
        assertTrue(remaining > 0, "real viewport pipeline exceeded its deadline");
        future.get(remaining, TimeUnit.NANOSECONDS); // Propagate worker/queue/event failures.
    }

    private static Object get(Class<?> type, Object target, String name) throws Exception {
        final Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static void set(Class<?> type, Object target, String name, Object value) throws Exception {
        final Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static Object invoke(Object target, String name) throws Exception {
        final Method method = WorkManager.class.getDeclaredMethod(name);
        method.setAccessible(true);
        try { return method.invoke(target); }
        catch (InvocationTargetException e) {
            if (e.getCause() instanceof Exception exception) throw exception;
            if (e.getCause() instanceof Error error) throw error;
            throw e;
        }
    }

    /** Same constructor-bypass technique as SampleUtilsBatchTest; no world/server boot. */
    private static <T> T allocate(Class<T> type) throws Exception {
        final Class<?> unsafe = Class.forName("sun.misc.Unsafe");
        final Field field = unsafe.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return type.cast(unsafe.getMethod("allocateInstance", Class.class).invoke(field.get(null), type));
    }
}
