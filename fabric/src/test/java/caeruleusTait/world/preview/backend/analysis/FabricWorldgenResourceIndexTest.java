package caeruleusTait.world.preview.backend.analysis;

import caeruleusTait.world.preview.testing.MinecraftBootstrapExtension;
import net.fabricmc.fabric.api.resource.ResourcePackActivationType;
import net.fabricmc.fabric.impl.resource.loader.FabricModResourcePack;
import net.fabricmc.fabric.impl.resource.loader.ModNioResourcePack;
import net.fabricmc.loader.api.metadata.ModMetadata;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.resources.MultiPackResourceManager;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.extension.ExtendWith;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** Real Fabric ModNio pack behavior without requiring an installed mod or loader transforms. */
@ExtendWith(MinecraftBootstrapExtension.class)
class FabricWorldgenResourceIndexTest {
    @TempDir Path root;

    @Test
    void fabricNioPackArbitraryDataRootsAreCompleteAndContentSensitive() throws Exception {
        Path file = root.resolve("data/identity_test/custom_mod_worldgen/deep/payload.json");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "old");
        Files.writeString(root.resolve("pack.mcmeta"), "{}");
        var pack = pack();
        ResourceLocation id = new ResourceLocation("identity_test:custom_mod_worldgen/deep/payload.json");
        assertEquals(Set.of(id), WorldgenResourceIndex.ids(List.of(pack)));
        String first;
        try (var manager = new MultiPackResourceManager(PackType.SERVER_DATA, List.of(pack))) {
            first = WorldgenContentFingerprint.resources(manager);
        }
        Files.writeString(file, "new");
        try (var manager = new MultiPackResourceManager(PackType.SERVER_DATA, List.of(pack()))) {
            assertNotEquals(first, WorldgenContentFingerprint.resources(manager));
        }
    }

    @Test
    void fabricGroupedPackIndexesItsBundledMods() throws Exception {
        Path file = root.resolve("data/identity_test/custom_root/payload.json");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "first");
        try (var manager = groupedManager()) {
            assertEquals(Set.of(new ResourceLocation("identity_test:custom_root/payload.json")),
                    WorldgenResourceIndex.ids(manager.listPacks().toList()));
            String first = WorldgenContentFingerprint.resources(manager);
            Files.writeString(file, "second");
            assertNotEquals(first, WorldgenContentFingerprint.resources(manager));
        }
    }

    private MultiPackResourceManager groupedManager() throws Exception {
        var group = new FabricModResourcePack(PackType.SERVER_DATA, List.of(pack()));
        return new MultiPackResourceManager(PackType.SERVER_DATA, List.of(group));
    }

    private ModNioResourcePack pack() throws Exception {
        ModMetadata metadata = (ModMetadata) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {ModMetadata.class}, (proxy, method, args) -> {
                    if (method.getName().equals("getId")) return "identity_test";
                    throw new UnsupportedOperationException(method.toString());
                });
        // The real constructor only needs the ID to discover namespaces. Avoid its factory's
        // global FabricLoader metadata lookup; no vanilla fields or global visibility change.
        var constructor = ModNioResourcePack.class.getDeclaredConstructor(String.class, ModMetadata.class,
                List.class, PackType.class, AutoCloseable.class, ResourcePackActivationType.class);
        assertTrue(constructor.trySetAccessible());
        return constructor.newInstance("identity-test-fabric", metadata, List.of(root), PackType.SERVER_DATA,
                null, ResourcePackActivationType.NORMAL);
    }
}
