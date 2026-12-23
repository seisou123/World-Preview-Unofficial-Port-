package caeruleusTait.world.preview.backend;

import caeruleusTait.world.preview.RenderSettings;
import caeruleusTait.world.preview.WorldPreview;
import caeruleusTait.world.preview.WorldPreviewConfig;
import caeruleusTait.world.preview.backend.storage.PreviewStorage;
import caeruleusTait.world.preview.backend.worker.BlockResultBuffer;
import caeruleusTait.world.preview.backend.worker.WorkBatch;
import caeruleusTait.world.preview.backend.worker.WorkResult;
import caeruleusTait.world.preview.backend.worker.WorkUnit;
import caeruleusTait.world.preview.testing.MinecraftBootstrapExtension;
import caeruleusTait.world.preview.testing.TestBootstrap;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A/B with the same test class against either frozen main. Set TEST JVM properties
 * {@code worldpreview.completedTrackingBench=true} and
 * {@code worldpreview.completedTrackingBench.variant=baseline|cleanup}. The variant only
 * selects assertions/report labels, never the fixture or the timed code.
 *
 * Synthetic tracking-only: production queueForLevel submits to the production worker
 * pool, with one deterministic synthetic WorkUnit per real WorkBatch. Real process(),
 * storage writes and submitted Future.get() establish drain before the first isIdle().
 * No viewport wrapper, vanilla sampling, first-paint, renderer, GC or heap-byte measurement.
 * Counts are entries reachable via the manager's tracking lists, not necessarily objects
 * eligible for collection. All fixture setup, joins, snapshots and assertions are off-clock.
 */
@Isolated("Installs and restores the headless WorldPreview singleton")
class WorkManagerCompletedTrackingBenchTest {
    private static final String PREFIX = "worldpreview.completedTrackingBench";
    private static final int Y = 64;
    private static final int TIMEOUT = 15;
    private static final int WARMUPS = 12;
    private static final int REPEATS = 20;
    private static final int POLLS = 50_000;

    @Test
    void benchmarkColdDrainAndSteadyIsIdle() throws Exception {
        assumeTrue(Boolean.getBoolean(PREFIX), "opt in with -D" + PREFIX + "=true in the test JVM");
        String variant = System.getProperty(PREFIX + ".variant", "");
        assertTrue(variant.equals("baseline") || variant.equals("cleanup"),
                "set -D" + PREFIX + ".variant=baseline|cleanup for the frozen main under test");
        boolean cleanup = variant.equals("cleanup");
        Field instance = field(WorldPreview.class, "INSTANCE");
        WorldPreview previous = WorldPreview.get();
        try {
            new MinecraftBootstrapExtension().beforeAll(null);
            TestBootstrap.installWorldPreview(false);
            for (int submitted : new int[]{0, 32, 256}) measure(variant, cleanup, submitted);
            checkBranches(variant, cleanup);
        } finally {
            instance.set(null, previous);
        }
    }

    private static void measure(String variant, boolean cleanup, int submitted) throws Exception {
        long[] first = new long[REPEATS];
        long[] steady = new long[REPEATS];
        for (int run = -WARMUPS; run < REPEATS; run++) {
            try (Fixture f = new Fixture()) {
                f.submit(0, submitted, null);
                f.joinFutures(); // Do not poll isIdle() to establish drain: that would consume first cleanup.
                f.verifyPublished(submitted);
                assertNull(f.owner.get(f.manager));
                assertFalse(f.manager.isQueueRunning());
                Counts before = f.counts();
                assertEquals(new Counts(submitted, submitted, submitted, submitted, submitted, 0, cleanup ? 0 : submitted), before);

                long start = System.nanoTime();
                boolean idle = f.manager.isIdle();
                long firstNs = System.nanoTime() - start;
                assertTrue(idle);
                Counts afterFirst = f.counts();
                assertEquals(cleanup ? Counts.EMPTY : before, afterFirst);

                int idlePolls = 0;
                start = System.nanoTime();
                for (int poll = 0; poll < POLLS; poll++) {
                    if (f.manager.isIdle()) idlePolls++;
                }
                long steadyNs = System.nanoTime() - start;
                assertEquals(POLLS, idlePolls);
                Counts afterSteady = f.counts();
                assertEquals(afterFirst, afterSteady);
                if (run >= 0) {
                    first[run] = firstNs;
                    steady[run] = steadyNs;
                }
                if (run == REPEATS - 1) {
                    String path = submitted == 0 ? "empty-control" : cleanup ? "prune-terminal-and-finished" : "scan-terminal-no-prune";
                    report(variant, submitted, "before_first", path, before);
                    report(variant, submitted, "after_first", path, afterFirst);
                    report(variant, submitted, "after_steady", cleanup ? "empty-lists" : path, afterSteady);
                }
            }
        }
        Arrays.sort(first);
        Arrays.sort(steady);
        System.out.printf(Locale.ROOT, "[WP-COMPLETED-TRACKING] scope=synthetic-tracking-only variant=%s submitted=%d "
                        + "warmups=%d repeats=%d first_calls_per_fresh_fixture=1 first_min_ns=%d first_median_ns=%d "
                        + "steady_polls_per_same_fixture=%d steady_min_ns_per_poll=%.2f steady_median_ns_per_poll=%.2f%n",
                variant, submitted, WARMUPS, REPEATS, first[0], first[REPEATS / 2], POLLS,
                (double) steady[0] / POLLS, (double) steady[REPEATS / 2] / POLLS);
    }

    /** Off-clock controls. The owner is an isolated reservation seam, not actual viewport acceptance. */
    private static void checkBranches(String variant, boolean cleanup) throws Exception {
        try (Fixture f = new Fixture()) {
            f.submit(0, 1, null);
            f.joinFutures();
            f.verifyPublished(1);
            Counts drained = f.counts();
            assertEquals(new Counts(1, 1, 1, 1, 1, 0, cleanup ? 0 : 1), drained);
            // A reserved, not-started queue wins even when the worker Future is terminal.
            var reserved = f.manager.new QueuePass();
            f.owner.set(f.manager, reserved);
            try {
                assertFalse(f.manager.isQueueRunning());
                assertFalse(f.manager.isIdle());
                assertSame(reserved, f.owner.get(f.manager));
                assertEquals(drained, f.counts(), "owner short-circuit must not prune");
                report(variant, 1, "control_owner", "reserved-before-wrapper-no-prune", drained);
            } finally {
                f.owner.set(f.manager, null);
            }

            Gate gate = new Gate();
            try {
                f.submit(1, 1, gate);
                assertTrue(gate.entered.await(TIMEOUT, TimeUnit.SECONDS));
                WorkBatch active = last(f.batchSnapshot());
                Future<?> future = last(f.futureSnapshot());
                assertFalse(active.isFinished());
                assertFalse(future.isDone());
                assertFalse(f.manager.isIdle());
                Counts busy = f.counts();
                assertEquals(cleanup ? new Counts(1, 0, 1, 1, 0, 0, 1)
                        : new Counts(2, 1, 2, 2, 1, 0, 2), busy);
                assertSame(active, last(f.batchSnapshot()));
                assertSame(future, last(f.futureSnapshot()));
                report(variant, 2, "control_active", cleanup ? "prune-done-keep-active" : "unfinished-future-no-prune", busy);

                active.cancel();
                assertTrue(future.cancel(false));
                assertTrue(future.isCancelled());
                assertFalse(active.isFinished(), "Future.cancel(false) did not join the gated process");
                assertTrue(f.manager.isIdle(), "a cancelled Future is terminal even while process() unwinds");
                Counts canceled = f.counts();
                assertEquals(cleanup ? new Counts(1, 0, 1, 0, 0, 0, 0)
                        : new Counts(2, 1, 2, 2, 2, 0, 1), canceled);
                assertSame(active, last(f.batchSnapshot()), "do not drop the still-running canceled batch");
                report(variant, 2, "control_cancelled", "terminal-future-unfinished-canceled-batch", canceled);

                gate.release.countDown();
                // get() cannot join a cancelled Future. Terminate the actual pool to join process().
                f.workers.shutdown();
                assertTrue(f.workers.awaitTermination(TIMEOUT, TimeUnit.SECONDS));
                assertTrue(active.isFinished());
                assertFalse(f.storage.isChunkSampled(4, Y / 4, 0, PreviewStorage.FLAG_BIOME));
                assertTrue(f.manager.isIdle());
                Counts exited = f.counts();
                assertEquals(cleanup ? Counts.EMPTY : new Counts(2, 2, 2, 2, 2, 0, 1), exited);
                report(variant, 2, "control_after_cancel_exit", cleanup ? "prune-finished-canceled-batch" : "retain-finished", exited);
            } finally {
                gate.release.countDown();
            }
        }
    }

    private static void report(String variant, int submitted, String phase, String path, Counts counts) {
        System.out.printf(Locale.ROOT, "[WP-COMPLETED-TRACKING] scope=synthetic-tracking-only variant=%s submitted=%d "
                        + "phase=%s path=%s batches=%d finished_batches=%d units=%d worker_futures=%d "
                        + "terminal_worker_futures=%d queue_futures=%d active_batches=%d%n", variant, submitted, phase, path,
                counts.batches, counts.finishedBatches, counts.units, counts.futures, counts.terminalFutures,
                counts.queueFutures, counts.activeBatches);
    }

    private record Counts(int batches, int finishedBatches, int units, int futures, int terminalFutures,
                          int queueFutures, int activeBatches) {
        static final Counts EMPTY = new Counts(0, 0, 0, 0, 0, 0, 0);
    }

    private static final class Gate {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        void park() {
            entered.countDown();
            try {
                assertTrue(release.await(TIMEOUT, TimeUnit.SECONDS), "gated process timed out");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("gated process interrupted", e);
            }
        }
    }

    private static final class Fixture implements AutoCloseable {
        final WorkManager manager;
        final PreviewStorage storage = new PreviewStorage(Y, Y);
        final ExecutorService workers;
        final Field owner = field(WorkManager.class, "queueOwner");
        final List<WorkBatch> batches;
        final List<Future<?>> futures;
        final List<Future<?>> queueFutures;

        Fixture() throws Exception {
            WorldPreviewConfig config = WorldPreviewConfig.defaults();
            config.setNumThreads(1);
            config.buildFullVertChunk = false;
            manager = new WorkManager(RenderSettings.defaults(), config);
            field(WorkManager.class, "previewStorage").set(manager, storage);
            batches = list("currentBatches");
            futures = list("futures");
            queueFutures = list("queueFutures");
            Field workerSlot = field(WorkManager.class, "executorService");
            var create = WorkManager.class.getDeclaredMethod("createWorkerExecutor");
            create.setAccessible(true);
            workers = (ExecutorService) create.invoke(manager);
            try {
                workerSlot.set(manager, workers);
            } catch (Exception | Error e) {
                workers.shutdownNow();
                throw e;
            }
        }

        @SuppressWarnings("unchecked")
        private <T> List<T> list(String name) throws Exception {
            return (List<T>) field(WorkManager.class, name).get(manager);
        }

        void submit(int first, int count, Gate gate) {
            List<ChunkPos> chunks = new ArrayList<>(count);
            for (int i = 0; i < count; i++) chunks.add(new ChunkPos(first + i, 0));
            assertEquals(count, manager.queueForLevel(manager.new QueuePass(), chunks, Y, 1, PreviewStorage.FLAG_BIOME,
                    (chunk, y) -> new WorkUnit(manager, null, chunk, null, y) {
                        @Override public long flags() { return PreviewStorage.FLAG_BIOME; }
                        @Override protected List<WorkResult> doWork() {
                            if (gate != null) gate.park();
                            if (isCanceled()) return List.of();
                            BlockResultBuffer samples = new BlockResultBuffer(16);
                            for (int dx = 0; dx < 4; dx++) {
                                for (int dz = 0; dz < 4; dz++) samples.add(chunk.x * 4 + dx, dz, (short) 7);
                            }
                            return List.of(new WorkResult(this, y / 4, primarySection, samples, List.of()));
                        }
                    }));
        }

        List<WorkBatch> batchSnapshot() {
            synchronized (batches) { return List.copyOf(batches); }
        }

        List<Future<?>> futureSnapshot() {
            synchronized (futures) { return List.copyOf(futures); }
        }

        void joinFutures() throws Exception {
            for (Future<?> future : futureSnapshot()) future.get(TIMEOUT, TimeUnit.SECONDS);
        }

        void verifyPublished(int count) {
            assertEquals(count, storage.writeCounter(), "one publication per synthetic batch");
            for (int cx = 0; cx < count; cx++) {
                assertTrue(storage.isChunkSampled(cx * 4, Y / 4, 0, PreviewStorage.FLAG_BIOME));
                for (int dx = 0; dx < 4; dx++) {
                    for (int dz = 0; dz < 4; dz++) {
                        assertEquals((short) 7, storage.getRawData4(cx * 4 + dx, Y / 4, dz, PreviewStorage.FLAG_BIOME));
                    }
                }
            }
            for (WorkBatch batch : batchSnapshot()) {
                assertTrue(batch.isFinished());
                assertFalse(batch.isCanceled());
                assertEquals(1, batch.workUnits.size());
                assertTrue(batch.workUnits.get(0).result().isPresent());
            }
        }

        Counts counts() {
            List<WorkBatch> bs = batchSnapshot();
            List<Future<?>> fs = futureSnapshot();
            int queue;
            synchronized (futures) { queue = queueFutures.size(); }
            int active = manager.activeBatchCount();
            assertEquals(active, manager.activeWorkUnitCount(), "one unit per retained active batch");
            return new Counts(bs.size(), (int) bs.stream().filter(WorkBatch::isFinished).count(),
                    bs.stream().mapToInt(b -> b.workUnits.size()).sum(), fs.size(),
                    (int) fs.stream().filter(Future::isDone).count(), queue, active);
        }

        @Override public void close() throws InterruptedException {
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(TIMEOUT, TimeUnit.SECONDS), "tracking fixture leaked its worker");
        }
    }

    private static <T> T last(List<T> values) {
        return values.get(values.size() - 1);
    }

    private static Field field(Class<?> type, String name) throws NoSuchFieldException {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }
}
