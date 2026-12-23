package caeruleusTait.world.preview.backend.analysis;

import caeruleusTait.world.preview.backend.runtime.PreviewRuntimeInputs;
import caeruleusTait.world.preview.backend.runtime.UserPackSnapshot;
import net.minecraft.SharedConstants;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.RegistryLayer;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.presets.WorldPresets;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class PreviewRuntimeContextTest {
    @TempDir Path source;

    @BeforeAll static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test void sameAndDifferentSeedContextsBorrowExactlyThePreparedRevisionWithoutReadingTheSource() throws Exception {
        Path file = Files.writeString(source.resolve("pack.zip"), "old");
        var stem = VanillaRegistries.createLookup().lookupOrThrow(Registries.WORLD_PRESET)
                .getOrThrow(WorldPresets.NORMAL).value().overworld().orElseThrow();
        var snapshot = UserPackSnapshot.capture(source);
        Path staging = snapshot.directory();
        var inputs = new PreviewRuntimeInputs(snapshot);
        try (snapshot) {
            var options = new WorldOptions(42, true, false);
            try (var parent = new WorldgenContext(options, stem, RegistryLayer.createRegistryAccess(),
                    WorldDataConfiguration.DEFAULT, Proxy.NO_PROXY, source, null, null, inputs)) {
                Files.delete(file);
                Files.delete(source);
                try (var same = parent.createSeedContext(42, stem); var different = parent.createSeedContext(43, stem)) {
                    assertSame(inputs, same.runtimeInputs());
                    assertSame(inputs, different.runtimeInputs());
                    assertEquals(42, same.seed());
                    assertEquals(43, different.seed());
                    snapshot.close();
                    parent.close();
                    assertEquals("old", Files.readString(staging.resolve("pack.zip")));
                }
            }
            assertFalse(Files.exists(staging));
        }
    }
}
