package caeruleusTait.world.preview.backend.analysis;

import caeruleusTait.world.preview.testing.MinecraftBootstrapExtension;
import com.mojang.serialization.Codec;
import com.mojang.serialization.Lifecycle;
import net.fabricmc.fabric.api.event.registry.DynamicRegistries;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.Registry;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Real Fabric public server catalogue. Headless tests use unsynced registration: registerSynced
 * requires loader access-widener transforms of vanilla's final synchronization fields.
 * Lossy network-vs-server codec selection is covered separately by the common catalogue model.
 */
@ExtendWith(MinecraftBootstrapExtension.class)
class FabricWorldgenIdentityRegistryTest {
    private static final ResourceKey<Registry<String>> KEY = ResourceKey.createRegistryKey(
            new ResourceLocation("world_preview_identity_test:fabric_payload"));

    @BeforeAll
    static void registerDynamicRegistry() {
        DynamicRegistries.register(KEY, Codec.STRING);
    }

    @Test
    void publicFabricCatalogueKeepsNormalCachingAndDetectsSameKeyPayloadChanges() {
        Registry<String> first = registry("first");
        Registry<String> same = registry(new String("first"));
        Registry<String> changed = registry("second");
        assertNotSame(first, same);
        String revision = digest(first);
        assertEquals(revision, digest(same));
        assertEquals(first.keySet(), changed.keySet());
        assertNotEquals(revision, digest(changed));
        assertEquals(64, revision.length(), "supported Fabric registries retain reusable content digests");
        assertTrue(DynamicRegistries.getDynamicRegistries().stream().anyMatch(data -> data.key().equals(KEY)));
    }

    private static Registry<String> registry(String payload) {
        var registry = new MappedRegistry<>(KEY, Lifecycle.stable());
        Registry.register(registry, "world_preview_identity_test:entry", payload);
        return registry.freeze();
    }

    private static String digest(Registry<String> registry) {
        HolderLookup.Provider provider = HolderLookup.Provider.create(Stream.of(registry.asLookup()));
        return WorldgenContentFingerprint.registries(List.of(registry.asLookup()), provider);
    }
}
