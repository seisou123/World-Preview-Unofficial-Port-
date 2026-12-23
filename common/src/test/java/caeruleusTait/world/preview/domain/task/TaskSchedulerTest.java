package caeruleusTait.world.preview.domain.task;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class TaskSchedulerTest {

    @Test
    void submitCompletesAllUnits() throws Exception {
        try (TaskScheduler scheduler = new TaskScheduler(2)) {
            AtomicInteger completed = new AtomicInteger();
            TaskScheduler.TaskHandle handle = scheduler.submit(10, (unit, cancelled) -> {
                completed.incrementAndGet();
            });

            assertTrue(awaitTerminal(scheduler, handle, 3));
            assertEquals(10, completed.get());
            assertEquals(TaskState.COMPLETED, scheduler.stateOf(handle));
        }
    }

    @Test
    void pauseStopsNewWorkUnitsAndResumeCompletesAll() throws Exception {
        try (TaskScheduler scheduler = new TaskScheduler(2)) {
            List<Integer> started = new CopyOnWriteArrayList<>();
            CountDownLatch firstTwoStarted = new CountDownLatch(2);
            CountDownLatch releaseFirstTwo = new CountDownLatch(1);
            AtomicInteger completed = new AtomicInteger();

            TaskScheduler.TaskHandle task = scheduler.submit(5, (unit, cancelled) -> {
                started.add((int) unit);
                if (unit < 2) {
                    firstTwoStarted.countDown();
                    releaseFirstTwo.await();
                }
                completed.incrementAndGet();
            });

            assertTrue(firstTwoStarted.await(2, TimeUnit.SECONDS));
            scheduler.pause(task);
            releaseFirstTwo.countDown();
            Thread.sleep(100);
            assertEquals(2, started.size());

            scheduler.resume(task);
            assertTrue(awaitTerminal(scheduler, task, 3));
            started.sort(Integer::compareTo);
            assertEquals(List.of(0, 1, 2, 3, 4), started);
            assertEquals(5, completed.get());
        }
    }

    @Test
    void cancelReachesCancelledWithoutWaitingForUnboundedTask() throws Exception {
        try (TaskScheduler scheduler = new TaskScheduler(1)) {
            CountDownLatch started = new CountDownLatch(1);
            TaskScheduler.TaskHandle task = scheduler.submit(1, (unit, cancelled) -> {
                started.countDown();
                while (!cancelled.getAsBoolean()) {
                    Thread.onSpinWait();
                }
            });

            assertTrue(started.await(2, TimeUnit.SECONDS));
            scheduler.cancel(task);
            assertTrue(awaitTerminal(scheduler, task, 3));
            assertEquals(TaskState.CANCELLED, scheduler.stateOf(task));
        }
    }

    @Test
    void zeroTotalUnitsCompletesImmediately() {
        try (TaskScheduler scheduler = new TaskScheduler(2)) {
            TaskScheduler.TaskHandle handle = scheduler.submit(0, (unit, cancelled) -> {});
            assertEquals(TaskState.COMPLETED, scheduler.stateOf(handle));
        }
    }

    @Test
    void negativeTotalUnitsThrows() {
        try (TaskScheduler scheduler = new TaskScheduler(1)) {
            assertThrows(IllegalArgumentException.class,
                    () -> scheduler.submit(-1, (unit, cancelled) -> {}));
        }
    }

    @Test
    void taskProgressReportsCompletedAndTotal() throws Exception {
        try (TaskScheduler scheduler = new TaskScheduler(1)) {
            TaskScheduler.TaskHandle handle = scheduler.submit(5, (unit, cancelled) -> {});
            assertTrue(awaitTerminal(scheduler, handle, 3));
            TaskProgress progress = scheduler.snapshot(handle);
            assertEquals(5, progress.totalUnits());
            assertEquals(5, progress.completedUnits());
            assertEquals(0, progress.pendingUnits());
        }
    }

    @Test
    void taskGroupCancelsAllTasks() {
        TaskGroup group = new TaskGroup();

        // Test TaskGroup with mock tasks
        MockTask t1 = new MockTask();
        MockTask t2 = new MockTask();
        MockTask t3 = new MockTask();
        group.add(t1);
        group.add(t2);
        group.add(t3);
        group.cancelAll();
        assertTrue(t1.isCancelled());
        assertTrue(t2.isCancelled());
        assertTrue(t3.isCancelled());
    }

    @Test
    void finalCompletionWhilePausedCannotBeRevertedByAWakingWorker() throws Exception {
        try (TaskScheduler scheduler = new TaskScheduler(2)) {
            CountDownLatch entered = new CountDownLatch(2);
            CountDownLatch releaseFirst = new CountDownLatch(1);
            CountDownLatch releaseLast = new CountDownLatch(1);
            AtomicReference<Thread> firstWorker = new AtomicReference<>();
            TaskScheduler.TaskHandle task = scheduler.submit(2, (unit, cancelled) -> {
                if (unit == 0) firstWorker.set(Thread.currentThread());
                entered.countDown();
                (unit == 0 ? releaseFirst : releaseLast).await();
            });
            try {
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                scheduler.pause(task);
                releaseFirst.countDown();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (scheduler.snapshot(task).completedUnits() != 1
                        && System.nanoTime() < deadline) Thread.onSpinWait();
                assertEquals(1, scheduler.snapshot(task).completedUnits());
                while (firstWorker.get().getState() != Thread.State.WAITING
                        && System.nanoTime() < deadline) Thread.onSpinWait();
                assertEquals(Thread.State.WAITING, firstWorker.get().getState());
                releaseLast.countDown();
                assertTrue(scheduler.awaitTerminal(task, 2, TimeUnit.SECONDS));
                // Drain both runnables. A stale PAUSED write would strand the first.
                CountDownLatch nextEntered = new CountDownLatch(2);
                CountDownLatch nextRelease = new CountDownLatch(1);
                TaskScheduler.TaskHandle next = scheduler.submit(2, (unit, cancelled) -> {
                    nextEntered.countDown();
                    nextRelease.await();
                });
                try {
                    assertTrue(nextEntered.await(2, TimeUnit.SECONDS));
                } finally {
                    nextRelease.countDown();
                }
                assertTrue(scheduler.awaitTerminal(next, 2, TimeUnit.SECONDS));
                assertEquals(TaskState.COMPLETED, scheduler.stateOf(task));
                assertEquals(2, scheduler.snapshot(task).completedUnits());
            } finally {
                releaseFirst.countDown();
                releaseLast.countDown();
            }
        }
    }

    @Test
    void asynchronousCloseCompletesOnlyAfterTheWorkerReturns() throws Exception {
        TaskScheduler scheduler = new TaskScheduler(1);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        scheduler.submit(1, (unit, cancelled) -> {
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
            if (interrupted) Thread.currentThread().interrupt();
        });
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            var drained = scheduler.closeAsync();
            assertFalse(drained.isDone());
            var anotherObserver = scheduler.closeAsync();
            drained.complete(null); // An observer cannot forge the scheduler's completion.
            assertFalse(anotherObserver.isDone());
            release.countDown();
            anotherObserver.get(2, TimeUnit.SECONDS);
            assertTrue(anotherObserver.isDone());
        } finally {
            release.countDown();
            scheduler.close();
        }
    }

    @Test
    void failureWakesWaitersAndKeepsItsError() throws Exception {
        try (TaskScheduler scheduler = new TaskScheduler(2)) {
            CountDownLatch entered = new CountDownLatch(2);
            CountDownLatch fail = new CountDownLatch(1);
            TaskScheduler.TaskHandle task = scheduler.submit(2, (unit, cancelled) -> {
                entered.countDown();
                fail.await();
                if (unit == 0) throw new IllegalStateException("expected failure");
            });
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            ExecutorService waiter = Executors.newSingleThreadExecutor();
            try {
                Future<Boolean> terminal = waiter.submit(() -> scheduler.awaitTerminal(task, 2, TimeUnit.SECONDS));
                fail.countDown();
                assertTrue(terminal.get(2, TimeUnit.SECONDS));
                assertEquals(TaskState.FAILED, scheduler.stateOf(task));
                assertEquals("expected failure", scheduler.errorOf(task));
                scheduler.resume(task);
                scheduler.pause(task);
                scheduler.cancel(task);
                assertEquals(TaskState.FAILED, scheduler.stateOf(task));
            } finally {
                waiter.shutdownNow();
            }
        }
    }

    @Test
    void timedWaitDoesNotTreatAStillRunningTaskAsTerminal() throws Exception {
        try (TaskScheduler scheduler = new TaskScheduler(1)) {
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            TaskScheduler.TaskHandle task = scheduler.submit(1, (unit, cancelled) -> {
                entered.countDown();
                release.await();
            });
            try {
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                assertFalse(scheduler.awaitTerminal(task, 0, TimeUnit.NANOSECONDS));
                assertFalse(scheduler.awaitTerminal(task, 1, TimeUnit.MILLISECONDS));
                scheduler.cancel(task);
                assertTrue(scheduler.awaitTerminal(task, 0, TimeUnit.NANOSECONDS));
                assertEquals(TaskState.CANCELLED, scheduler.stateOf(task));
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void concurrentSubmitAndCloseNeverLeaveAnAcceptedTaskQueued() throws Exception {
        ExecutorService actors = Executors.newFixedThreadPool(2);
        try {
            for (int repeat = 0; repeat < 100; repeat++) {
                TaskScheduler scheduler = new TaskScheduler(2);
                CyclicBarrier start = new CyclicBarrier(2);
                AtomicReference<TaskScheduler.TaskHandle> handle = new AtomicReference<>();
                Future<?> submitting = actors.submit(() -> {
                    start.await();
                    try {
                        handle.set(scheduler.submit(1, (unit, cancelled) -> {}));
                    } catch (IllegalStateException expected) {
                        assertEquals("scheduler is closed", expected.getMessage());
                    }
                    return null;
                });
                Future<?> closing = actors.submit(() -> {
                    start.await();
                    scheduler.close();
                    return null;
                });
                try {
                    submitting.get(2, TimeUnit.SECONDS);
                    closing.get(2, TimeUnit.SECONDS);
                    if (handle.get() != null) assertTrue(scheduler.stateOf(handle.get()).isTerminal());
                    assertThrows(IllegalStateException.class, () -> scheduler.submit(0, (unit, cancelled) -> {}));
                } finally {
                    scheduler.close();
                }
            }
        } finally {
            actors.shutdownNow();
        }
    }

    @Test
    void completedAndZeroLengthTasksReleaseWorkButKeepHistoricalMetadata() throws Exception {
        try (TaskScheduler scheduler = new TaskScheduler(1)) {
            TaskScheduler.TaskHandle zero = scheduler.submit(0, (unit, cancelled) -> fail("zero task ran"));
            assertNull(retainedWork(scheduler, zero));
            TaskScheduler.TaskHandle completed = scheduler.submit(3, (unit, cancelled) -> {});
            assertTrue(scheduler.awaitTerminal(completed, 2, TimeUnit.SECONDS));
            scheduler.closeAsync().get(2, TimeUnit.SECONDS);
            assertNull(retainedWork(scheduler, completed));
            assertEquals(TaskState.COMPLETED, scheduler.stateOf(zero));
            assertEquals(TaskState.COMPLETED, scheduler.stateOf(completed));
            assertEquals(3, scheduler.snapshot(completed).completedUnits());
            assertEquals(3, scheduler.snapshot(completed).totalUnits());
            assertNull(scheduler.errorOf(completed));
            assertTrue(scheduler.awaitTerminal(completed, 0, TimeUnit.NANOSECONDS));
        }
    }

    @Test
    void queuedCancellationReleasesWorkBeforeTheExecutorCanStartIt() throws Exception {
        try (TaskScheduler scheduler = new TaskScheduler(1)) {
            CountDownLatch occupied = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            scheduler.submit(1, (unit, cancelled) -> {
                occupied.countDown();
                release.await();
            });
            try {
                assertTrue(occupied.await(2, TimeUnit.SECONDS));
                AtomicInteger calls = new AtomicInteger();
                TaskScheduler.TaskHandle queued = scheduler.submit(1, (unit, cancelled) -> calls.incrementAndGet());
                assertNotNull(retainedWork(scheduler, queued));
                scheduler.cancel(queued);
                assertNull(retainedWork(scheduler, queued));
                assertEquals(TaskState.CANCELLED, scheduler.stateOf(queued));
                release.countDown();
                TaskScheduler.TaskHandle sentinel = scheduler.submit(1, (unit, cancelled) -> {});
                assertTrue(scheduler.awaitTerminal(sentinel, 2, TimeUnit.SECONDS));
                assertEquals(0, calls.get(), "late queued runnable must stop at the terminal registration gate");
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void cancelledActiveWorkIsRetainedUntilItsIgnoringInterruptWorkerActuallyReturns() throws Exception {
        TaskScheduler scheduler = new TaskScheduler(1);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        TaskScheduler.WorkUnit work = (unit, cancelled) -> {
            entered.countDown();
            awaitIgnoringInterrupt(release);
        };
        TaskScheduler.TaskHandle task = scheduler.submit(1, work);
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            scheduler.cancel(task);
            assertTrue(scheduler.awaitTerminal(task, 0, TimeUnit.NANOSECONDS));
            assertSame(work, retainedWork(scheduler, task));
            var drained = scheduler.closeAsync();
            assertFalse(drained.isDone());
            assertSame(work, retainedWork(scheduler, task));
            release.countDown();
            drained.get(2, TimeUnit.SECONDS);
            assertNull(retainedWork(scheduler, task));
            assertEquals(TaskState.CANCELLED, scheduler.stateOf(task));
            assertEquals(0, scheduler.snapshot(task).completedUnits());
        } finally {
            release.countDown();
            scheduler.close();
        }
    }

    @Test
    void failedWorkRemainsUntilTheLastRegisteredCompanionLeaves() throws Exception {
        TaskScheduler scheduler = new TaskScheduler(2);
        CountDownLatch entered = new CountDownLatch(2);
        CountDownLatch fail = new CountDownLatch(1);
        CountDownLatch releaseCompanion = new CountDownLatch(1);
        TaskScheduler.WorkUnit work = (unit, cancelled) -> {
            entered.countDown();
            if (unit == 0) {
                fail.await();
                throw new IllegalStateException("retained failure");
            }
            awaitIgnoringInterrupt(releaseCompanion);
        };
        TaskScheduler.TaskHandle task = scheduler.submit(2, work);
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            fail.countDown();
            assertTrue(scheduler.awaitTerminal(task, 2, TimeUnit.SECONDS));
            assertEquals(TaskState.FAILED, scheduler.stateOf(task));
            TaskScheduler.TaskHandle sentinel = scheduler.submit(1, (unit, cancelled) -> {});
            assertTrue(scheduler.awaitTerminal(sentinel, 2, TimeUnit.SECONDS),
                    "the failed worker must leave its runnable while its companion stays blocked");
            assertSame(work, retainedWork(scheduler, task));
            var drained = scheduler.closeAsync();
            assertFalse(drained.isDone());
            releaseCompanion.countDown();
            drained.get(2, TimeUnit.SECONDS);
            assertNull(retainedWork(scheduler, task));
            assertEquals("retained failure", scheduler.errorOf(task));
        } finally {
            fail.countDown();
            releaseCompanion.countDown();
            scheduler.close();
        }
    }

    @Test
    void rejectedSubmissionReleasesItsUnstartedWorkAndKeepsFailureMetadata() throws Exception {
        try (TaskScheduler scheduler = new TaskScheduler(1)) {
            var executorField = TaskScheduler.class.getDeclaredField("executor");
            executorField.setAccessible(true);
            ((ExecutorService) executorField.get(scheduler)).shutdown();
            assertThrows(java.util.concurrent.RejectedExecutionException.class,
                    () -> scheduler.submit(1, (unit, cancelled) -> fail("rejected task ran")));
            var tasksField = TaskScheduler.class.getDeclaredField("tasks");
            tasksField.setAccessible(true);
            var tasks = (java.util.Map<?, ?>) tasksField.get(scheduler);
            assertEquals(1, tasks.size());
            TaskScheduler.TaskHandle handle = (TaskScheduler.TaskHandle) tasks.keySet().iterator().next();
            assertEquals(TaskState.FAILED, scheduler.stateOf(handle));
            assertNotNull(scheduler.errorOf(handle));
            assertNull(retainedWork(scheduler, handle));
        }
    }

    private static Object retainedWork(TaskScheduler scheduler, TaskScheduler.TaskHandle handle) throws Exception {
        var tasksField = TaskScheduler.class.getDeclaredField("tasks");
        tasksField.setAccessible(true);
        Object task;
        var tasks = (java.util.Map<?, ?>) tasksField.get(scheduler);
        synchronized (tasks) {
            task = tasks.get(handle);
        }
        synchronized (task) {
            var field = task.getClass().getDeclaredField("workUnit");
            field.setAccessible(true);
            return field.get(task);
        }
    }

    private static void awaitIgnoringInterrupt(CountDownLatch release) {
        boolean interrupted = false;
        while (true) {
            try {
                release.await();
                break;
            } catch (InterruptedException ignored) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    private static boolean awaitTerminal(TaskScheduler scheduler,
                                          TaskScheduler.TaskHandle handle,
                                          int timeoutSeconds) throws InterruptedException {
        return scheduler.awaitTerminal(handle, timeoutSeconds, TimeUnit.SECONDS);
    }

    // Simple mock task for testing TaskGroup
    private static class MockTask implements Task {
        private final TaskId id = TaskId.generate();
        private volatile boolean cancelled;
        private volatile boolean paused;

        @Override public TaskId id() { return id; }
        @Override public TaskState state() { return cancelled ? TaskState.CANCELLED : TaskState.QUEUED; }
        @Override public TaskProgress progress() { return TaskProgress.notStarted(1); }
        @Override public java.util.Optional<TaskResult<?>> result() { return java.util.Optional.empty(); }
        @Override public void cancel() { cancelled = true; }
        @Override public boolean isCancelled() { return cancelled; }
        @Override public void pause() { paused = true; }
        @Override public void resume() { paused = false; }
        @Override public boolean isPaused() { return paused; }
    }
}
