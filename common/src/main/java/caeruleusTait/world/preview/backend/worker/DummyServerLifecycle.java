// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker;

import caeruleusTait.world.preview.backend.WorkManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A live, single-threaded lifecycle for the dummy preview server.
 *
 * <p>Some mods (notably C2ME's chunk system) capture the constructing thread
 * as a server's main thread and verify that identity while the server saves or
 * closes its levels. The dummy preview server therefore constructs its server
 * and temporary levels on this thread and performs all teardown on it too.</p>
 */
final class DummyServerLifecycle implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(DummyServerLifecycle.class);
    private static final long SHUTDOWN_TIMEOUT_SECONDS = 5;
    private static final AtomicLong THREAD_IDS = new AtomicLong();

    private final ThreadPoolExecutor executor;
    private final Thread thread;
    private final AtomicBoolean closeStarted = new AtomicBoolean();

    DummyServerLifecycle() {
        final AtomicReference<Thread> created = new AtomicReference<>();
        final String threadName = "World Preview dummy server " + THREAD_IDS.incrementAndGet();
        this.executor = new ThreadPoolExecutor(
                1,
                1,
                0L,
                TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(),
                runnable -> {
                    Thread worker = new Thread(runnable, threadName);
                    worker.setDaemon(true);
                    created.set(worker);
                    return worker;
                }
        );
        if (!executor.prestartCoreThread()) {
            executor.shutdownNow();
            throw new IllegalStateException("Unable to start the dummy preview server lifecycle thread");
        }
        final Thread worker = created.get();
        if (worker == null) {
            executor.shutdownNow();
            throw new IllegalStateException("Dummy preview server lifecycle thread was not created");
        }
        this.thread = worker;
    }

    /** The actual thread that owns the dummy server and its temporary levels. */
    Thread thread() {
        return thread;
    }

    /**
     * Runs a task on the lifecycle thread and waits for it to finish. Calling
     * this from the lifecycle thread itself runs the task inline.
     */
    <T> T call(Callable<T> action) throws Exception {
        Objects.requireNonNull(action, "action must not be null");
        if (Thread.currentThread() == thread) {
            return action.call();
        }
        return await(executor.submit(action));
    }

    void run(ThrowingRunnable action) throws Exception {
        Objects.requireNonNull(action, "action must not be null");
        call(() -> {
            action.run();
            return null;
        });
    }

    /**
     * Runs preview-generation setup on the lifecycle thread with the same
     * thread-local flag the old caller-thread construction had.
     */
    <T> T callAsPreviewGeneration(Callable<T> action) throws Exception {
        return call(() -> {
            WorkManager.PREVIEW_GENERATION.set(true);
            try {
                return action.call();
            } finally {
                WorkManager.PREVIEW_GENERATION.remove();
            }
        });
    }

    void runAsPreviewGeneration(ThrowingRunnable action) throws Exception {
        callAsPreviewGeneration(() -> {
            action.run();
            return null;
        });
    }

    /**
     * Executes the normal close body on the lifecycle thread, waits for it to
     * finish, and only then stops the lifecycle thread. Repeated calls after a
     * close began are no-ops.
     */
    void closeWith(ThrowingRunnable closeAction) throws Exception {
        Objects.requireNonNull(closeAction, "closeAction must not be null");
        if (!closeStarted.compareAndSet(false, true)) {
            return;
        }
        try {
            run(closeAction);
        } finally {
            shutdownAndAwait();
        }
    }

    /** Stops the lifecycle thread (used after failure rollback has run on it). */
    @Override
    public void close() {
        closeStarted.set(true);
        shutdownAndAwait();
    }

    private void shutdownAndAwait() {
        if (Thread.currentThread() == thread) {
            executor.shutdown();
            return;
        }
        executor.shutdown();
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    if (executor.awaitTermination(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                        return;
                    }
                    LOGGER.warn("Dummy preview server lifecycle thread did not terminate within {}s", SHUTDOWN_TIMEOUT_SECONDS);
                    executor.shutdownNow();
                    return;
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static <T> T await(Future<T> future) throws Exception {
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    return future.get();
                } catch (InterruptedException e) {
                    interrupted = true;
                } catch (ExecutionException e) {
                    Throwable cause = e.getCause();
                    if (cause instanceof Error error) {
                        throw error;
                    }
                    if (cause instanceof Exception exception) {
                        throw exception;
                    }
                    throw new RuntimeException(cause);
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @FunctionalInterface
    interface ThrowingRunnable {
        void run() throws Exception;
    }
}
