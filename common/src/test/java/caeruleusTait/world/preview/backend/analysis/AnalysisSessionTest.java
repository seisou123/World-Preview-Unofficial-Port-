package caeruleusTait.world.preview.backend.analysis;

import caeruleusTait.world.preview.backend.storage.PreviewStorage;
import caeruleusTait.world.preview.domain.session.Session;
import caeruleusTait.world.preview.domain.session.SessionHook;
import caeruleusTait.world.preview.domain.session.SessionState;
import caeruleusTait.world.preview.domain.task.TaskScheduler;
import caeruleusTait.world.preview.testing.TestBootstrap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AnalysisSessionTest {
    @BeforeEach
    void initializeWorldPreview() throws Exception {
        TestBootstrap.installWorldPreview();
    }

    @Test
    void partialSamplingProducesPendingSnapshot() throws Exception {
        try (TaskScheduler scheduler = new TaskScheduler(1)) {
            CountDownLatch firstRow = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            AnalysisSession session = newSession(scheduler, (x, z, y) -> {
                if (z == 0) firstRow.countDown();
                if (z == 1) release.await();
                return new AnalysisSession.Sample((short) 7, (short) 64);
            });

            session.start();
            assertTrue(firstRow.await(2, TimeUnit.SECONDS));
            assertTrue(session.result().coverage() < 1.0);
            assertEquals(AnalysisDataState.PENDING, session.result().state());
            // Spin-wait briefly: firstRow.countDown() fires inside the sampler callback,
            // but sampledPoints is incremented after the callback returns.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (session.progress().sampledPoints() == 0 && System.nanoTime() < deadline) {
                Thread.sleep(1);
            }
            assertTrue(session.progress().sampledPoints() > 0);
            release.countDown();
            awaitStatus(session, AnalysisStatus.COMPLETED);
            assertEquals(1.0, session.result().coverage());
            session.close();
        }
    }

    @Test
    void cancelPreservesCompletedSnapshot() throws Exception {
        try (TaskScheduler scheduler = new TaskScheduler(1)) {
            CountDownLatch firstRow = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            AnalysisSession session = newSession(scheduler, (x, z, y) -> {
                if (z == 1) {
                    firstRow.countDown(); // The first row has already been published.
                    release.await();
                }
                return new AnalysisSession.Sample((short) 3, (short) 70);
            });

            session.start();
            assertTrue(firstRow.await(2, TimeUnit.SECONDS));
            session.cancel();
            release.countDown();
            awaitStatus(session, AnalysisStatus.CANCELLED);
            assertTrue(session.result().presentSamples() > 0);
            assertTrue(session.result().coverage() < 1.0);
            session.close();
        }
    }

    @Test
    void nonDivisibleRegionIncludesMaximumCoordinates() throws Exception {
        try (TaskScheduler scheduler = new TaskScheduler(1)) {
            java.util.Set<String> sampled = java.util.concurrent.ConcurrentHashMap.newKeySet();
            AnalysisRequest request = new AnalysisRequest(
                    1L, "minecraft:overworld", Region.of(0, 0, 5, 5), 64, 3,
                    true, false, false);
            AnalysisSession session = new AnalysisSession(request, scheduler,
                    new PreviewStorage(0, 128), (x, z, y) -> {
                        sampled.add(x + "," + z);
                        return new AnalysisSession.Sample((short) 7, (short) 64);
                    });

            session.start();
            awaitStatus(session, AnalysisStatus.COMPLETED);

            assertEquals(9, sampled.size());
            assertEquals(1.0, session.result().coverage());
            assertTrue(sampled.contains("5,5"));
            assertTrue(sampled.contains("0,5"));
            assertTrue(sampled.contains("5,0"));
            session.close();
        }
    }

    @Test
    void profileReportsPendingWhenStorageHasNoSample() {
        try (TaskScheduler scheduler = new TaskScheduler(1)) {
            AnalysisSession session = newSession(scheduler, (x, z, y) ->
                    new AnalysisSession.Sample(Short.MIN_VALUE, Short.MIN_VALUE));
            ProfileResult result = session.profile(new ProfileRequest(0, 0, 2, 0, 64, 64, 1, false));
            assertEquals(AnalysisDataState.PENDING, result.state());
            assertTrue(result.points().stream().allMatch(point -> point.state() == AnalysisDataState.PENDING));
            session.close();
        }
    }

    @Test
    void pauseAndResumeCompletesRemainingRows() throws Exception {
        try (TaskScheduler scheduler = new TaskScheduler(1)) {
            CountDownLatch firstRow = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            AtomicBoolean paused = new AtomicBoolean();
            AnalysisSession session = newSession(scheduler, (x, z, y) -> {
                if (z == 0) firstRow.countDown();
                if (z == 1) release.await();
                return new AnalysisSession.Sample((short) 1, (short) 62);
            });

            session.start();
            assertTrue(firstRow.await(2, TimeUnit.SECONDS));
            session.pause();
            // Unblock the worker so it can finish z=1 and reach the pause check.
            release.countDown();
            paused.set(awaitStatus(session, AnalysisStatus.PAUSED));
            assertTrue(paused.get());
            assertTrue(session.result().coverage() < 1.0);
            session.resume();
            awaitStatus(session, AnalysisStatus.COMPLETED);
            assertEquals(1.0, session.result().coverage());
            session.close();
        }
    }

    @Test
    void pauseBeforeStartIsANoop() throws Exception {
        try (TaskScheduler scheduler = new TaskScheduler(1)) {
            CountDownLatch firstRow = new CountDownLatch(1);
            CountDownLatch pauseGate = new CountDownLatch(1);
            CountDownLatch resumeGate = new CountDownLatch(1);
            AnalysisSession session = newSession(scheduler, (x, z, y) -> {
                if (z == 0) firstRow.countDown();
                if (z == 1) pauseGate.await();
                if (z == 2) resumeGate.await();
                return new AnalysisSession.Sample((short) 7, (short) 64);
            });

            // Not started yet: pause/resume must be complete no-ops — no state
            // change at all, and the reported progress stays QUEUED.
            SessionState stateBefore = session.state();
            session.pause();
            assertEquals(stateBefore, session.state());
            assertEquals(AnalysisStatus.QUEUED, session.progress().status());
            session.resume();
            assertEquals(stateBefore, session.state());
            assertEquals(AnalysisStatus.QUEUED, session.progress().status());

            session.start();
            assertTrue(firstRow.await(2, TimeUnit.SECONDS));
            session.pause();
            assertEquals(AnalysisStatus.PAUSED, session.progress().status());
            // Unblock the worker so it can finish row z=1 and reach the pause check.
            pauseGate.countDown();
            session.resume();
            awaitStatus(session, AnalysisStatus.RUNNING);
            resumeGate.countDown();
            awaitStatus(session, AnalysisStatus.COMPLETED);
            session.close();
        }
    }

    @Test
    void restartedRunRejectsAResultStillReturningFromCancelledSampler() throws Exception {
        try (TaskScheduler scheduler = new TaskScheduler(2)) {
            CountDownLatch oldEntered = new CountDownLatch(1);
            CountDownLatch oldRelease = new CountDownLatch(1);
            AtomicInteger calls = new AtomicInteger();
            AnalysisRequest request = new AnalysisRequest(
                    1L, "minecraft:overworld", Region.of(0, 0, 0, 0), 64, 1,
                    true, false, false);
            AnalysisSession session = new AnalysisSession(request, scheduler,
                    new PreviewStorage(0, 128), (x, z, y) -> {
                        if (calls.getAndIncrement() == 0) {
                            oldEntered.countDown();
                            boolean interrupted = false;
                            while (true) {
                                try {
                                    oldRelease.await();
                                    break;
                                } catch (InterruptedException ignored) {
                                    interrupted = true; // Model worldgen without an internal cancellation checkpoint.
                                }
                            }
                            if (interrupted) Thread.currentThread().interrupt();
                            return new AnalysisSession.Sample((short) 3, (short) 70);
                        }
                        return new AnalysisSession.Sample((short) 7, (short) 64);
                    });
            try {
                session.start();
                assertTrue(oldEntered.await(2, TimeUnit.SECONDS));
                session.cancel();
                session.start();
                awaitStatus(session, AnalysisStatus.COMPLETED);
                oldRelease.countDown();
                awaitBothWorkers(scheduler);
                assertEquals(1, session.result().presentSamples());
                assertEquals(64.0, session.result().meanHeight().orElseThrow());
                assertEquals((short) 7, session.storage().getRawData4(0, 16, 0, PreviewStorage.FLAG_BIOME));
                assertEquals((short) 64, session.storage().getRawData4(0, 0, 0, PreviewStorage.FLAG_HEIGHT));
            } finally {
                oldRelease.countDown();
                session.close();
            }
        }
    }

    @Test
    void terminalSessionHooksAreNotReplayedByCancelPauseResumeOrClose() throws Exception {
        try (TaskScheduler scheduler = new TaskScheduler(1)) {
            AnalysisSession session = newSession(scheduler, (x, z, y) ->
                    new AnalysisSession.Sample((short) 7, (short) 64));
            AtomicInteger completed = new AtomicInteger();
            AtomicInteger cancelled = new AtomicInteger();
            session.addHook(new SessionHook() {
                @Override public void onComplete(Session ignored) { completed.incrementAndGet(); }
                @Override public void onCancel(Session ignored) { cancelled.incrementAndGet(); }
            });
            session.start();
            awaitStatus(session, AnalysisStatus.COMPLETED);
            session.cancel();
            session.pause();
            session.resume();
            session.progress();
            session.close();
            assertEquals(SessionState.COMPLETED, session.state());
            assertEquals(1, completed.get());
            assertEquals(0, cancelled.get());
        }
    }

    @Test
    void startHookCanCloseTheInstalledRunWithoutSubmittingAfterShutdown() throws Exception {
        try (TaskScheduler scheduler = new TaskScheduler(1)) {
            AnalysisSession session = newSession(scheduler, (x, z, y) ->
                    new AnalysisSession.Sample((short) 7, (short) 64));
            AtomicInteger closed = new AtomicInteger();
            session.addHook(new SessionHook() {
                @Override public void onStart(Session current) { current.close(); }
                @Override public void onClose(Session ignored) { closed.incrementAndGet(); }
            });
            session.start();
            assertTrue(session.isClosed());
            assertEquals(1, closed.get());
            org.junit.jupiter.api.Assertions.assertFalse(session.isRunning());
        }
    }

    @Test
    void closeDefersOwnedResourceUntilAnInterruptedSamplerActuallyReturns() throws Exception {
        try (TaskScheduler scheduler = new TaskScheduler(1)) {
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            CountDownLatch resourceClosed = new CountDownLatch(1);
            AtomicBoolean inSampler = new AtomicBoolean();
            AtomicBoolean closedWhileSampling = new AtomicBoolean();
            AnalysisRequest request = new AnalysisRequest(1L, "minecraft:overworld",
                    Region.of(0, 0, 0, 0), 64, 1, true, false, false);
            AnalysisSession session = new AnalysisSession(request, scheduler, new PreviewStorage(0, 128),
                    (x, z, y) -> {
                        inSampler.set(true);
                        entered.countDown();
                        boolean interrupted = false;
                        while (true) {
                            try {
                                release.await();
                                break;
                            } catch (InterruptedException ignored) {
                                interrupted = true;
                            }
                        }
                        inSampler.set(false);
                        if (interrupted) Thread.currentThread().interrupt();
                        return new AnalysisSession.Sample((short) 7, (short) 64);
                    }, () -> {
                        closedWhileSampling.set(inSampler.get());
                        resourceClosed.countDown();
                    });
            try {
                session.start();
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                Thread closer = new Thread(() -> {
                    Thread.currentThread().interrupt();
                    session.close();
                });
                closer.start();
                closer.join(2000);
                org.junit.jupiter.api.Assertions.assertFalse(closer.isAlive(), "close must not block the UI");
                assertEquals(1, resourceClosed.getCount());
                assertEquals(0, session.result().presentSamples());
                release.countDown();
                assertTrue(resourceClosed.await(2, TimeUnit.SECONDS));
                org.junit.jupiter.api.Assertions.assertFalse(closedWhileSampling.get());
                assertEquals(0, session.result().presentSamples(), "closed run cannot publish its late result");
            } finally {
                release.countDown();
                session.close();
            }
        }
    }

    @Test
    void closingAnUnstartedSessionDoesNotRunBlockingResourceCleanupOnTheCaller() throws Exception {
        try (TaskScheduler scheduler = new TaskScheduler(1)) {
            CountDownLatch cleanupEntered = new CountDownLatch(1);
            CountDownLatch cleanupRelease = new CountDownLatch(1);
            CountDownLatch cleanupFinished = new CountDownLatch(1);
            AtomicInteger closes = new AtomicInteger();
            AnalysisRequest request = new AnalysisRequest(1L, "minecraft:overworld",
                    Region.of(0, 0, 0, 0), 64, 1, true, false, false);
            AnalysisSession session = new AnalysisSession(request, scheduler, new PreviewStorage(0, 128),
                    (x, z, y) -> new AnalysisSession.Sample((short) 7, (short) 64), () -> {
                        closes.incrementAndGet();
                        cleanupEntered.countDown();
                        cleanupRelease.await();
                        cleanupFinished.countDown();
                    });
            Thread caller = new Thread(session::close);
            try {
                caller.start();
                assertTrue(cleanupEntered.await(2, TimeUnit.SECONDS));
                caller.join(2000);
                org.junit.jupiter.api.Assertions.assertFalse(caller.isAlive());
                session.close();
                assertEquals(1, closes.get());
            } finally {
                cleanupRelease.countDown();
                caller.join(2000);
                session.close();
            }
            assertTrue(cleanupFinished.await(2, TimeUnit.SECONDS));
        }
    }

    private static void awaitBothWorkers(TaskScheduler scheduler) throws Exception {
        CountDownLatch entered = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        TaskScheduler.TaskHandle barrier = scheduler.submit(2, (unit, cancelled) -> {
            entered.countDown();
            release.await();
        });
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS), "both previous workers must have returned");
        } finally {
            release.countDown();
        }
        assertTrue(scheduler.awaitTerminal(barrier, 2, TimeUnit.SECONDS));
    }

    private static AnalysisSession newSession(TaskScheduler scheduler,
                                               AnalysisSession.Sampler sampler) {
        AnalysisRequest request = new AnalysisRequest(
                1L, "minecraft:overworld", Region.of(0, 0, 3, 3), 64, 1,
                true, false, false);
        return new AnalysisSession(request, scheduler, new PreviewStorage(0, 128), sampler);
    }

    private static boolean awaitStatus(AnalysisSession session, AnalysisStatus expected) throws InterruptedException {
        long deadline = System.nanoTime() + java.time.Duration.ofSeconds(2).toNanos();
        while (System.nanoTime() < deadline && session.progress().status() != expected) {
            Thread.sleep(5);
        }
        assertEquals(expected, session.progress().status());
        return true;
    }
}
