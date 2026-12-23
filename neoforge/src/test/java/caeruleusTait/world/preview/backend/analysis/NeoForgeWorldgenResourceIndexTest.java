package caeruleusTait.world.preview.backend.analysis;

import net.minecraft.SharedConstants;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.packs.PackLocationInfo;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.repository.PackSource;
import net.minecraft.server.packs.resources.MultiPackResourceManager;
import net.minecraft.server.packs.metadata.pack.PackMetadataSection;
import net.neoforged.neoforge.resource.EmptyPackResources;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** Uses NeoForge 21.1's real metadata-only parent pack; mod data there is served through the
 * vanilla PathPackResources covered by the common directory-pack test. */
class NeoForgeWorldgenResourceIndexTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void neoForgeEmptyPackIsRecognisedAsContentFree() throws Exception {
        var metadata = new PackMetadataSection(Component.literal("identity-test-neo"),
                SharedConstants.getCurrentVersion().getPackVersion(PackType.SERVER_DATA), Optional.empty());
        var pack = new EmptyPackResources(new PackLocationInfo("identity-test-neo", Component.empty(),
                PackSource.WORLD, Optional.empty()), metadata);
        assertEquals(Set.of(), WorldgenResourceIndex.ids(List.of(pack)));
        try (var manager = new MultiPackResourceManager(PackType.SERVER_DATA, List.of(pack))) {
            assertEquals(64, WorldgenContentFingerprint.resources(manager).length(),
                    "the pack list is still part of the content revision");
        }
    }
}
