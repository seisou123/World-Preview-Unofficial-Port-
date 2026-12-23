package caeruleusTait.world.preview.backend;

import caeruleusTait.world.preview.RenderSettings;
import caeruleusTait.world.preview.WorldPreviewConfig;
import caeruleusTait.world.preview.backend.analysis.WorldgenContext;
import caeruleusTait.world.preview.backend.storage.PreviewStorage;
import caeruleusTait.world.preview.backend.storage.PreviewStorageCacheManager;
import caeruleusTait.world.preview.backend.worker.SampleUtils;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.levelgen.WorldOptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** Exercises production request acceptance and lifecycle with a manually driven queue. */
class WorkManagerDrainTest {
    private static final BlockPos A = new BlockPos(0, 64, 0);
    private static final BlockPos B = new BlockPos(1600, 64, 0);
    private static final BlockPos C = new BlockPos(3200, 64, 0);

    @BeforeAll
    static void bootstrap() {
        // Creating the dimension token for the in-place rebuild loads its registry codecs.
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void startupRequestsReserveOneOwnerAndPrepareOnlyLatest() throws Exception {
        try (Fixture f = new Fixture()) {
            f.manager.request(A);
            Object owner = get(f.manager, "queueOwner");
            assertNotNull(owner);
            assertFalse(f.manager.isQueueRunning(), "reservation is not execution");
            assertFalse(f.manager.isIdle(), "reserved queue must not trigger premature stage advancement");
            f.manager.request(B);
            f.manager.request(C);
            assertSame(owner, get(f.manager, "queueOwner"));
            assertEquals(1, f.queue.jobs.size(), "one submit before startup");
            assertEquals(C, get(f.manager, "pendingTopLeft"));
            f.queue.run(0);
            assertEquals(List.of(C), f.manager.ranges);
            assertEquals(3, f.manager.externalRequests.get(), "drain must not call public queueRange");
            f.assertReleased();
        }
    }

    @Test
    void returningToAWhileReservedKeepsLatestAWithoutPreparingB() throws Exception {
        try (Fixture f = new Fixture()) {
            f.manager.request(A);
            f.manager.request(B);
            f.manager.request(A);
            f.queue.run(0);
            assertEquals(List.of(A), f.manager.ranges);
            assertEquals(1, f.queue.jobs.size());
        }
    }

    @Test
    void runningOwnerClaimsPendingWithoutExternalResubmitOrAnIdleWindow() throws Exception {
        try (Fixture f = new Fixture()) {
            Gate first = f.gate();
            Gate second = f.gate();
            f.manager.body = (pos, pass) -> {
                assertTrue(f.manager.isQueueRunning());
                if (pos.equals(A)) first.stop();
                if (pos.equals(B)) second.stop();
            };
            f.manager.request(A);
            Object owner = get(f.manager, "queueOwner");
            Async drain = f.start(() -> f.queue.run(0));
            first.awaitEntered();
            f.manager.request(B);
            f.manager.request(B); // duplicate pending must not create another abort/request
            assertTrue((boolean) get(f.manager, "shouldEarlyAbortQueuing"));
            first.release();
            second.awaitEntered(); // B was claimed inside the SAME wrapper
            assertSame(owner, get(f.manager, "queueOwner"));
            assertNull(get(f.manager, "pendingTopLeft"));
            f.manager.request(C);
            f.manager.request(C);
            second.release();
            drain.finish();
            assertEquals(List.of(A, B, C), f.manager.ranges);
            assertTrue(f.manager.passes.stream().allMatch(p -> p == owner));
            assertEquals(1, f.queue.jobs.size(), "no finally -> queueRange -> submit handoff");
            assertEquals(5, f.manager.externalRequests.get());
            f.assertReleased();
        }
    }

    @Test
    void dedupAppliesBeforeStartupDuringExecutionAndAfterSuccess() throws Exception {
        try (Fixture f = new Fixture()) {
            Gate running = f.gate();
            f.manager.body = (pos, pass) -> running.stop();
            f.manager.request(A);
            f.manager.request(A);
            assertEquals(1, f.queue.jobs.size());
            Async drain = f.start(() -> f.queue.run(0));
            running.awaitEntered();
            f.manager.request(A);
            assertNull(get(f.manager, "pendingTopLeft"));
            assertFalse((boolean) get(f.manager, "shouldEarlyAbortQueuing"));
            running.release();
            drain.finish();
            f.manager.request(A);
            assertEquals(1, f.queue.jobs.size());
            assertEquals(List.of(A), f.manager.ranges);
            f.manager.forceQueueRange(A, A);
            assertFalse(f.manager.isQueueRunning());
            assertEquals(2, f.queue.jobs.size());
            f.queue.run(1);
            assertEquals(List.of(A, A), f.manager.ranges);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void yOnlyDedupKeepsExistingFullVerticalContract(boolean fullVertical) throws Exception {
        try (Fixture f = new Fixture()) {
            f.manager.config().buildFullVertChunk = fullVertical;
            BlockPos higher = new BlockPos(0, 72, 0);
            f.manager.request(A);
            f.queue.run(0);
            f.manager.request(higher);
            assertEquals(fullVertical ? 1 : 2, f.queue.jobs.size());
            if (!fullVertical) f.queue.run(1);
            assertEquals(fullVertical ? List.of(A) : List.of(A, higher), f.manager.ranges);
        }
    }

    @Test
    void resetAllowsSameViewportAndDoesNotClearPending() throws Exception {
        try (Fixture f = new Fixture()) {
            Gate running = f.gate();
            f.manager.body = (pos, pass) -> { if (pos.equals(A)) running.stop(); };
            f.manager.request(A);
            Async drain = f.start(() -> f.queue.run(0));
            running.awaitEntered();
            f.manager.request(B);
            f.manager.resetQueuedRange();
            assertEquals(B, get(f.manager, "pendingTopLeft"));
            f.manager.request(B);
            running.release();
            drain.finish();
            assertEquals(List.of(A, B), f.manager.ranges);
            assertEquals(1, f.queue.jobs.size());
        }
        try (Fixture f = new Fixture()) {
            Gate running = f.gate();
            AtomicInteger attempts = new AtomicInteger();
            f.manager.body = (pos, pass) -> { if (attempts.getAndIncrement() == 0) running.stop(); };
            f.manager.request(A);
            Async drain = f.start(() -> f.queue.run(0));
            running.awaitEntered();
            f.manager.resetQueuedRange();
            f.manager.request(A);
            running.release();
            drain.finish();
            assertEquals(List.of(A, A), f.manager.ranges);
            assertEquals(1, f.queue.jobs.size());
        }
    }

    @Test
    void failedPreparationReleasesReservationAndAllowsSameViewportRetry() throws Exception {
        try (Fixture f = new Fixture()) {
            AtomicInteger attempts = new AtomicInteger();
            f.manager.body = (pos, pass) -> {
                if (attempts.getAndIncrement() == 0) throw new IllegalStateException("injected preparation failure");
            };
            f.manager.request(A);
            f.queue.run(0);
            f.assertReleased();
            assertNull(get(f.manager, "lastQueuedTopLeft"));
            f.manager.request(A);
            assertEquals(2, f.queue.jobs.size());
            f.queue.run(1);
            assertEquals(List.of(A, A), f.manager.ranges);
        }
    }

    @Test
    void failureDoesNotEraseNewPendingDedupOrStopItsDrain() throws Exception {
        try (Fixture f = new Fixture()) {
            Gate fail = f.gate();
            f.manager.body = (pos, pass) -> {
                if (pos.equals(A)) {
                    fail.stop();
                    throw new IllegalStateException("injected failure with pending viewport");
                }
            };
            f.manager.request(A);
            Async drain = f.start(() -> f.queue.run(0));
            fail.awaitEntered();
            f.manager.request(B);
            fail.release();
            drain.finish();
            f.manager.request(B);
            assertEquals(List.of(A, B), f.manager.ranges);
            assertEquals(1, f.queue.jobs.size(), "failure must not erase latest successful range");
            f.assertReleased();
        }
    }

    @Test
    void rejectionReleasesReservationAndPermitsRetryWithoutChangingViewport() throws Exception {
        try (Fixture f = new Fixture()) {
            f.queue.rejectNext = true;
            f.manager.request(A);
            f.assertReleased();
            assertNull(get(f.manager, "lastQueuedTopLeft"));
            f.manager.request(A);
            assertFalse(f.manager.isQueueRunning());
            assertNotNull(get(f.manager, "queueOwner"));
            f.queue.run(0);
            assertEquals(List.of(A), f.manager.ranges);
            assertEquals(2, f.queue.submitAttempts);
        }
    }

    @Test
    void suspendInvalidatesBeforeShutdownAndStaleEntryCannotPrepare() throws Exception {
        try (Fixture f = new Fixture()) {
            Gate shutdown = f.gate();
            f.workers.shutdownGate = shutdown;
            f.manager.request(A);
            f.manager.request(B);
            long epoch = f.manager.epoch();
            Async suspending = f.start(f.manager::suspend);
            shutdown.awaitEntered(); // queue pool is not shut down yet
            assertEquals(epoch, f.manager.epoch());
            assertTrue((boolean) get(f.manager, "queueAcceptancePaused"));
            f.assertReleased();
            f.queue.jobs.get(0).raw.run(); // model already-started task, bypass Future cancellation
            assertTrue(f.manager.ranges.isEmpty());
            f.manager.request(C);
            assertEquals(1, f.queue.jobs.size());
            shutdown.release();
            suspending.finish();
            assertTrue(f.manager.isSuspended());
            f.assertReleased();
        }
    }

    @Test
    void oldRunningOwnerCannotDrainPendingOrReleaseResumedOwner() throws Exception {
        try (Fixture f = new Fixture()) {
            Gate old = f.gate();
            f.manager.body = (pos, pass) -> { if (pos.equals(A)) old.stop(); };
            f.manager.request(A);
            Object oldOwner = get(f.manager, "queueOwner");
            Async drain = f.start(() -> f.queue.run(0));
            old.awaitEntered();
            f.manager.request(B);
            long epoch = f.manager.epoch();
            f.manager.suspend();
            assertEquals(epoch, f.manager.epoch(), "suspend must preserve worldgen lineage");
            assertTrue(f.manager.resumeAfterSuspend()); // real resume; fixture creates no worldgen
            f.trackPools();
            // Replace only the unused real queue with a manual queue, before requests.
            ExecutorService unused = (ExecutorService) get(f.manager, "queueChunksService");
            unused.shutdownNow();
            ManualExecutor resumed = new ManualExecutor(f.manager);
            f.pools.add(resumed);
            synchronized (get(f.manager, "queueStateLock")) {
                set(f.manager, "queueChunksService", resumed);
            }
            f.manager.request(C);
            Object newOwner = get(f.manager, "queueOwner");
            assertNotSame(oldOwner, newOwner);
            assertFalse(f.manager.isQueueRunning());
            old.release();
            drain.finish();
            assertSame(newOwner, get(f.manager, "queueOwner"), "stale finally must not clear reservation");
            assertEquals(C, get(f.manager, "pendingTopLeft"));
            assertFalse(f.manager.isQueueRunning());
            resumed.run(0);
            assertEquals(List.of(A, C), f.manager.ranges, "old pending B must not be re-stamped");
            assertNotSame(f.manager.passes.get(0), f.manager.passes.get(1));
            assertEquals(epoch, f.manager.epoch());
            f.assertReleased();
        }
    }

    @Test
    void failedStorageSwapRequestsFullRebuildAndBlocksMixedGeneration() throws Exception {
        try (Fixture f = new Fixture()) {
            set(f.manager, "worldOptions", new WorldOptions(42L, true, false));
            set(f.manager, "dimensionType", identityToken(DimensionType.class));
            set(f.manager, "previewStorageCacheManager", new PreviewStorageCacheManager() {
                @Override public PreviewStorage loadPreviewStorage(long seed, int min, int max) {
                    throw new IllegalStateException("injected storage error");
                }
                @Override public void storePreviewStorage(long seed, PreviewStorage storage) { fail(); }
                @Override public Path cacheDir() { throw new AssertionError(); }
            });
            f.manager.request(A);
            assertFalse(f.manager.rebuildSamplerAndStorage(), "caller must fall back to cancel/start");
            f.manager.request(B);
            assertEquals(1, f.queue.jobs.size());
            assertTrue(f.queue.jobs.get(0).future.isCancelled());
            f.assertReleased();
        }
    }

    @Test
    void samePoolRebuildRejectsDuringSwapAndOnlyNewOwnerCanDrain() throws Exception {
        try (Fixture f = new Fixture()) {
            Gate old = f.gate();
            Gate loading = f.gate();
            f.manager.body = (pos, pass) -> { if (pos.equals(A)) old.stop(); };
            set(f.manager, "worldOptions", new WorldOptions(42L, true, false));
            set(f.manager, "dimensionType", identityToken(DimensionType.class));
            set(f.manager, "previewStorageCacheManager", new PreviewStorageCacheManager() {
                @Override public PreviewStorage loadPreviewStorage(long seed, int min, int max) {
                    assertFalse(Thread.holdsLock(uncheckedGet(f.manager, "queueStateLock")));
                    loading.stop();
                    return null; // queue preparation is replaced; no storage method is invoked
                }
                @Override public void storePreviewStorage(long seed, PreviewStorage storage) {
                    fail("not part of an in-place rebuild");
                }
                @Override public Path cacheDir() { throw new AssertionError("no disk access"); }
            });
            f.manager.request(A);
            Object oldOwner = get(f.manager, "queueOwner");
            Async drain = f.start(() -> f.queue.run(0));
            old.awaitEntered();
            f.manager.request(B);
            long epoch = f.manager.epoch();
            Async rebuild = f.start(() -> assertTrue(f.manager.rebuildSamplerAndStorage()));
            loading.awaitEntered();
            assertEquals(epoch + 1, f.manager.epoch());
            f.assertReleased();
            f.manager.request(C);
            assertNull(get(f.manager, "queueOwner"), "no acceptance during storage swap");
            loading.release();
            rebuild.finish();
            assertSame(f.queue, get(f.manager, "queueChunksService"));
            assertSame(f.workers, get(f.manager, "executorService"));
            f.manager.request(C);
            Object newOwner = get(f.manager, "queueOwner");
            assertNotSame(oldOwner, newOwner);
            old.release();
            drain.finish();
            assertSame(newOwner, get(f.manager, "queueOwner"), "pool identity alone is insufficient");
            assertEquals(C, get(f.manager, "pendingTopLeft"));
            f.queue.run(1);
            assertEquals(List.of(A, C), f.manager.ranges);
            assertEquals(epoch + 1, f.manager.epoch());
            f.assertReleased();
        }
    }

    @Test
    void reservationWaitingForFuturesLeavesQueueStateAvailableToPendingWriter() throws Exception {
        try (Fixture f = new Fixture()) {
            Gate admission = f.gate();
            f.workers.statusGate = admission;
            Async submitter;
            synchronized (get(f.manager, "futures")) {
                submitter = f.start(() -> f.manager.request(A));
                admission.awaitEntered(); // inside acceptance's isShutdown check
                admission.release();
                Async pending = f.start(() -> {
                    // Must acquire queueStateLock even though submitter cannot acquire futures.
                    synchronized (uncheckedGet(f.manager, "queueStateLock")) {
                        assertNotNull(uncheckedGet(f.manager, "queueOwner"));
                    }
                    f.manager.request(B);
                });
                pending.finish();
            }
            submitter.finish();
            assertEquals(1, f.queue.jobs.size());
            assertFalse(f.manager.isQueueRunning());
            f.queue.run(0);
            assertEquals(List.of(B), f.manager.ranges);
        }
    }

    @Test
    void reservationDoesNotHoldQueueStateWhileWaitingForFuturesOrThis() throws Exception {
        try (Fixture f = new Fixture()) {
            // submit and preparation also assert !holdsLock(queueStateLock/this).
            // A request must finish even while a different thread owns this.
            Async request;
            synchronized (f.manager) {
                request = f.start(() -> f.manager.request(A));
                request.finish();
            }
            assertEquals(1, f.queue.jobs.size());
            // With futures held, an already-reserved owner's pending update must
            // complete without trying to submit or acquire futures.
            Async pending;
            synchronized (get(f.manager, "futures")) {
                pending = f.start(() -> f.manager.request(B));
                pending.finish();
                synchronized (get(f.manager, "queueStateLock")) {
                    assertEquals(B, get(f.manager, "pendingTopLeft"));
                }
            }
            f.queue.run(0);
            assertEquals(List.of(B), f.manager.ranges);
        }
    }

    @FunctionalInterface
    interface Body {
        void run(BlockPos pos, WorkManager.QueuePass pass);
    }

    private static final class ProbeManager extends WorkManager {
        final List<BlockPos> ranges = new CopyOnWriteArrayList<>();
        final List<QueuePass> passes = new CopyOnWriteArrayList<>();
        final AtomicInteger externalRequests = new AtomicInteger();
        final AtomicReference<AssertionError> seamFailure = new AtomicReference<>();
        volatile Body body = (pos, pass) -> {};

        ProbeManager() {
            super(new RenderSettings(), WorldPreviewConfig.defaults());
            config().setNumThreads(1);
        }
        void request(BlockPos pos) { queueRange(pos, pos); }
        @Override public void queueRange(BlockPos min, BlockPos max) {
            externalRequests.incrementAndGet();
            super.queueRange(min, max);
        }
        @Override void queueRangeReal(BlockPos min, BlockPos max, QueuePass pass) {
            try {
                assertFalse(Thread.holdsLock(uncheckedGet(this, "queueStateLock")));
                assertFalse(Thread.holdsLock(this));
                assertEquals(min, max);
                ranges.add(min);
                passes.add(pass);
                body.run(min, pass);
            } catch (AssertionError error) {
                // Production catches Throwable; report test assertions out-of-band.
                seamFailure.compareAndSet(null, error);
                throw error;
            }
        }
        @Override public int yMin() { return 0; }
        @Override public int yMax() { return 0; }
    }

    private static final class Fixture implements AutoCloseable {
        final ProbeManager manager = new ProbeManager();
        final ManualExecutor workers = new ManualExecutor(manager);
        final ManualExecutor queue = new ManualExecutor(manager);
        final List<ExecutorService> pools = new ArrayList<>();
        final List<Gate> gates = new ArrayList<>();
        final List<Async> threads = new ArrayList<>();

        Fixture() throws Exception {
            set(manager, "sampleUtils", identityToken(SampleUtils.class));
            set(manager, "worldgenContext", identityToken(WorldgenContext.class));
            set(manager, "executorService", workers);
            set(manager, "queueChunksService", queue);
            pools.add(workers);
            pools.add(queue);
        }
        Gate gate() { Gate gate = new Gate(); gates.add(gate); return gate; }
        Async start(Runnable action) { Async thread = new Async(action); threads.add(thread); return thread; }
        void trackPools() throws Exception {
            pools.add((ExecutorService) get(manager, "executorService"));
            pools.add((ExecutorService) get(manager, "queueChunksService"));
        }
        void assertReleased() throws Exception {
            assertNull(get(manager, "queueOwner"));
            assertNull(get(manager, "pendingTopLeft"));
            assertNull(get(manager, "pendingBottomRight"));
            assertFalse(manager.isQueueRunning());
        }
        @Override public void close() throws Exception {
            for (Gate gate : gates) gate.release();
            try {
                for (Async thread : threads) thread.finish();
            } finally {
                for (ExecutorService pool : pools) pool.shutdownNow();
                for (ExecutorService pool : pools) {
                    assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS), "fixture pool leaked");
                }
            }
            // Do not call cancel(): identity tokens deliberately have no worldgen resources.
            if (manager.seamFailure.get() != null) throw manager.seamFailure.get();
        }
    }

    private static final class Gate {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch released = new CountDownLatch(1);
        void stop() {
            entered.countDown();
            await(released, "gate release");
        }
        void awaitEntered() { await(entered, "gate entry"); }
        void release() { released.countDown(); }
    }

    private static final class Async {
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final Thread thread;
        Async(Runnable action) {
            thread = new Thread(() -> {
                try { action.run(); } catch (Throwable t) { failure.set(t); }
            }, "work-manager-drain-test");
            thread.setDaemon(true);
            thread.start();
        }
        void finish() {
            try { thread.join(5_000); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
            assertFalse(thread.isAlive(), "test thread did not terminate (possible lock inversion)");
            if (failure.get() != null) throw new AssertionError("test thread failed", failure.get());
        }
    }

    private record Job(Runnable raw, FutureTask<Void> future) {}

    /** Stores submissions; only test code runs them, in explicitly chosen order. */
    private static final class ManualExecutor extends AbstractExecutorService {
        final WorkManager manager;
        final List<Job> jobs = new CopyOnWriteArrayList<>();
        volatile boolean shutdown;
        volatile boolean rejectNext;
        volatile Gate shutdownGate;
        volatile Gate statusGate;
        int submitAttempts;
        ManualExecutor(WorkManager manager) { this.manager = manager; }
        @Override public Future<?> submit(Runnable task) {
            assertFalse(Thread.holdsLock(uncheckedGet(manager, "queueStateLock")));
            assertFalse(Thread.holdsLock(manager));
            submitAttempts++;
            if (shutdown || rejectNext) {
                rejectNext = false;
                throw new RejectedExecutionException("injected rejection");
            }
            FutureTask<Void> future = new FutureTask<>(task, null);
            jobs.add(new Job(task, future));
            return future;
        }
        void run(int index) {
            FutureTask<Void> future = jobs.get(index).future;
            future.run();
            // A running wrapper may be cancel(false)'d by a real lifecycle method.
            try {
                if (!future.isCancelled()) future.get(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
                throw new AssertionError(e);
            }
        }
        @Override public void execute(Runnable task) { throw new AssertionError("use submit"); }
        @Override public void shutdown() {
            shutdown = true;
            Gate gate = shutdownGate;
            if (gate != null) gate.stop();
        }
        @Override public List<Runnable> shutdownNow() {
            shutdown = true;
            for (Job job : jobs) job.future.cancel(false);
            return List.of();
        }
        @Override public boolean isShutdown() {
            Gate gate = statusGate;
            if (gate != null) {
                statusGate = null;
                gate.stop();
            }
            return shutdown;
        }
        @Override public boolean isTerminated() { return shutdown; }
        @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return shutdown; }
    }

    private static void await(CountDownLatch latch, String phase) {
        try { assertTrue(latch.await(5, TimeUnit.SECONDS), "timed out at " + phase); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
    }
    private static Object get(Object target, String name) throws Exception {
        Field field = WorkManager.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }
    private static Object uncheckedGet(Object target, String name) {
        try { return get(target, name); }
        catch (Exception e) { throw new AssertionError(e); }
    }
    private static void set(Object target, String name, Object value) throws Exception {
        Field field = WorkManager.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
    private static <T> T identityToken(Class<T> type) throws Exception {
        Class<?> unsafe = Class.forName("sun.misc.Unsafe");
        Field field = unsafe.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return type.cast(unsafe.getMethod("allocateInstance", Class.class).invoke(field.get(null), type));
    }
}
