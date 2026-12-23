package caeruleusTait.world.preview.backend.runtime;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Tracks accepted prepare/apply commands separately from the reload's possibly fail-fast result.
 * The backing executors must deliver accepted commands, and reload work must use the supplied
 * wrappers. Keep them running until {@link #drained()}; this class does not own them. */
public final class PreviewReloadTasks {
    private final CompletableFuture<Void> drained = new CompletableFuture<>();
    private boolean registering = true;
    private boolean sealed;
    private int outstanding;

    public Executor wrap(Executor executor) {
        Objects.requireNonNull(executor);
        return command -> {
            var task = new Task(Objects.requireNonNull(command));
            synchronized (this) {
                if (sealed) throw new RejectedExecutionException("Preview reload has drained");
                outstanding++;
            }
            try {
                executor.execute(task);
            } catch (RuntimeException | Error failure) {
                // A direct executor can propagate a command's exception from execute().
                // The task, not the exception type, determines who balances registration.
                task.reject();
                throw failure;
            }
        };
    }

    /** Call only after the factory has returned. Preserve the original result and failure. */
    public <T> CompletableFuture<T> observeResult(CompletableFuture<T> result) {
        Objects.requireNonNull(result).whenComplete((ignored, failure) -> finishRegistration());
        return result;
    }

    /** Ends root registration explicitly, for example when the factory throws synchronously.
     * Outstanding commands can still enqueue successors until the group reaches zero. */
    public void finishRegistration() {
        boolean complete;
        synchronized (this) {
            registering = false;
            complete = sealIfIdle();
        }
        if (complete) drained.complete(null);
    }

    /** Completes normally when root registration has ended and every accepted command has exited. */
    public CompletionStage<Void> drained() {
        return drained.minimalCompletionStage();
    }

    /** Called with this monitor held; the winner completes the future outside the monitor. */
    private boolean sealIfIdle() {
        if (sealed || registering || outstanding != 0) return false;
        sealed = true;
        return true;
    }

    private void release() {
        boolean complete;
        synchronized (this) {
            outstanding--;
            complete = sealIfIdle();
        }
        if (complete) drained.complete(null);
    }

    private final class Task implements Runnable {
        private final Runnable command;
        private final AtomicBoolean claimed = new AtomicBoolean();

        private Task(Runnable command) {
            this.command = command;
        }

        @Override public void run() {
            if (!claimed.compareAndSet(false, true)) return;
            try {
                command.run();
            } finally {
                release();
            }
        }

        private void reject() {
            if (claimed.compareAndSet(false, true)) release();
        }
    }
}
