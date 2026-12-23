package caeruleusTait.world.preview.client.gui.screens;

import caeruleusTait.world.preview.backend.runtime.PreviewRuntimeInputs;
import caeruleusTait.world.preview.backend.runtime.UserPackSnapshot;
import caeruleusTait.world.preview.client.gui.PreparedPreviewContext;
import com.mojang.serialization.JsonOps;
import net.minecraft.world.level.levelgen.WorldOptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class PreviewPackPreparationTest {
    @TempDir Path source;

    @Test void optionsTokenUsesEveryEncodedValue() {
        var options = new WorldOptions(42, true, false);
        var token = PreviewContainer.setupWorldOptionsToken(options);
        assertEquals(token, PreviewContainer.setupWorldOptionsToken(new WorldOptions(42, true, false)));
        assertNotEquals(token, PreviewContainer.setupWorldOptionsToken(new WorldOptions(43, true, false)));
        assertNotEquals(token, PreviewContainer.setupWorldOptionsToken(new WorldOptions(42, false, false)));
        assertNotEquals(token, PreviewContainer.setupWorldOptionsToken(new WorldOptions(42, true, true)));
        var json = WorldOptions.CODEC.codec().encodeStart(JsonOps.INSTANCE, options).getOrThrow(false, message -> fail(message)).getAsJsonObject();
        json.addProperty("legacy_custom_options", "legacy-a");
        Object legacy = PreviewContainer.setupWorldOptionsToken(WorldOptions.CODEC.codec().parse(JsonOps.INSTANCE, json).getOrThrow(false, message -> fail(message)));
        json.addProperty("legacy_custom_options", "legacy-b");
        assertNotEquals(token, legacy);
        assertNotEquals(legacy, PreviewContainer.setupWorldOptionsToken(WorldOptions.CODEC.codec().parse(JsonOps.INSTANCE, json).getOrThrow(false, message -> fail(message))));
    }

    @Test void warmupUsesOneAutomaticSeedUntilActivation() {
        var warmup = new PreviewWarmup();
        var original = new WorldOptions(42, true, false);
        var prepared = warmup.prepare(original, "", "structure");
        assertNotEquals(original, prepared);

        final String[] applied = {null};
        warmup.activate("", value -> applied[0] = value);
        assertNotNull(applied[0]);
        assertEquals(WorldOptions.parseSeed(applied[0]).orElseThrow(), prepared.seed());
    }

    @Test void warmupMatchesOnlyThePreparedOptionsAndStructure() {
        var warmup = new PreviewWarmup();
        var options = new WorldOptions(42, true, false);
        warmup.prepare(options, "42", "structure");
        assertTrue(warmup.matches(options, "structure"));
        assertFalse(warmup.matches(new WorldOptions(43, true, false), "structure"));
        assertFalse(warmup.matches(options, "other"));
        assertFalse(warmup.matches(options, null));
    }

    @Test void onlyTheCurrentOpenSetupCanPublish() {
        var revision = new java.util.concurrent.atomic.AtomicInteger(1);
        var closed = new java.util.concurrent.atomic.AtomicBoolean();
        var publications = new java.util.concurrent.atomic.AtomicInteger();
        java.util.function.BooleanSupplier publish = () -> { publications.incrementAndGet(); return true; };
        synchronized (revision) { revision.incrementAndGet(); } // B supersedes A
        assertFalse(PreviewContainer.acceptRuntimeSetup(revision, 1, closed::get, publish));
        assertFalse(PreviewContainer.acceptRuntimeSetup(revision, 2, closed::get, () -> false)); // no longer installed
        assertTrue(PreviewContainer.acceptRuntimeSetup(revision, 2, closed::get, publish));
        synchronized (revision) { closed.set(true); }
        assertFalse(PreviewContainer.acceptRuntimeSetup(revision, 2, closed::get, publish));
        assertEquals(1, publications.get());
    }

    @Test void droppingAnUnstartedPreparationReleasesItsOnlyRemainingLease() throws Exception {
        try (var retired = UserPackSnapshot.capture(source);
             var winning = UserPackSnapshot.capture(source)) {
            var inputs = new PreviewRuntimeInputs(retired);
            try (var prepared = PreparedPreviewContext.borrowed(null, inputs.revision(), inputs)) {
                assertSame(inputs.revision(), prepared.structuralFingerprint());
                assertSame(inputs, prepared.runtimeInputs());
                Set<PreviewContainer.QueuedSetupTask> queue = ConcurrentHashMap.newKeySet();
                var task = new PreviewContainer.QueuedSetupTask(queue, () -> fail("Cancelled work ran"), prepared::close);
                queue.add(task);
                retired.close();
                assertTrue(Files.exists(retired.directory()));
                task.cancelQueued();
                task.run();
                assertTrue(queue.isEmpty());
                assertFalse(Files.exists(retired.directory()));
                assertTrue(Files.exists(winning.directory()));
            }
        }
    }

    @Test void closeCannotReleaseAnAlreadyStartedPreparationBeforeItDrains() throws Exception {
        var executor = Executors.newSingleThreadExecutor();
        try (var snapshot = UserPackSnapshot.capture(source);
             var prepared = PreparedPreviewContext.borrowed(null, snapshot.revision(), new PreviewRuntimeInputs(snapshot))) {
            var started = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            Set<PreviewContainer.QueuedSetupTask> queue = ConcurrentHashMap.newKeySet();
            var task = new PreviewContainer.QueuedSetupTask(queue, () -> {
                try (prepared) {
                    started.countDown();
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                    assertTrue(Files.exists(snapshot.directory()));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
            }, prepared::close);
            queue.add(task);
            var done = executor.submit(task);
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS));
                snapshot.close();
                task.cancelQueued();
                assertTrue(Files.exists(snapshot.directory()));
            } finally { release.countDown(); }
            done.get(5, TimeUnit.SECONDS);
            assertFalse(Files.exists(snapshot.directory()));
        } finally { executor.shutdownNow(); }
    }
}
