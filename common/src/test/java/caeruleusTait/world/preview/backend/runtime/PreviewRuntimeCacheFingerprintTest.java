// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.runtime;

import net.minecraft.SharedConstants;
import net.minecraft.core.LayeredRegistryAccess;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.RegistryLayer;
import net.minecraft.world.flag.FeatureFlagSet;
import net.minecraft.world.flag.FeatureFlags;
import net.minecraft.world.level.DataPackConfig;
import net.minecraft.world.level.WorldDataConfiguration;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The runtime cache only pays off if its fingerprint is both stable (an
 * untouched datapack set must hit) and sensitive (any change the reload would
 * see must miss).  The build itself needs a full resource reload and is not
 * exercised here; the key is.
 */
class PreviewRuntimeCacheFingerprintTest {

    @TempDir
    Path dataPacks;

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static LayeredRegistryAccess<RegistryLayer> registries() {
        return RegistryLayer.createRegistryAccess();
    }

    private static WorldDataConfiguration config(List<String> enabled) {
        return new WorldDataConfiguration(new DataPackConfig(enabled, List.of()), FeatureFlags.DEFAULT_FLAGS);
    }

    private String fingerprint(Path dir, WorldDataConfiguration config) {
        return PreviewRuntimeCache.fingerprint(dir, config, registries());
    }

    private Path pack(String name, String content) throws IOException {
        final Path file = dataPacks.resolve(name);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
        return file;
    }

    @Test
    void unchangedInputsProduceTheSameFingerprint() throws IOException {
        pack("pack_a/data/test.json", "{\"a\":1}");
        pack("pack_a/pack.mcmeta", "{}");
        final WorldDataConfiguration config = config(List.of("vanilla", "file/pack_a"));

        assertEquals(fingerprint(dataPacks, config), fingerprint(dataPacks, config));
        assertEquals(fingerprint(dataPacks, config), fingerprint(dataPacks, config(List.of("vanilla", "file/pack_a"))));
    }

    @Test
    void samePathSizeAndMtimeButDifferentBytesMiss() throws IOException {
        Path file = pack("pack_a/data/test.json", "{\"a\":1}");
        var config = config(List.of("vanilla", "file/pack_a"));
        FileTime originalTime = Files.getLastModifiedTime(file);
        long size = Files.size(file);
        String before = fingerprint(dataPacks, config);
        Files.writeString(file, "{\"a\":2}");
        Files.setLastModifiedTime(file, originalTime);
        assertEquals(size, Files.size(file));
        assertEquals(originalTime, Files.getLastModifiedTime(file));
        assertNotEquals(before, fingerprint(dataPacks, config));
    }

    @Test
    void frozenBytesAndKeyAgreeEvenAfterSourceChanges() throws IOException {
        Path file = pack("pack_a/data/test.json", "old");
        var config = config(List.of("vanilla", "file/pack_a"));
        try (var snapshot = UserPackSnapshot.capture(dataPacks)) {
            var input = new PreviewRuntimeInputs(snapshot).withSelection(List.of("vanilla", "file/pack_a"));
            String key = PreviewRuntimeCache.fingerprintForInputs(input, config, registries());
            Files.writeString(file, "new");
            Files.setLastModifiedTime(file, FileTime.fromMillis(1_700_000_000_000L));
            Path target = Files.createTempDirectory(dataPacks, "runtime");
            PreviewRuntimeCache.copyFrozenPacks(input.sourceDirectory(), target);
            assertEquals("old", Files.readString(target.resolve("pack_a/data/test.json")));
            assertEquals(key, PreviewRuntimeCache.fingerprintForInputs(input, config, registries()));
            assertNotEquals(key, PreviewRuntimeCache.fingerprintForInputs(
                    input.withSelection(List.of("file/pack_a", "vanilla")), config, registries()));
            assertThrows(IOException.class, () -> PreviewRuntimeCache.copyFrozenPacks(input.sourceDirectory(), target));
        }
    }

    @Test
    void touchingTimestampDoesNotInvalidateAndMissingSourceFails() throws IOException {
        Path file = pack("pack_a/data/test.json", "stable");
        var config = config(List.of("vanilla", "file/pack_a"));
        String before = fingerprint(dataPacks, config);
        Files.setLastModifiedTime(file, FileTime.fromMillis(1_700_000_000_000L));
        assertEquals(before, fingerprint(dataPacks, config));
        assertThrows(java.io.UncheckedIOException.class, () -> fingerprint(dataPacks.resolve("missing"), config));
    }

    @Test
    void sourceLinksAreRejectedBeforeCopying() throws IOException {
        Path target = pack("pack_a/data/real.json", "fixture");
        Path link = dataPacks.resolve("pack_a/data/link.json");
        try { Files.createSymbolicLink(link, target); }
        catch (UnsupportedOperationException | IOException e) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "symlinks unavailable: " + e);
        }
        assertThrows(IOException.class, () -> UserPackSnapshot.capture(dataPacks));
    }

    @Test
    void privateResourcesCloseOnlyAfterLastBorrowerAndBeforeDirectoryDeletion() throws IOException {
        try (var snapshot = UserPackSnapshot.capture(dataPacks)) {
            var releases = new java.util.ArrayList<String>();
            snapshot.own(() -> releases.add(Files.isDirectory(snapshot.directory()) ? "pack" : "deleted early"));
            snapshot.own(() -> releases.add("manager"));
            try (var first = snapshot.retain(); var second = snapshot.retain()) {
                snapshot.close();
                first.close();
                assertTrue(releases.isEmpty());
                assertTrue(Files.isDirectory(snapshot.directory()));
            }
            assertEquals(List.of("manager", "pack"), releases);
            assertFalse(Files.exists(snapshot.directory()));
            assertThrows(IllegalStateException.class, snapshot::retain);
        }
    }

    @Test
    void addingOrRemovingAPackMisses() throws IOException {
        pack("pack_a/data/test.json", "{}");
        final String one = fingerprint(dataPacks, config(List.of("vanilla", "file/pack_a")));

        pack("pack_b/data/test.json", "{}");
        final String two = fingerprint(dataPacks, config(List.of("vanilla", "file/pack_a")));
        assertNotEquals(one, two, "a new datapack must rebuild");

        assertNotEquals(two, fingerprint(dataPacks, config(List.of("vanilla"))), "removing it from the selection must rebuild");
    }

    @Test
    void packSelectionAndFeatureFlagsArePartOfTheKey() throws IOException {
        pack("pack_a/data/test.json", "{}");
        final String plain = fingerprint(dataPacks, config(List.of("vanilla", "file/pack_a")));

        assertNotEquals(plain, fingerprint(dataPacks, config(List.of("vanilla"))), "enabled list change must rebuild");

        final WorldDataConfiguration experimental = new WorldDataConfiguration(
                new DataPackConfig(List.of("vanilla", "file/pack_a"), List.of()),
                FeatureFlagSet.of(FeatureFlags.VANILLA, FeatureFlags.REDSTONE_EXPERIMENTS)
        );
        assertNotEquals(plain, fingerprint(dataPacks, experimental), "feature flag change must rebuild");
    }

    @Test
    void missingDatapackDirIsStableAndDistinct() {
        assertEquals(fingerprint(null, config(List.of("vanilla"))), fingerprint(null, config(List.of("vanilla"))));
        assertNotEquals(fingerprint(null, config(List.of("vanilla"))), fingerprint(dataPacks, config(List.of("vanilla"))));
    }
}
