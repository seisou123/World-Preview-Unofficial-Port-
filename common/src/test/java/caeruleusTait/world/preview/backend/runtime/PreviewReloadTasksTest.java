package caeruleusTait.world.preview.backend.runtime;

import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.PackLocationInfo;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.PathPackResources;
import net.minecraft.server.packs.repository.PackSource;
import net.minecraft.server.packs.resources.MultiPackResourceManager;
import net.minecraft.server.packs.resources.PreparableReloadListener;
import net.minecraft.server.packs.resources.SimpleReloadInstance;
import net.minecraft.util.Unit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class PreviewReloadTasksTest {
    @TempDir Path packDirectory;

    @Test
    void realReloadFailsBeforeItsQueuedSiblingAndBarrierCommandDrain() throws Exception {
        var payload = packDirectory.resolve("data/wp_reload/probe.txt");
        Files.createDirectories(payload.getParent());
        Files.writeString(payload, "still readable");
        var id = ResourceLocation.parse("wp_reload:probe.txt");
        var location = new PackLocationInfo("reload-fixture", Component.literal("Reload fixture"),
                PackSource.WORLD, Optional.empty());
        var closed = new AtomicInteger();
        var pack = new PathPackResources(location, packDirectory) {
            @Override public void close() { closed.incrementAndGet(); }
        };
        var manager = new MultiPackResourceManager(PackType.SERVER_DATA, List.of(pack));
        var tasks = new PreviewReloadTasks();
        var preparation = new ManualExecutor();
        var application = new ManualExecutor();
        var read = new AtomicReference<String>();
        var failure = new IllegalStateException("test listener failed");
        PreparableReloadListener failing = (barrier, managerInReload, prepareProfiler, applyProfiler, prepare, apply) ->
                CompletableFuture.runAsync(() -> { throw failure; }, prepare);
        PreparableReloadListener sibling = (barrier, managerInReload, prepareProfiler, applyProfiler, prepare, apply) ->
                CompletableFuture.supplyAsync(() -> {
                    try (var stream = managerInReload.getResource(id).orElseThrow().open()) {
                        String value = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
                        read.set(value);
                        return value;
                    } catch (IOException e) { throw new UncheckedIOException(e); }
                }, prepare).thenCompose(barrier::wait).thenAcceptAsync(ignored -> fail("failed barrier applied"), apply);
        try {
            var reload = SimpleReloadInstance.of(manager, List.of(failing, sibling),
                    tasks.wrap(preparation), tasks.wrap(application), CompletableFuture.completedFuture(Unit.INSTANCE));
            var result = tasks.observeResult(reload.done());
            var disposed = tasks.drained().thenRun(manager::close).toCompletableFuture();

            preparation.runNext();
            var knownFailure = assertThrows(ExecutionException.class, () -> result.get(5, TimeUnit.SECONDS));
            assertSame(failure, knownFailure.getCause());
            assertEquals(0, closed.get());
            assertFalse(disposed.isDone());

            preparation.runNext();
            assertEquals("still readable", read.get());
            assertEquals(0, closed.get());
            assertFalse(disposed.isDone(), "the real preparation barrier has queued its apply-executor command");
            application.runNext();
            disposed.get(5, TimeUnit.SECONDS);
            assertEquals(1, closed.get());
            assertTrue(preparation.queue.isEmpty());
            assertTrue(application.queue.isEmpty());
        } finally {
            if (closed.get() == 0) manager.close();
        }
    }

    @Test
    void failedResultDoesNotCloseWhileRunningTaskCanStillSubmitAChild() throws Exception {
        var tasks = new PreviewReloadTasks();
        var result = new CompletableFuture<Void>();
        assertSame(result, tasks.observeResult(result));
        var started = new CountDownLatch(1);
        var continueParent = new CountDownLatch(1);
        var child = new ManualExecutor();
        var childExecutor = tasks.wrap(child);
        var ranChild = new AtomicBoolean();
        var stoppedWithMonitorHeld = new AtomicBoolean();
        var disposed = tasks.drained().thenRun(() -> stoppedWithMonitorHeld.set(Thread.holdsLock(tasks)))
                .toCompletableFuture();
        try (var worker = Executors.newSingleThreadExecutor()) {
            var parentReturned = new CompletableFuture<Void>();
            tasks.wrap(worker).execute(() -> {
                started.countDown();
                try {
                    assertTrue(continueParent.await(5, TimeUnit.SECONDS));
                    childExecutor.execute(() -> ranChild.set(true));
                    parentReturned.complete(null);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    parentReturned.completeExceptionally(e);
                } catch (Throwable failure) { parentReturned.completeExceptionally(failure); }
            });
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS));
                var failure = new IllegalStateException("waiter already sees failure");
                result.completeExceptionally(failure);
                assertSame(failure, assertThrows(ExecutionException.class,
                        () -> result.get(5, TimeUnit.SECONDS)).getCause());
                assertFalse(disposed.isDone());
            } finally { continueParent.countDown(); }
            parentReturned.get(5, TimeUnit.SECONDS);
            assertFalse(disposed.isDone());
            child.runNext();
            disposed.get(5, TimeUnit.SECONDS);
        }
        assertTrue(ranChild.get());
        assertFalse(stoppedWithMonitorHeld.get(), "cleanup must not run while holding the registration monitor");
    }

    @Test
    void synchronousFactoryFailureEndsRegistrationWithoutDroppingAlreadyAcceptedCommands() throws Exception {
        var tasks = new PreviewReloadTasks();
        var prepare = new ManualExecutor();
        var wrapped = tasks.wrap(prepare);
        var drain = tasks.drained().toCompletableFuture();
        var ran = new AtomicBoolean();
        var failure = new IllegalStateException("factory threw during setup");
        var caught = assertThrows(IllegalStateException.class, () -> {
            try {
                wrapped.execute(() -> ran.set(true));
                throw failure;
            } finally { tasks.finishRegistration(); }
        });
        assertSame(failure, caught);
        assertFalse(drain.isDone());
        prepare.runNext();
        drain.get(5, TimeUnit.SECONDS);
        assertTrue(ran.get());
        assertThrows(RejectedExecutionException.class, () -> wrapped.execute(() -> fail("accepted after seal")));
    }

    @Test
    void directCommandThrowAndBackingRejectionEachBalanceExactlyOnce() throws Exception {
        var tasks = new PreviewReloadTasks();
        var queue = new ManualExecutor();
        tasks.wrap(queue).execute(() -> {});
        var drain = tasks.drained().toCompletableFuture();
        var fromCommand = new RejectedExecutionException("thrown by the direct command");
        var direct = tasks.wrap(Runnable::run);
        assertSame(fromCommand, assertThrows(RejectedExecutionException.class,
                () -> direct.execute(() -> { throw fromCommand; })));
        var fromExecutor = new RejectedExecutionException("backing executor rejected");
        var rejecting = tasks.wrap(command -> { throw fromExecutor; });
        assertSame(fromExecutor, assertThrows(RejectedExecutionException.class,
                () -> rejecting.execute(() -> fail("rejected command ran"))));
        tasks.finishRegistration();
        assertFalse(drain.isDone(), "neither exception settled the independent queued task");
        queue.runNext();
        drain.get(5, TimeUnit.SECONDS);
    }

    @Test
    void temporaryIdleDuringFactoryDoesNotSealAndSynchronousResultDrainsAfterReturn() throws Exception {
        var tasks = new PreviewReloadTasks();
        var drain = tasks.drained().toCompletableFuture();
        var direct = tasks.wrap(Runnable::run);
        var ran = new AtomicInteger();
        direct.execute(ran::incrementAndGet);
        assertFalse(drain.isDone());
        direct.execute(ran::incrementAndGet);
        var result = CompletableFuture.completedFuture(42);
        assertSame(result, tasks.observeResult(result));
        drain.get(5, TimeUnit.SECONDS);
        assertEquals(2, ran.get());
        tasks.finishRegistration();
        assertThrows(RejectedExecutionException.class, () -> direct.execute(() -> fail("accepted after drain")));
    }

    private static final class ManualExecutor implements Executor {
        private final ArrayDeque<Runnable> queue = new ArrayDeque<>();
        @Override public void execute(Runnable command) { queue.addLast(command); }
        void runNext() { queue.removeFirst().run(); }
    }
}
