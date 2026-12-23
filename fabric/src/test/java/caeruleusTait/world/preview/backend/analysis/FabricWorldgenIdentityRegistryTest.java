package caeruleusTait.world.preview.backend.analysis;

import com.mojang.serialization.Codec;
import com.mojang.serialization.Lifecycle;
import net.fabricmc.fabric.api.event.registry.DynamicRegistries;
import net.fabricmc.fabric.impl.registry.sync.DynamicRegistriesImpl;
import net.minecraft.SharedConstants;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.Registry;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.RegistryDataLoader;
import net.minecraft.resources.RegistryValidator;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** Exercises the real Fabric public server catalogue, not the mod registration or game reload hooks. */
@Isolated("Temporarily adds an entry to the Fabric dynamic registry catalogue")
class FabricWorldgenIdentityRegistryTest {
    private static final ResourceKey<Registry<String>> KEY = ResourceKey.createRegistryKey(
            Identifier.parse("world_preview_identity_test:fabric_payload"));

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void publicFabricCatalogueKeepsNormalCachingAndDetectsSameKeyPayloadChanges() throws ReflectiveOperationException {
        Registry<String> first = registry("first");
        Registry<String> same = registry(new String("first"));
        Registry<String> changed = registry("second");
        var before = DynamicRegistries.getDynamicRegistries();
        assertFalse(before.stream().anyMatch(data -> data.key().equals(KEY)));
        assertEquals("No payload codec for " + KEY.identifier(),
                assertThrows(IllegalStateException.class, () -> digest(first)).getMessage());

        // The pinned Fabric API registers with a boolean constructor that 26.1.2
        // replaced with RegistryValidator. Install a real 26.1.2 entry in the same
        // server catalogue, so production still has to discover the public codec.
        var entry = new RegistryDataLoader.RegistryData<>(KEY, Codec.STRING, RegistryValidator.none());
        var catalogue = mutableServerCatalogue();
        catalogue.add(entry);
        try {
            assertSame(entry, DynamicRegistries.getDynamicRegistries().stream()
                    .filter(data -> data.key().equals(KEY)).findFirst().orElseThrow());
            assertNotSame(first, same);
            String revision = digest(first);
            assertEquals(revision, digest(same));
            assertEquals(first.keySet(), changed.keySet());
            assertNotEquals(revision, digest(changed));
            assertEquals(64, revision.length(), "supported Fabric registries retain reusable content digests");
        } finally {
            catalogue.removeIf(data -> data == entry);
        }
        assertEquals(before, DynamicRegistries.getDynamicRegistries());
    }

    @SuppressWarnings("unchecked")
    private static List<RegistryDataLoader.RegistryData<?>> mutableServerCatalogue() throws ReflectiveOperationException {
        var field = DynamicRegistriesImpl.class.getDeclaredField("DYNAMIC_REGISTRIES");
        field.setAccessible(true);
        return (List<RegistryDataLoader.RegistryData<?>>) field.get(null);
    }

    private static Registry<String> registry(String payload) {
        var registry = new MappedRegistry<>(KEY, Lifecycle.stable());
        Registry.register(registry, "world_preview_identity_test:entry", payload);
        return registry.freeze();
    }

    private static String digest(Registry<String> registry) {
        HolderLookup.Provider provider = HolderLookup.Provider.create(Stream.of(registry));
        return WorldgenContentFingerprint.registries(List.of(registry), provider);
    }
}
