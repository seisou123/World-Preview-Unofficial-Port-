// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend;

import caeruleusTait.world.preview.RenderSettings;
import caeruleusTait.world.preview.WorldPreviewConfig;
import caeruleusTait.world.preview.backend.storage.PreviewStorage;
import caeruleusTait.world.preview.backend.worker.SampleUtils;
import caeruleusTait.world.preview.backend.worker.WorkBatch;
import caeruleusTait.world.preview.backend.worker.WorkUnit;
import caeruleusTait.world.preview.testing.TestBootstrap;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.*;

/** Forces suspend between estimate submit and batch registration without timing-based sleeps. */
class WorkManagerEstimateSuspendRaceTest {
    @BeforeAll static void bootstrap() {
        SharedConstants.tryDetectVersion();
        new caeruleusTait.world.preview.testing.MinecraftBootstrapExtension().beforeAll(null);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void suspendedNeverRunBatchCannotPoisonEstimateOrExactInflightAfterResume(boolean replaceBeforeRegistration) throws Exception {
        TestBootstrap.installWorldPreview();
        WorkManager manager = new WorkManager(new RenderSettings(), WorldPreviewConfig.defaults());
        set(manager, "previewStorage", new PreviewStorage(0, 0));
        call(manager, "exitDragTier"); // establishes a final tier only when a stage exists
        var tierClass = Class.forName(WorkManager.class.getName() + "$SamplingTier");
        var ctor = tierClass.getDeclaredConstructors()[0];
        ctor.setAccessible(true);
        set(manager, "samplingTier", ctor.newInstance(
                new caeruleusTait.world.preview.backend.sampler.FullQuartSampler(), null, null,
                FillLevel.FULL, true, 0L));

        GateExecutor submitted = new GateExecutor(true);
        GateExecutor oldQueue = new GateExecutor(false);
        GateExecutor resumed = new GateExecutor(false);
        GateExecutor resumedQueue = new GateExecutor(false);
        RegistrationList registration = new RegistrationList();
        set(manager, "executorService", submitted);
        set(manager, "queueChunksService", oldQueue);
        set(manager, "currentBatches", registration);
        long epoch = manager.epoch();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicReference<Integer> queued = new AtomicReference<>();
        Thread producer = new Thread(() -> {
            try { queued.set(manager.queueEstimateLevel(manager.new QueuePass(), List.of(new ChunkPos(0, 0)), 16)); }
            catch (Throwable t) { failure.set(t); }
        }, "estimate-suspend-registration-test");
        producer.setDaemon(true);
        try {
            producer.start();
            assertTrue(submitted.submitted.await(5, TimeUnit.SECONDS));
            synchronized (registration) {
                // submit is blocked while holding futures; finish it now, while this
                // thread owns currentBatches, so registration cannot beat suspend.
                submitted.returnFromSubmit.countDown();
                assertTrue(registration.awaitAttempt(producer), "producer must reach the batch-registration monitor");
                manager.suspend();
                assertEquals(epoch, manager.epoch(), "suspend intentionally retains worldgen epoch");
                assertTrue(submitted.isShutdown());
                assertTrue(submitted.jobs.get(0).isCancelled(), "the submitted future never starts");
                assertTrue(registration.isEmpty(), "suspend clears the list before late registration");
                if (replaceBeforeRegistration) {
                    set(manager, "executorService", resumed);
                    set(manager, "queueChunksService", resumedQueue);
                }
            }
            producer.join(5_000);
            assertFalse(producer.isAlive());
            assertNull(failure.get());
            assertEquals(1, queued.get());
            assertEquals(1, registration.size());
            assertTrue(registration.get(0).isCanceled(), "late never-run batch must be terminal even after a pool replacement");
            assertTrue(registration.get(0).workUnits.get(0).isCanceled());
            assertTrue(inflightEstimates(manager).isEmpty(), "resume must be able to offer the same region again");
            assertTrue(inflightExact(manager).isEmpty(), "a substitute must never block exact height sampling");

            if (!replaceBeforeRegistration) {
                set(manager, "executorService", resumed);
                set(manager, "queueChunksService", resumedQueue);
            }
            set(manager, "shouldEarlyAbortQueuing", false); // mirror resumeAfterSuspend
            assertEquals(1, manager.queueEstimateLevel(manager.new QueuePass(), List.of(new ChunkPos(0, 0)), 16), "same estimate anchor requeues after resume");
            assertEquals(1, resumed.jobs.size());
            assertEquals(1, inflightEstimates(manager).size());
            assertTrue(inflightExact(manager).isEmpty(), "the requeued estimate also leaves exact work unblocked");
        } finally {
            submitted.returnFromSubmit.countDown();
            producer.interrupt();
            producer.join(5_000);
            for (WorkBatch batch : registration) batch.cancel();
            submitted.shutdownNow();
            oldQueue.shutdownNow();
            resumed.shutdownNow();
            resumedQueue.shutdownNow();
            assertFalse(producer.isAlive(), "test producer must terminate");
        }
    }

    @Test
    void exactQueueCancelsBatchSubmittedToReplacedExecutor() throws Exception {
        TestBootstrap.installWorldPreview();
        WorkManager manager = new WorkManager(new RenderSettings(), WorldPreviewConfig.defaults());
        set(manager, "previewStorage", new PreviewStorage(0, 0));

        GateExecutor submitted = new GateExecutor(true);
        GateExecutor oldQueue = new GateExecutor(false);
        GateExecutor resumed = new GateExecutor(false);
        GateExecutor resumedQueue = new GateExecutor(false);
        RegistrationList registration = new RegistrationList();
        set(manager, "executorService", submitted);
        set(manager, "queueChunksService", oldQueue);
        set(manager, "currentBatches", registration);
        BiFunction<ChunkPos, Integer, WorkUnit> factory = (pos, y) -> new QueueWorkUnit(manager, pos, y);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicReference<Integer> queued = new AtomicReference<>();
        Thread producer = new Thread(() -> {
            try {
                queued.set(manager.queueForLevel(manager.new QueuePass(), List.of(new ChunkPos(0, 0)), 0, 1,
                        PreviewStorage.FLAG_HEIGHT, factory));
            } catch (Throwable t) {
                failure.set(t);
            }
        }, "exact-suspend-registration-test");
        producer.setDaemon(true);
        try {
            producer.start();
            assertTrue(submitted.submitted.await(5, TimeUnit.SECONDS));
            synchronized (registration) {
                submitted.returnFromSubmit.countDown();
                assertTrue(registration.awaitAttempt(producer), "producer must reach the batch-registration monitor");
                manager.suspend();
                assertTrue(submitted.isShutdown());
                assertTrue(submitted.jobs.get(0).isCancelled(), "the submitted future never starts");
                assertTrue(registration.isEmpty());
                set(manager, "executorService", resumed);
                set(manager, "queueChunksService", resumedQueue);
            }
            producer.join(5_000);
            assertFalse(producer.isAlive());
            assertNull(failure.get());
            assertEquals(1, queued.get());
            assertEquals(1, registration.size());
            assertTrue(registration.get(0).isCanceled(), "a batch from the replaced executor must be canceled");
            assertTrue(inflightExact(manager).isEmpty(), "a canceled old-pool batch cannot suppress exact requeue");
            set(manager, "shouldEarlyAbortQueuing", false); // mirror resumeAfterSuspend
            assertEquals(1, manager.queueForLevel(manager.new QueuePass(), List.of(new ChunkPos(0, 0)), 0, 1,
                    PreviewStorage.FLAG_HEIGHT, factory), "the same exact chunk must be requeueable");
            assertEquals(1, resumed.jobs.size());
        } finally {
            submitted.returnFromSubmit.countDown();
            producer.interrupt();
            producer.join(5_000);
            for (WorkBatch batch : registration) batch.cancel();
            submitted.shutdownNow();
            oldQueue.shutdownNow();
            resumed.shutdownNow();
            resumedQueue.shutdownNow();
            assertFalse(producer.isAlive(), "test producer must terminate");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void samePoolEpochChangeBeforeRegistrationCannotPoisonRequeue(boolean estimate) throws Exception {
        TestBootstrap.installWorldPreview();
        WorkManager manager = new WorkManager(new RenderSettings(), WorldPreviewConfig.defaults());
        set(manager, "previewStorage", new PreviewStorage(0, 0));
        var ctor = Class.forName(WorkManager.class.getName() + "$SamplingTier").getDeclaredConstructors()[0];
        ctor.setAccessible(true);
        set(manager, "samplingTier", ctor.newInstance(
                new caeruleusTait.world.preview.backend.sampler.FullQuartSampler(), null, null,
                FillLevel.FULL, true, 0L));
        Field epochField = WorkManager.class.getDeclaredField("sessionEpoch");
        epochField.setAccessible(true);
        var epoch = (java.util.concurrent.atomic.AtomicLong) epochField.get(manager);
        RegistrationList registration = new RegistrationList();
        set(manager, "currentBatches", registration);
        // Model the in-place rebuild after acceptance but before registration:
        // the pool survives and the canceled task can never mark itself finished.
        GateExecutor pool = new GateExecutor(false) {
            @Override public Future<?> submit(Runnable task) {
                Future<?> future = super.submit(task);
                if (jobs.size() == 1) {
                    epoch.incrementAndGet();
                    future.cancel(false);
                }
                return future;
            }
        };
        set(manager, "executorService", pool);
        List<ChunkPos> anchor = List.of(new ChunkPos(0, 0));
        java.util.function.IntSupplier queue = () -> estimate
                ? manager.queueEstimateLevel(manager.new QueuePass(), anchor, 16)
                : manager.queueForLevel(manager.new QueuePass(), anchor, 0, 1, PreviewStorage.FLAG_HEIGHT,
                        (pos, y) -> new QueueWorkUnit(manager, pos, y));
        try {
            assertEquals(1, queue.getAsInt());
            assertTrue(registration.get(0).isCanceled(), "late registration for a previous epoch");
            assertTrue(inflightExact(manager).isEmpty());
            assertTrue(inflightEstimates(manager).isEmpty());
            assertEquals(1, queue.getAsInt());
            assertEquals(2, pool.jobs.size());
            assertFalse(registration.get(1).isCanceled());
        } finally {
            registration.forEach(WorkBatch::cancel);
            pool.shutdownNow();
        }
    }

    @Test
    void exactQueueDoesNotRegisterAnEmptyTrailingBatchAtExactBoundary() throws Exception {
        TestBootstrap.installWorldPreview();
        WorkManager manager = new WorkManager(new RenderSettings(), WorldPreviewConfig.defaults());
        set(manager, "previewStorage", new PreviewStorage(0, 0));
        GateExecutor executor = new GateExecutor(false);
        RegistrationList registration = new RegistrationList();
        set(manager, "executorService", executor);
        set(manager, "currentBatches", registration);
        BiFunction<ChunkPos, Integer, WorkUnit> factory = (pos, y) -> new QueueWorkUnit(manager, pos, y);
        List<ChunkPos> chunks = new ArrayList<>();
        for (int x = 0; x < 16; x++) chunks.add(new ChunkPos(x, 0));

        assertEquals(16, manager.queueForLevel(manager.new QueuePass(), chunks, 0, 16, PreviewStorage.FLAG_HEIGHT, factory));
        assertEquals(1, executor.jobs.size());
        assertEquals(1, registration.size());
        assertEquals(16, registration.get(0).workUnits.size());
        registration.forEach(WorkBatch::cancel);
        executor.shutdownNow();
    }

    @Test
    void estimateQueueDoesNotRegisterAnEmptyTrailingBatchAtExactBoundary() throws Exception {
        TestBootstrap.installWorldPreview();
        WorkManager manager = new WorkManager(new RenderSettings(), WorldPreviewConfig.defaults());
        set(manager, "previewStorage", new PreviewStorage(0, 0));
        var tierClass = Class.forName(WorkManager.class.getName() + "$SamplingTier");
        var ctor = tierClass.getDeclaredConstructors()[0];
        ctor.setAccessible(true);
        set(manager, "samplingTier", ctor.newInstance(
                new caeruleusTait.world.preview.backend.sampler.FullQuartSampler(), null, null,
                FillLevel.FULL, true, 0L));
        GateExecutor executor = new GateExecutor(false);
        RegistrationList registration = new RegistrationList();
        set(manager, "executorService", executor);
        set(manager, "currentBatches", registration);

        assertEquals(4, manager.queueEstimateLevel(manager.new QueuePass(), List.of(new ChunkPos(0, 0), new ChunkPos(1, 0),
                new ChunkPos(2, 0), new ChunkPos(3, 0)), 16));
        assertEquals(1, executor.jobs.size());
        assertEquals(1, registration.size());
        assertEquals(4, registration.get(0).workUnits.size());
        WorkBatch estimate = registration.get(0);
        assertEquals(estimate.workUnits, estimate.taskGroup().tasks(), "the group must contain every estimated anchor");
        assertFalse(estimate.taskGroup().isComplete());
        estimate.taskGroup().pauseAll();
        assertTrue(estimate.workUnits.stream().allMatch(WorkUnit::isPaused));
        estimate.taskGroup().resumeAll();
        assertTrue(estimate.workUnits.stream().noneMatch(WorkUnit::isPaused));
        registration.forEach(WorkBatch::cancel);
        executor.shutdownNow();
    }

    @ParameterizedTest
    @ValueSource(strings = {"pending", "epoch", "resume"})
    void invalidationDuringConstructionDoesNotSubmitOrLoseRetainedWork(String reason) throws Exception {
        TestBootstrap.installWorldPreview();
        WorkManager manager = new WorkManager(new RenderSettings(), WorldPreviewConfig.defaults());
        set(manager, "previewStorage", new PreviewStorage(0, 0));
        GateExecutor old = new GateExecutor(false);
        GateExecutor replacement = new GateExecutor(false);
        RegistrationList registration = new RegistrationList();
        set(manager, "executorService", old);
        set(manager, "currentBatches", registration);
        try {
            var pass = manager.new QueuePass();
            assertEquals(1, manager.queueForLevel(pass, List.of(new ChunkPos(0, 0)), 0, 1,
                    PreviewStorage.FLAG_HEIGHT, (pos, y) -> new QueueWorkUnit(manager, pos, y)));
            WorkBatch retained = registration.get(0);
            var constructions = new java.util.concurrent.atomic.AtomicInteger();
            Field epoch = WorkManager.class.getDeclaredField("sessionEpoch");
            epoch.setAccessible(true);
            var generation = (java.util.concurrent.atomic.AtomicLong) epoch.get(manager);
            assertEquals(0, manager.queueForLevel(pass, List.of(new ChunkPos(0, 0), new ChunkPos(1, 0),
                    new ChunkPos(2, 0)), 0, 1, PreviewStorage.FLAG_HEIGHT, (pos, y) -> {
                constructions.incrementAndGet();
                QueueWorkUnit unit = new QueueWorkUnit(manager, pos, y);
                try {
                    switch (reason) {
                        case "pending" -> set(manager, "shouldEarlyAbortQueuing", true);
                        case "epoch" -> generation.incrementAndGet();
                        case "resume" -> set(manager, "executorService", replacement);
                        default -> throw new AssertionError(reason);
                    }
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
                return unit;
            }));
            assertEquals(1, constructions.get());
            assertEquals(List.of(retained), registration);
            assertFalse(retained.isCanceled());
            assertEquals(1, old.jobs.size());
            assertTrue(replacement.jobs.isEmpty());
            assertEquals(pass.epoch + (reason.equals("epoch") ? 1 : 0), manager.epoch());
        } finally {
            registration.forEach(WorkBatch::cancel);
            old.shutdownNow();
            replacement.shutdownNow();
        }
    }

    @Test
    void exactKthSubmitRejectionTracksOnlyAcceptedPrefix() throws Exception {
        verifyPartialSubmit(false);
    }

    @Test
    void estimateKthSubmitRejectionTracksOnlyAcceptedPrefix() throws Exception {
        verifyPartialSubmit(true);
    }

    private static void verifyPartialSubmit(boolean estimate) throws Exception {
        for (int rejectedBatch : new int[] {1, 2, 3}) {
            for (String invalidation : List.of("none", "epoch", "pool", "shutdown")) {
                TestBootstrap.installWorldPreview();
                WorkManager manager = new WorkManager(new RenderSettings(), WorldPreviewConfig.defaults());
                PreviewStorage storage = new PreviewStorage(0, 0);
                set(manager, "previewStorage", storage);
                var ctor = Class.forName(WorkManager.class.getName() + "$SamplingTier").getDeclaredConstructors()[0];
                ctor.setAccessible(true);
                set(manager, "samplingTier", ctor.newInstance(
                        new caeruleusTait.world.preview.backend.sampler.FullQuartSampler(), null, null,
                        FillLevel.FULL, true, 0L));
                Object futuresLock = get(manager, "futures");
                RegistrationList registration = new RegistrationList() {
                    @Override public boolean addAll(Collection<? extends WorkBatch> batches) {
                        assertFalse(Thread.holdsLock(futuresLock), "no futures -> currentBatches nesting");
                        return super.addAll(batches);
                    }
                };
                set(manager, "currentBatches", registration);
                var epoch = (java.util.concurrent.atomic.AtomicLong) get(manager, "sessionEpoch");
                GateExecutor replacement = new GateExecutor(false);
                RejectedExecutionException rejection = new RejectedExecutionException("injected kth rejection");
                GateExecutor pool = new GateExecutor(false) {
                    int attempts;
                    @Override public Future<?> submit(Runnable task) {
                        if (++attempts == rejectedBatch) {
                            switch (invalidation) {
                                case "epoch" -> epoch.incrementAndGet();
                                case "pool" -> {
                                    try { set(manager, "executorService", replacement); }
                                    catch (Exception e) { throw new AssertionError(e); }
                                }
                                case "shutdown" -> shutdown();
                                default -> { }
                            }
                            throw rejection;
                        }
                        return super.submit(task);
                    }
                };
                set(manager, "executorService", pool);
                set(manager, "queueChunksService", replacement);
                List<ChunkPos> chunks = List.of(new ChunkPos(0, 0), new ChunkPos(32, 0),
                        new ChunkPos(64, 0), new ChunkPos(96, 0));
                java.util.function.IntSupplier queue = () -> estimate
                        ? manager.queueEstimateLevel(manager.new QueuePass(), chunks, 16)
                        : manager.queueForLevel(manager.new QueuePass(), chunks, 0, 1,
                                PreviewStorage.FLAG_HEIGHT, (pos, y) -> new QueueWorkUnit(manager, pos, y));
                try {
                    assertSame(rejection, assertThrows(RejectedExecutionException.class, queue::getAsInt),
                            "preserve the original failure for the wrapper");
                    int accepted = rejectedBatch - 1;
                    assertEquals(accepted, pool.jobs.size());
                    assertEquals(accepted, ((List<?>) futuresLock).size());
                    assertEquals(accepted, registration.size(), "never register rejected or unsubmitted tail");
                    List<WorkBatch> prefix = List.copyOf(registration);
                    List<ChunkPos> orderedPrefix = estimate
                            ? List.of(chunks.get(1), chunks.get(0)) : List.of(chunks.get(1), chunks.get(2));
                    assertEquals(orderedPrefix.subList(0, accepted),
                            prefix.stream().map(b -> b.workUnits.get(0).chunk()).toList());
                    var acceptedChunks = new HashSet<Long>();
                    boolean stale = !invalidation.equals("none");
                    for (WorkBatch batch : registration) {
                        assertEquals(1, batch.workUnits.size());
                        assertEquals(stale, batch.isCanceled(), "late prefix retains lifecycle checks");
                        assertEquals(stale, batch.workUnits.get(0).isCanceled());
                        acceptedChunks.add(batch.workUnits.get(0).chunk().toLong());
                    }
                    assertEquals(accepted, acceptedChunks.size());
                    var inflight = estimate ? inflightEstimates(manager) : inflightExact(manager);
                    assertEquals(stale ? java.util.Set.of() : acceptedChunks, inflight);
                    if (estimate) assertTrue(inflightExact(manager).isEmpty());
                    assertEquals(0L, storage.writeCounter(), "holding executor never publishes");

                    set(manager, "executorService", pool);
                    pool.shutdown = false;
                    assertEquals(stale ? 4 : 4 - accepted, queue.getAsInt(),
                            "live prefix dedups; stale prefix and never-submitted tail can retry");
                    manager.pause();
                    assertTrue(registration.stream().flatMap(b -> b.workUnits.stream()).allMatch(WorkUnit::isPaused));
                    manager.suspend();
                    assertTrue(registration.isEmpty());
                    assertTrue(prefix.stream().allMatch(WorkBatch::isCanceled), "suspend cancels accepted prefix");
                    assertTrue(prefix.stream().flatMap(b -> b.workUnits.stream()).allMatch(WorkUnit::isCanceled));
                    assertTrue(pool.jobs.stream().allMatch(Future::isCancelled), "all accepted futures remain tracked");
                } finally {
                    registration.forEach(WorkBatch::cancel);
                    pool.shutdownNow();
                    replacement.shutdownNow();
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void wrapperSubmitFailureReleasesReservationAndSameViewportCanRetry(boolean rejected) throws Exception {
        TestBootstrap.installWorldPreview();
        var prepared = new java.util.concurrent.atomic.AtomicInteger();
        WorkManager manager = new WorkManager(new RenderSettings(), WorldPreviewConfig.defaults()) {
            @Override void queueRangeReal(BlockPos min, BlockPos max, QueuePass pass) {
                prepared.incrementAndGet();
            }
        };
        Class<?> unsafe = Class.forName("sun.misc.Unsafe");
        Field field = unsafe.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        set(manager, "sampleUtils", unsafe.getMethod("allocateInstance", Class.class)
                .invoke(field.get(null), SampleUtils.class));
        RuntimeException failure = rejected ? new RejectedExecutionException("injected wrapper rejection")
                : new IllegalStateException("injected wrapper submit failure");
        GateExecutor queue = new GateExecutor(false) {
            boolean first = true;
            @Override public Future<?> submit(Runnable task) {
                if (first) {
                    first = false;
                    throw failure;
                }
                return super.submit(task);
            }
        };
        GateExecutor workers = new GateExecutor(false);
        set(manager, "executorService", workers);
        set(manager, "queueChunksService", queue);
        BlockPos pos = new BlockPos(0, 64, 0);
        try {
            if (rejected) manager.queueRange(pos, pos);
            else assertSame(failure, assertThrows(IllegalStateException.class, () -> manager.queueRange(pos, pos)));
            assertNull(get(manager, "queueOwner"));
            assertNull(get(manager, "pendingTopLeft"));
            assertNull(get(manager, "pendingBottomRight"));
            assertNull(get(manager, "lastQueuedTopLeft"));
            assertNull(get(manager, "lastQueuedBotRight"));
            assertTrue(manager.isIdle());
            assertFalse(manager.isQueueRunning());
            assertEquals(0, prepared.get());
            manager.queueRange(pos, pos);
            assertNotNull(get(manager, "queueOwner"));
            assertFalse(manager.isIdle());
            assertEquals(1, queue.jobs.size());
            queue.jobs.get(0).run();
            queue.jobs.get(0).get(5, TimeUnit.SECONDS);
            assertEquals(1, prepared.get());
            assertNull(get(manager, "queueOwner"));
        } finally {
            workers.shutdownNow();
            queue.shutdownNow();
        }
    }

    private static Object get(WorkManager manager, String name) throws Exception {
        Field field = WorkManager.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(manager);
    }

    private static final class QueueWorkUnit extends WorkUnit {
        QueueWorkUnit(WorkManager manager, ChunkPos pos, int y) {
            super(manager, null, pos, null, y);
        }

        @Override
        protected List<caeruleusTait.world.preview.backend.worker.WorkResult> doWork() {
            return List.of();
        }

        @Override
        public long flags() {
            return PreviewStorage.FLAG_HEIGHT;
        }
    }

    private static it.unimi.dsi.fastutil.longs.LongOpenHashSet inflightEstimates(WorkManager manager) throws Exception {
        return (it.unimi.dsi.fastutil.longs.LongOpenHashSet) call(manager, "collectInflightEstimates");
    }

    private static it.unimi.dsi.fastutil.longs.LongOpenHashSet inflightExact(WorkManager manager) throws Exception {
        Method method = WorkManager.class.getDeclaredMethod("collectInflightChunks", long.class, int.class);
        method.setAccessible(true);
        return (it.unimi.dsi.fastutil.longs.LongOpenHashSet) method.invoke(manager, PreviewStorage.FLAG_HEIGHT, 0);
    }

    private static Object call(Object target, String name) throws Exception {
        Method method = target.getClass().getDeclaredMethod(name);
        method.setAccessible(true);
        return method.invoke(target);
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field field = WorkManager.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static class RegistrationList extends ArrayList<WorkBatch> {
        boolean awaitAttempt(Thread producer) {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (producer.isAlive() && System.nanoTime() < deadline) {
                if (producer.getState() == Thread.State.BLOCKED) return true;
                Thread.onSpinWait();
            }
            return false;
        }
    }

    /** Accepts FutureTasks but never runs them, making cancellation-before-start deterministic. */
    private static class GateExecutor extends AbstractExecutorService {
        final boolean gate;
        final CountDownLatch submitted = new CountDownLatch(1);
        final CountDownLatch returnFromSubmit = new CountDownLatch(1);
        final List<FutureTask<?>> jobs = new ArrayList<>();
        volatile boolean shutdown;
        GateExecutor(boolean gate) { this.gate = gate; }
        @Override public Future<?> submit(Runnable task) {
            FutureTask<?> future = new FutureTask<>(task, null);
            jobs.add(future);
            submitted.countDown();
            if (gate) {
                try { assertTrue(returnFromSubmit.await(5, TimeUnit.SECONDS)); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
            }
            return future;
        }
        @Override public void execute(Runnable task) { throw new AssertionError("submit override must be used"); }
        @Override public void shutdown() { shutdown = true; }
        @Override public List<Runnable> shutdownNow() { shutdown(); jobs.forEach(job -> job.cancel(false)); return List.of(); }
        @Override public boolean isShutdown() { return shutdown; }
        @Override public boolean isTerminated() { return shutdown; }
        @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return shutdown; }
    }
}
