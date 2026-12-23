package caeruleusTait.world.preview.domain.task;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/**
 * Task scheduler: submits, cancels, pauses, resumes and waits for tasks.
 *
 * <p>Internally maintains an {@link ExecutorService} and replaces the
 * previous production-only {@code AnalysisScheduler} implementation.
 */
public final class TaskScheduler implements AutoCloseable {
    private static final long SHUTDOWN_TIMEOUT_SECONDS = 10;

    /**
     * Functional interface for a unit of work that receives a unit index
     * and a cancellation check.
     */
    @FunctionalInterface
    public interface WorkUnit {
        void run(long unit, BooleanSupplier cancelled) throws Exception;
    }

    /** Handle to a submitted task. */
    public record TaskHandle(TaskId id) {
        public TaskHandle {
            Objects.requireNonNull(id, "id");
        }

        public UUID uuid() {
            return id.uuid();
        }
    }

    // ---- Internal task state ----

    private static final class InternalTask {
        final TaskHandle handle;
        final long totalUnits;
        WorkUnit workUnit;
        final AtomicBoolean cancelled = new AtomicBoolean();
        final AtomicBoolean paused = new AtomicBoolean();
        final java.util.concurrent.atomic.AtomicLong nextUnit = new java.util.concurrent.atomic.AtomicLong();
        final java.util.concurrent.atomic.AtomicLong completedUnits = new java.util.concurrent.atomic.AtomicLong();
        final java.util.concurrent.atomic.AtomicLong sampledPoints = new java.util.concurrent.atomic.AtomicLong();
        final AtomicReference<TaskState> state = new AtomicReference<>(TaskState.QUEUED);
        final java.util.Set<Thread> workerThreads = ConcurrentHashMap.newKeySet();
        volatile String stage = "queued";
        volatile String error;

        InternalTask(long totalUnits, WorkUnit workUnit) {
            this.handle = new TaskHandle(TaskId.generate());
            this.totalUnits = totalUnits;
            this.workUnit = workUnit;
        }
    }

    private final ExecutorService executor;
    private final CompletableFuture<Void> drained = new CompletableFuture<>();
    private final int parallelism;
    private final Map<TaskHandle, InternalTask> tasks = new HashMap<>();
    private volatile boolean closed;

    public TaskScheduler(int parallelism) {
        if (parallelism < 1) {
            throw new IllegalArgumentException("parallelism must be at least 1");
        }
        this.parallelism = parallelism;
        this.executor = new ThreadPoolExecutor(parallelism, parallelism, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(), runnable -> {
                    Thread thread = new Thread(runnable, "task-scheduler-worker");
                    thread.setDaemon(true);
                    return thread;
                }) {
            @Override
            protected void terminated() {
                drained.complete(null);
            }
        };
    }

    public TaskHandle submit(long totalUnits, WorkUnit workUnit) {
        if (totalUnits < 0) {
            throw new IllegalArgumentException("totalUnits must not be negative");
        }
        Objects.requireNonNull(workUnit, "workUnit");
        InternalTask task = new InternalTask(totalUnits, workUnit);
        // Serialize acceptance with close: no task can appear after its shutdown snapshot.
        synchronized (tasks) {
            ensureOpen();
            tasks.put(task.handle, task);
            if (totalUnits == 0) {
                synchronized (task) {
                    task.state.set(TaskState.COMPLETED);
                    task.stage = "complete";
                    releaseWorkIfDrained(task);
                }
            } else {
                try {
                    for (int i = 0; i < Math.min((long) parallelism, totalUnits); i++) {
                        executor.execute(() -> runWorker(task));
                    }
                } catch (RuntimeException error) {
                    synchronized (task) {
                        task.cancelled.set(true);
                        task.state.set(TaskState.FAILED);
                        task.error = error.toString();
                        task.notifyAll();
                        task.workerThreads.forEach(Thread::interrupt);
                        releaseWorkIfDrained(task);
                    }
                    throw error;
                }
            }
            return task.handle;
        }
    }

    public void pause(TaskHandle handle) {
        InternalTask task = task(handle);
        synchronized (task) {
            if (task.state.get().isTerminal()) return;
            task.paused.set(true);
            task.state.set(TaskState.PAUSED);
        }
    }

    public void resume(TaskHandle handle) {
        InternalTask task = task(handle);
        synchronized (task) {
            if (task.state.get().isTerminal()) return;
            task.paused.set(false);
            task.state.set(TaskState.QUEUED);
            task.notifyAll();
        }
    }

    public void cancel(TaskHandle handle) {
        InternalTask task = task(handle);
        synchronized (task) {
            if (task.state.get().isTerminal()) return;
            task.cancelled.set(true);
            task.state.set(TaskState.CANCELLED);
            task.notifyAll();
            // Registration/removal uses the same monitor, so a pooled thread
            // cannot move on to another task before this interrupt is delivered.
            task.workerThreads.forEach(Thread::interrupt);
            releaseWorkIfDrained(task);
        }
    }

    public TaskProgress snapshot(TaskHandle handle) {
        InternalTask task = task(handle);
        long completed = task.completedUnits.get();
        return new TaskProgress(
                completed,
                task.totalUnits,
                task.sampledPoints.get(),
                task.stage
        );
    }

    /** Returns the current state of a task. */
    public TaskState stateOf(TaskHandle handle) {
        return task(handle).state.get();
    }

    /** Returns the error message if the task failed, or {@code null}. */
    public String errorOf(TaskHandle handle) {
        return task(handle).error;
    }

    /** Waits for a task to reach a terminal state, up to the given timeout. */
    public boolean awaitTerminal(TaskHandle handle, long timeout, TimeUnit unit) throws InterruptedException {
        InternalTask task = task(handle);
        long remaining = Objects.requireNonNull(unit, "unit").toNanos(timeout);
        final long started = System.nanoTime();
        synchronized (task) {
            while (!task.state.get().isTerminal()) {
                if (remaining <= 0) return false;
                TimeUnit.NANOSECONDS.timedWait(task, remaining);
                remaining = unit.toNanos(timeout) - (System.nanoTime() - started);
            }
            return true;
        }
    }

    private void runWorker(InternalTask task) {
        Thread worker = Thread.currentThread();
        synchronized (task) {
            if (task.state.get().isTerminal()) return;
            task.workerThreads.add(worker);
        }
        try {
            while (true) {
                long unit;
                synchronized (task) {
                    while (task.paused.get() && !task.state.get().isTerminal()) {
                        task.state.set(TaskState.PAUSED);
                        try {
                            task.wait();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            if (!task.state.get().isTerminal()) {
                                task.cancelled.set(true);
                                task.state.set(TaskState.CANCELLED);
                                task.notifyAll();
                            }
                            return;
                        }
                    }
                    if (task.cancelled.get() || task.state.get().isTerminal()) return;
                    unit = task.nextUnit.getAndIncrement();
                    if (unit >= task.totalUnits) return;
                    task.state.set(TaskState.RUNNING);
                    task.stage = "unit " + unit;
                }

                try {
                    task.workUnit.run(unit, task.cancelled::get);
                } catch (Throwable throwable) {
                    synchronized (task) {
                        if (!task.state.get().isTerminal()) {
                            task.error = throwable.getMessage() == null ? throwable.toString() : throwable.getMessage();
                            task.cancelled.set(true);
                            task.state.set(TaskState.FAILED);
                            task.notifyAll();
                            task.workerThreads.forEach(Thread::interrupt);
                        }
                    }
                    return;
                }
                synchronized (task) {
                    if (task.state.get().isTerminal()) return;
                    long completed = task.completedUnits.incrementAndGet();
                    if (completed >= task.totalUnits) {
                        task.state.set(TaskState.COMPLETED);
                        task.stage = "complete";
                        task.notifyAll();
                        return;
                    }
                }
            }
        } finally {
            synchronized (task) {
                task.workerThreads.remove(worker);
                releaseWorkIfDrained(task);
            }
        }
    }

    /** Called under the task monitor; historical handles keep metadata, not sampling closures. */
    private static void releaseWorkIfDrained(InternalTask task) {
        if (task.state.get().isTerminal() && task.workerThreads.isEmpty()) {
            task.workUnit = null;
        }
    }

    private InternalTask task(TaskHandle handle) {
        Objects.requireNonNull(handle, "handle");
        synchronized (tasks) {
            InternalTask task = tasks.get(handle);
            if (task == null) throw new IllegalArgumentException("Unknown task: " + handle.id());
            return task;
        }
    }

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("scheduler is closed");
        }
    }

    /**
     * Cancels work without waiting on the caller. Completion means no worker can
     * access the task's sampling resources, not merely that its state is terminal.
     * Inline continuations must not wait for this executor's termination; resource
     * cleanup should use an asynchronous continuation on a separate executor.
     */
    public CompletableFuture<Void> closeAsync() {
        java.util.List<InternalTask> currentTasks;
        synchronized (tasks) {
            if (closed) return drained.copy();
            closed = true;
            currentTasks = new java.util.ArrayList<>(tasks.values());
        }
        currentTasks.forEach(task -> cancel(task.handle));
        executor.shutdownNow();
        return drained.copy();
    }

    @Override
    public void close() {
        closeAsync();
        boolean interrupted = false;
        try {
            if (!executor.awaitTermination(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                // No logger dependency in domain layer; silent timeout is acceptable.
            }
        } catch (InterruptedException e) {
            interrupted = true;
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
