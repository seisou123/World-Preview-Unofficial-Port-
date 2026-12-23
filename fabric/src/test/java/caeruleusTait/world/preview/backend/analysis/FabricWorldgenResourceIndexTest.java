package caeruleusTait.world.preview.backend.analysis;

import net.fabricmc.fabric.api.resource.ResourcePackActivationType;
import net.fabricmc.fabric.impl.resource.loader.ModNioResourcePack;
import net.fabricmc.loader.api.ModContainer;
import net.fabricmc.loader.api.metadata.ModMetadata;
import net.minecraft.SharedConstants;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.packs.PackLocationInfo;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.repository.PackSource;
import net.minecraft.server.packs.resources.MultiPackResourceManager;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** Real Fabric ModNio pack behavior without requiring an installed mod or loader transforms. */
class FabricWorldgenResourceIndexTest {
    @TempDir Path root;

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void fabricNioPackArbitraryDataRootsAreCompleteAndContentSensitive() throws Exception {
        Path file = root.resolve("data/identity_test/custom_mod_worldgen/deep/payload.json");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "old");
        Files.writeString(root.resolve("pack.mcmeta"), "{}");
        var pack = pack();
        ResourceLocation id = ResourceLocation.parse("identity_test:custom_mod_worldgen/deep/payload.json");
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

    private ModNioResourcePack pack() throws Exception {
        ModMetadata metadata = (ModMetadata) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {ModMetadata.class}, (proxy, method, args) -> {
                    if (method.getName().equals("getId")) return "identity_test";
                    throw new UnsupportedOperationException(method.toString());
                });
        ModContainer mod = (ModContainer) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {ModContainer.class}, (proxy, method, args) -> {
                    if (method.getName().equals("getMetadata")) return metadata;
                    throw new UnsupportedOperationException(method.toString());
                });
        // The real constructor only needs the ID to discover namespaces. Avoid its factory's
        // global FabricLoader metadata lookup; no vanilla fields or global visibility change.
        var constructor = ModNioResourcePack.class.getDeclaredConstructor(String.class, ModContainer.class,
                List.class, PackType.class, ResourcePackActivationType.class, boolean.class, PackLocationInfo.class);
        assertTrue(constructor.trySetAccessible());
        return constructor.newInstance("identity-test-fabric", mod, List.of(root), PackType.SERVER_DATA,
                ResourcePackActivationType.NORMAL, false, new PackLocationInfo("identity-test-fabric",
                        Component.empty(), PackSource.WORLD, Optional.empty()));
    }
}
