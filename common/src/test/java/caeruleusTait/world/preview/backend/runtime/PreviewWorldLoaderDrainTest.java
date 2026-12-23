package caeruleusTait.world.preview.backend.runtime;

import com.google.gson.JsonObject;
import net.minecraft.SharedConstants;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.WorldLoader;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.metadata.pack.PackMetadataSection;
import net.minecraft.server.packs.repository.ServerPacksSource;
import net.minecraft.world.flag.FeatureFlags;
import net.minecraft.world.level.DataPackConfig;
import net.minecraft.world.level.WorldDataConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@org.junit.jupiter.api.extension.ExtendWith(caeruleusTait.world.preview.testing.MinecraftBootstrapExtension.class)
class PreviewWorldLoaderDrainTest {
    @TempDir Path source;

    @Test
    @Timeout(90)
    void fullResultAndDrainFollowTheRealWorldLoaderSubmissionChain() throws Exception {
        assumeWorldLoaderAvailable();
        var payload = writePack();
        var location = new ResourceLocation("wp_world_loader:probe.txt");
        var queue = new LinkedBlockingQueue<Step>();
        var tasks = new PreviewReloadTasks();
        var prepare = tasks.wrap(queueFor(queue, Phase.PREPARE));
        var trackedApply = tasks.wrap(queueFor(queue, Phase.APPLY));
        var afterApply = new AtomicReference<Runnable>();
        Executor apply = command -> trackedApply.execute(() -> {
            command.run();
            // Still inside the tracked command, after the real command and
            // its inline result completions, but before the wrapper releases it.
            var check = afterApply.get();
            if (check != null) check.run();
        });
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        var factoryCalled = new AtomicBoolean();

        try (var snapshot = UserPackSnapshot.capture(source); var loadingPin = snapshot.retain()) {
            var discovered = ServerPacksSource.createPackRepository(snapshot.directory());
            discovered.reload();
            var inputs = new PreviewRuntimeInputs(snapshot, PreviewPackRepository.builtinPacks(discovered));
            var repository = PreviewPackRepository.create(inputs, inputs.builtins());
            var requested = new WorldDataConfiguration(
                    new DataPackConfig(List.of("vanilla", "file/drain_fixture"), List.of()), FeatureFlags.VANILLA_SET);
            var config = new WorldLoader.InitConfig(new WorldLoader.PackConfig(repository, requested, false, true),
                    Commands.CommandSelection.INTEGRATED, 0);
            var result = tasks.observeResult(WorldLoader.load(config,
                    data -> new WorldLoader.DataLoadOutput<>(data.dataConfiguration(), data.datapackDimensions()),
                    (manager, resources, registries, effective) -> {
                        snapshot.own(manager);
                        assertTrue(factoryCalled.compareAndSet(false, true));
                        assertTrue(Files.isDirectory(snapshot.directory()));
                        try (var input = manager.getResource(location).orElseThrow().open()) {
                            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
                        } catch (IOException e) { throw new UncheckedIOException(e); }
                    }, prepare, apply));
            var drained = tasks.drained().thenRun(loadingPin::close).toCompletableFuture();
            var checkedInsideApply = new AtomicBoolean();
            afterApply.set(() -> {
                if (!result.isDone() || checkedInsideApply.get()) return;
                assertTrue(factoryCalled.get());
                assertEquals("frozen pack", result.join());
                assertFalse(drained.isDone(), "result completion must not drain the still-running apply command");
                assertTrue(Files.isDirectory(snapshot.directory()));
                checkedInsideApply.set(true);
            });

            snapshot.close(); // after this, only the load pin protects the private directory
            Files.writeString(payload, "changed source");
            // This WorldLoader performs selection and initial registry loading inline.
            // The real server resource reload still submits prepare and apply work.
            var firstPrepare = next(queue, deadline);
            assertEquals(Phase.PREPARE, firstPrepare.phase());
            assertPending(result.isDone(), drained.isDone(), factoryCalled.get(), snapshot.directory());
            firstPrepare.command().run();
            // Do not assume how many preparation/application commands a loader dispatches.
            while (!result.isDone()) next(queue, deadline).command().run();
            assertEquals("frozen pack", result.get(5, TimeUnit.SECONDS));
            assertTrue(checkedInsideApply.get(), "must observe the completed result inside a tracked apply command");
            while (!drained.isDone()) next(queue, deadline).command().run();
            drained.get(5, TimeUnit.SECONDS);
            assertTrue(queue.isEmpty());
            assertFalse(Files.exists(snapshot.directory()), "the last lease is released only at drain");
        }
    }

    static void assumeWorldLoaderAvailable() throws ReflectiveOperationException {
        Class<?> modList;
        try {
            modList = Class.forName("net.minecraftforge.fml.ModList", false, PreviewWorldLoaderDrainTest.class.getClassLoader());
        } catch (ClassNotFoundException fabric) {
            return;
        }
        // WorldLoader's configurePackRepository invokes Forge ResourcePackLoader,
        // which unconditionally dereferences ModList.get() in this MC version.
        boolean hasModList = modList.getMethod("get").invoke(null) != null;
        String reason = "Forge WorldLoader requires the FML mod list, unavailable in the plain JUnit process";
        // Gradle 8 writes an empty <skipped/> for assumptions; keep the reason in the suite report.
        if (!hasModList) System.out.println("worldpreview-test-environment: " + reason);
        org.junit.jupiter.api.Assumptions.assumeTrue(hasModList, reason);
    }

    private static void assertPending(boolean resultDone, boolean drained, boolean factoryCalled, Path snapshot) {
        assertFalse(resultDone);
        assertFalse(drained);
        assertFalse(factoryCalled);
        assertTrue(Files.isDirectory(snapshot));
    }

    private Path writePack() throws IOException {
        var root = Files.createDirectory(source.resolve("drain_fixture"));
        var section = PackMetadataSection.TYPE;
        var format = SharedConstants.getCurrentVersion().getPackVersion(PackType.SERVER_DATA);
        var metadata = new JsonObject();
        metadata.add(section.getMetadataSectionName(),
                section.toJson(new PackMetadataSection(Component.literal("WorldLoader drain fixture"), format)));
        Files.writeString(root.resolve("pack.mcmeta"), metadata.toString());
        var payload = root.resolve("data/wp_world_loader/probe.txt");
        Files.createDirectories(payload.getParent());
        Files.writeString(payload, "frozen pack");
        return payload;
    }

    private enum Phase { PREPARE, APPLY }
    private record Step(Phase phase, Runnable command) {}

    private static Executor queueFor(LinkedBlockingQueue<Step> queue, Phase phase) {
        return command -> queue.add(new Step(phase, command));
    }

    private static Step next(LinkedBlockingQueue<Step> queue, long deadline) throws InterruptedException {
        long remaining = deadline - System.nanoTime();
        assertTrue(remaining > 0, "WorldLoader did not complete its submission chain within the test budget");
        var step = queue.poll(remaining, TimeUnit.NANOSECONDS);
        assertNotNull(step, "WorldLoader is still pending but produced no more wrapped work");
        return step;
    }
}
