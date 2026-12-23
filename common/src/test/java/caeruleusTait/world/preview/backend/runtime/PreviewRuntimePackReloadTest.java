package caeruleusTait.world.preview.backend.runtime;

import com.google.gson.JsonObject;
import net.minecraft.SharedConstants;
import net.minecraft.commands.Commands;
import net.minecraft.core.LayeredRegistryAccess;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.RegistryLayer;
import net.minecraft.server.ReloadableServerResources;
import net.minecraft.server.WorldLoader;
import net.minecraft.server.packs.FeatureFlagsMetadataSection;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.PathPackResources;
import net.minecraft.server.packs.metadata.pack.PackMetadataSection;
import net.minecraft.server.packs.repository.Pack;
import net.minecraft.server.packs.repository.PackSource;
import net.minecraft.server.packs.repository.ServerPacksSource;
import net.minecraft.server.packs.resources.CloseableResourceManager;
import net.minecraft.server.packs.resources.MultiPackResourceManager;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.world.flag.FeatureFlagSet;
import net.minecraft.world.flag.FeatureFlags;
import net.minecraft.world.item.crafting.SmeltingRecipe;
import net.minecraft.world.level.DataPackConfig;
import net.minecraft.world.level.WorldDataConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** Exercises the real server-data load twice, without a game client or dummy server. */
@org.junit.jupiter.api.extension.ExtendWith(caeruleusTait.world.preview.testing.MinecraftBootstrapExtension.class)
class PreviewRuntimePackReloadTest {
    private static final String LOW = "file/preview_low";
    private static final String HIGH = "file/preview_high";
    private static final ResourceLocation RECIPE_FILE = new ResourceLocation("wp_pack_reload:recipes/priority.json");
    private static final String RECIPE_PATH = "data/wp_pack_reload/recipes/priority.json";
    @TempDir Path source;

    @Test
    void realSandboxAndRuntimeUseTheSameEffectiveSelectionAndFrozenBytes() throws Exception {
        PreviewWorldLoaderDrainTest.assumeWorldLoaderAvailable();
        String low = recipe(91);
        String high = recipe(137);
        writePack("preview_low", low, FeatureFlags.VANILLA_SET);
        Path originalHigh = writePack("preview_high", high,
                FeatureFlagSet.of(FeatureFlags.VANILLA, FeatureFlags.BUNDLE));
        var requested = new WorldDataConfiguration(new DataPackConfig(List.of("vanilla", LOW, HIGH), List.of()),
                FeatureFlags.VANILLA_SET);
        assertFalse(requested.enabledFeatures().contains(FeatureFlags.BUNDLE));

        try (var snapshot = UserPackSnapshot.capture(source); var preparedPin = snapshot.retain()) {
            var discovered = ServerPacksSource.createPackRepository(snapshot.directory());
            discovered.reload();
            var inputs = new PreviewRuntimeInputs(snapshot, PreviewPackRepository.builtinPacks(discovered));
            try (var sandbox = loadSandbox(inputs, requested)) {
                assertTrue(sandbox.configuration().enabledFeatures().contains(FeatureFlags.BUNDLE));
                assertTrue(sandbox.selectedPackIds().contains("vanilla"));
                assertEquals(List.of(LOW, HIGH), userPacks(sandbox.selectedPackIds()));
                var expectedStack = List.of(new Layer(LOW, low), new Layer(HIGH, high));
                assertEquals(expectedStack, stack(sandbox.manager()));
                assertEquals(137, winningCookingTime(sandbox.resources()));

                // The owner may retire between setup stages. The already prepared
                // caller's lease must still allow the runtime to use the captured bytes.
                snapshot.close();
                assertTrue(Files.isDirectory(snapshot.directory()));
                Files.writeString(originalHigh, recipe(149));
                var prepared = inputs.withSelection(sandbox.selectedPackIds());
                var effective = sandbox.configuration();
                String fingerprint = PreviewRuntimeCache.fingerprintForInputs(prepared, effective, sandbox.registries());
                try (var runtime = PreviewRuntimeCache.buildPrepared(fingerprint, prepared, effective,
                        DataFixers.getDataFixer(), sandbox.registries())) {
                    assertEquals(sandbox.selectedPackIds(), runtime.packRepository().getSelectedPacks().stream()
                            .map(Pack::getId).toList());
                    assertEquals(expectedStack, stack(runtime.resourceManager()));
                    assertEquals(137, winningCookingTime(runtime.serverResources()), "the actual reload must choose the high recipe");
                    sandbox.close();
                    preparedPin.close();
                    assertFalse(Files.exists(snapshot.directory()), "runtime owns its copy, not the source snapshot directory");
                    assertEquals(expectedStack, stack(runtime.resourceManager()));
                }

                // A bad replay must fail in production buildPrepared, not open a
                // reduced stack or replace a usable entry with a partial build.
                try (var next = UserPackSnapshot.capture(source)) {
                    var mismatch = new PreviewRuntimeInputs(next, inputs.builtins()).withSelection(List.of(LOW, "file/not_present"));
                    String rejectedKey = "selection-mismatch:" + UUID.randomUUID();
                    var cache = PreviewRuntimeCache.get();
                    IOException failure = assertThrows(IOException.class, () -> cache.acquire(rejectedKey,
                            key -> PreviewRuntimeCache.buildPrepared(key, mismatch, effective,
                                    DataFixers.getDataFixer(), sandbox.registries())));
                    assertTrue(failure.getMessage().contains("Frozen preview pack selection differs from sandbox"), failure::toString);
                    assertFalse(cache.isCached(rejectedKey));
                }
            }
        }
    }

    @Test
    void ordinarySelectionPreservesOrderWithoutClosingBorrowedDelegates() throws IOException {
        Path lowRoot = writePack("borrowed_low", recipe(91), FeatureFlags.VANILLA_SET);
        Path highRoot = writePack("borrowed_high", recipe(137), FeatureFlags.VANILLA_SET);
        var closes = new AtomicInteger();
        var lowResources = trackedPack("borrowed_low", lowRoot, closes);
        var highResources = trackedPack("borrowed_high", highRoot, closes);
        var low = builtinPack(lowResources);
        var high = builtinPack(highResources);

        // 1.20.1 has no parent/hidden-child selection. Exercise its actual ordered stack.
        try (var snapshot = UserPackSnapshot.capture(null)) {
            var inputs = new PreviewRuntimeInputs(snapshot, List.of(high, low));
            var repo = PreviewPackRepository.create(inputs, inputs.builtins());
            repo.reload();
            repo.setSelected(List.of(low.getId(), high.getId()));
            assertEquals(List.of(low, high), List.copyOf(repo.getSelectedPacks()));
            var opened = repo.openAllSelected();
            try (var manager = new MultiPackResourceManager(PackType.SERVER_DATA, opened)) {
                assertSame(lowResources, assertInstanceOf(PreviewPackRepository.ResourceView.class, opened.get(0)).indexedDelegate());
                assertSame(highResources, assertInstanceOf(PreviewPackRepository.ResourceView.class, opened.get(1)).indexedDelegate());
                assertEquals(List.of(new Layer(low.getId(), recipe(91)), new Layer(high.getId(), recipe(137))), stack(manager));
            }
            for (var pack : opened) {
                var view = assertInstanceOf(PreviewPackRepository.ResourceView.class, pack);
                assertThrows(IOException.class, view::indexedDelegate);
            }
        }
        assertEquals(0, closes.get(), "closing views and the snapshot does not close borrowed delegates");
    }

    private PathPackResources trackedPack(String id, Path payload, AtomicInteger closes) {
        Path packRoot = source.resolve(id);
        assertTrue(payload.startsWith(packRoot));
        return new PathPackResources(id, packRoot, true) {
            @Override public void close() { closes.incrementAndGet(); }
        };
    }

    private static Pack builtinPack(PathPackResources resources) {
        String id = resources.packId();
        var title = Component.literal(id);
        int format = SharedConstants.getCurrentVersion().getPackVersion(PackType.SERVER_DATA);
        return Pack.create(id, title, false, ignored -> resources, new Pack.Info(title, format, FeatureFlags.VANILLA_SET),
                PackType.SERVER_DATA, Pack.Position.TOP, false, PackSource.BUILT_IN);
    }

    private static Sandbox loadSandbox(PreviewRuntimeInputs inputs, WorldDataConfiguration requested) throws Exception {
        var repository = PreviewPackRepository.create(inputs, inputs.builtins());
        var config = new WorldLoader.InitConfig(new WorldLoader.PackConfig(repository, requested, false, true),
                Commands.CommandSelection.INTEGRATED, 0);
        // Use direct executors: running the WorldLoader and applying server
        // resources needs no Minecraft client executor or server tick thread.
        try (var loadingPin = inputs.retain()) {
            return WorldLoader.load(config,
                    data -> new WorldLoader.DataLoadOutput<>(data.dataConfiguration(), data.datapackDimensions()),
                    (manager, resources, registries, effective) -> {
                        inputs.snapshot().own(manager);
                        return new Sandbox(manager, resources, registries, effective, repository.getSelectedPacks().stream()
                                .map(Pack::getId).toList());
                    }, Runnable::run, Runnable::run).get(30, TimeUnit.SECONDS);
        }
    }

    // Manager is snapshot-owned. Closing its views early intentionally must
    // not close the delegates that back a prepared caller's lease.
    private record Sandbox(CloseableResourceManager manager, ReloadableServerResources resources,
                           LayeredRegistryAccess<RegistryLayer> registries, WorldDataConfiguration configuration,
                           List<String> selectedPackIds) implements AutoCloseable {
        @Override public void close() { manager.close(); }
    }

    private record Layer(String packId, String bytes) {}

    private static List<Layer> stack(ResourceManager manager) throws IOException {
        var stack = new java.util.ArrayList<Layer>();
        for (var resource : manager.getResourceStack(RECIPE_FILE)) {
            try (var input = resource.open()) {
                stack.add(new Layer(resource.sourcePackId(), new String(input.readAllBytes(), StandardCharsets.UTF_8)));
            }
        }
        return List.copyOf(stack);
    }

    private static List<String> userPacks(List<String> selected) {
        return selected.stream().filter(id -> id.equals(LOW) || id.equals(HIGH)).toList();
    }

    private static int winningCookingTime(ReloadableServerResources resources) {
        var key = new ResourceLocation("wp_pack_reload:priority");
        var value = resources.getRecipeManager().byKey(key).orElseThrow();
        return assertInstanceOf(SmeltingRecipe.class, value).getCookingTime();
    }

    private Path writePack(String name, String recipe, FeatureFlagSet flags) throws IOException {
        var root = Files.createDirectory(source.resolve(name));
        var metadata = new JsonObject();
        var pack = PackMetadataSection.TYPE;
        var format = SharedConstants.getCurrentVersion().getPackVersion(PackType.SERVER_DATA);
        metadata.add(pack.getMetadataSectionName(), pack.toJson(new PackMetadataSection(Component.literal(name), format)));
        var features = FeatureFlagsMetadataSection.TYPE;
        metadata.add(features.getMetadataSectionName(), features.toJson(new FeatureFlagsMetadataSection(flags)));
        Files.writeString(root.resolve("pack.mcmeta"), metadata.toString());
        Path resource = root.resolve(RECIPE_PATH);
        Files.createDirectories(resource.getParent());
        Files.writeString(resource, recipe);
        return resource;
    }

    private static String recipe(int cookingTime) {
        return """
                {"type":"minecraft:smelting","ingredient":{"item":"minecraft:raw_iron"},
                 "result":"minecraft:iron_ingot","experience":0.7,"cookingtime":%d}
                """.formatted(cookingTime);
    }
}
