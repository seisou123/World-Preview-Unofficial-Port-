package caeruleusTait.world.preview.backend.analysis;

import net.minecraft.SharedConstants;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.packs.PackLocationInfo;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.repository.PackSource;
import net.minecraft.server.packs.resources.MultiPackResourceManager;
import net.neoforged.fml.jarcontents.JarContents;
import net.neoforged.neoforge.resource.JarContentsPackResources;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** Uses NeoForge's real JarContents public traversal and pack implementation. */
class NeoForgeWorldgenResourceIndexTest {
    @TempDir Path root;

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void neoForgeJarContentsPackIncludesArbitraryRootsAndOverlayPrefix() throws Exception {
        Path file = root.resolve("overlay/data/identity_test/mod_injector/payload.json");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "old");
        Files.createDirectories(root.resolve("data/identity_test/unused"));
        Files.writeString(root.resolve("data/identity_test/unused/base.json"), "not-active");
        String first;
        try (var contents = JarContents.ofPath(root)) {
            var pack = pack(contents);
            assertEquals(Set.of(Identifier.parse("identity_test:mod_injector/payload.json")),
                    WorldgenResourceIndex.ids(List.of(pack)));
            try (var manager = new MultiPackResourceManager(PackType.SERVER_DATA, List.of(pack))) {
                first = WorldgenContentFingerprint.resources(manager);
            }
        }
        Files.writeString(file, "new");
        try (var contents = JarContents.ofPath(root);
             var manager = new MultiPackResourceManager(PackType.SERVER_DATA, List.of(pack(contents)))) {
            assertNotEquals(first, WorldgenContentFingerprint.resources(manager));
        }
    }

    private static JarContentsPackResources pack(JarContents contents) {
        return new JarContentsPackResources(new PackLocationInfo("identity-test-neo", Component.empty(),
                PackSource.WORLD, Optional.empty()), contents, "overlay");
    }
}
