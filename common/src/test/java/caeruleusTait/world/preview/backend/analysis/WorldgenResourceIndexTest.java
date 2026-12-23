package caeruleusTait.world.preview.backend.analysis;

import caeruleusTait.world.preview.backend.runtime.PreviewPackRepository;
import caeruleusTait.world.preview.backend.runtime.PreviewRuntimeInputs;
import caeruleusTait.world.preview.backend.runtime.UserPackSnapshot;
import com.google.gson.JsonObject;
import com.mojang.serialization.JsonOps;

import net.minecraft.SharedConstants;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.packs.FilePackResources;
import net.minecraft.server.packs.OverlayedPackResources;
import net.minecraft.server.packs.PackLocationInfo;
import net.minecraft.server.packs.PackResources;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.PathPackResources;
import net.minecraft.server.packs.repository.Pack;
import net.minecraft.server.packs.repository.PackCompatibility;
import net.minecraft.server.packs.repository.PackSource;
import net.minecraft.server.packs.metadata.pack.PackMetadataSection;
import net.minecraft.server.packs.resources.MultiPackResourceManager;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.util.InclusiveRange;
import net.minecraft.world.flag.FeatureFlags;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/** Real official directory/zip/overlay implementations, not a memory-pack-only oracle. */
class WorldgenResourceIndexTest {
    @TempDir Path temp;

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void directoryPackIndexesArbitraryRootsAndRootLevelFiles() throws IOException {
        Path root = temp.resolve("directory");
        file(root, "data/example_mod/arbitrary_injector/deep/payload.json", "first");
        file(root, "data/example_mod/root-level.bin", "binary");
        file(root, "data/example_mod/structure/custom.nbt", "structure");
        file(root, "assets/example_mod/irrelevant.json", "client-only");
        var pack = pathPack("same-pack", root);
        Set<Identifier> expected = Set.of(id("arbitrary_injector/deep/payload.json"),
                id("root-level.bin"), id("structure/custom.nbt"));
        assertEquals(expected, WorldgenResourceIndex.ids(List.of(pack)));
        String first = digest(pack);
        file(root, "data/example_mod/arbitrary_injector/deep/payload.json", "other");
        assertNotEquals(first, digest(pathPack("same-pack", root)), "unknown mod-defined roots must affect revision");
        Path copy = temp.resolve("copy");
        file(copy, "data/example_mod/arbitrary_injector/deep/payload.json", "other");
        file(copy, "data/example_mod/root-level.bin", "binary");
        file(copy, "data/example_mod/structure/custom.nbt", "structure");
        assertEquals(digest(pathPack("same-pack", root)), digest(pathPack("same-pack", copy)),
                "physical directory identities and client assets must not affect server data");
    }

    @Test
    void officialZipPackIndexesAllServerEntriesAndMatchesDirectoryPayload() throws IOException {
        Path root = temp.resolve("directory");
        file(root, "data/example_mod/custom_root/a.json", "payload");
        file(root, "data/example_mod/root.dat", "bytes");
        Path archive = temp.resolve("pack.zip");
        try (var zip = new ZipOutputStream(Files.newOutputStream(archive))) {
            for (String path : List.of("data/example_mod/custom_root/a.json", "data/example_mod/root.dat")) {
                zip.putNextEntry(new ZipEntry(path));
                zip.write(Files.readAllBytes(root.resolve(path)));
                zip.closeEntry();
            }
            zip.putNextEntry(new ZipEntry("assets/example_mod/ignored.txt"));
            zip.write("ignored".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        var metadata = new Pack.Metadata(Component.empty(), PackCompatibility.COMPATIBLE,
                FeatureFlags.DEFAULT_FLAGS, List.of());
        PackResources zipped;
        try (var stream = new FilePackResources.FileResourcesSupplier(archive)
                .openResources(location("same-pack"), metadata)) {
            zipped = stream.findFirst().orElseThrow();
        }
        assertEquals(Set.of(id("custom_root/a.json"), id("root.dat")), WorldgenResourceIndex.ids(List.of(zipped)));
        assertEquals(digest(pathPack("same-pack", root)), digest(zipped));
    }

    @Test
    void addressableAmbiguousZipEntriesFailClosedRatherThanDisappearingFromRevision() throws IOException {
        int index = 0;
        for (String path : List.of("custom//payload.json", "custom/./payload.json", "custom/../payload.json",
                "/absolute-looking.json")) {
            Path archive = temp.resolve("ambiguous-" + index++ + ".zip");
            zip(archive, Map.of("data/example_mod/" + path, "literal-payload"));
            try (var resources = manager(zipPack(archive.toFile()))) {
                Identifier id = Identifier.tryBuild("example_mod", path);
                assertNotNull(id, "official Identifier accepts these characters/segments");
                assertEquals("literal-payload", read(resources, id), "official ZIP resource is actually addressable");
                assertThrows(IOException.class, () -> WorldgenContentFingerprint.resources(resources), path);
            }
        }
    }

    @Test
    void borrowedZipHandleRemainsOpenAndTracksManagerArchiveNotItsRetargetedPath() throws IOException {
        Path firstArchive = temp.resolve("first.zip");
        Path replacementArchive = temp.resolve("replacement.zip");
        zip(firstArchive, Map.of("data/example_mod/old_only/payload.json", "old-payload"));
        zip(replacementArchive, Map.of("data/example_mod/new_only/payload.json", "new-payload"));
        RetargetableFile file = new RetargetableFile(firstArchive);
        var oldId = id("old_only/payload.json");
        var newId = id("new_only/payload.json");
        // Model path replacement portably: JDK ZipFile captures getPath at first open,
        // while future opens of the same File now select a distinct real archive. This
        // exercises Windows too, without mutating locked archives or private JVM fields.
        try (var resources = manager(zipPack(file))) {
            assertEquals("old-payload", read(resources, oldId)); // Open the official shared handle.
            String original = WorldgenContentFingerprint.resources(resources);
            assertEquals("old-payload", read(resources, oldId), "index must not close its borrowed ZIP handle");
            file.retarget(replacementArchive);
            assertEquals(Set.of(oldId), candidateIds(resources),
                    "candidate IDs must come from the same old handle as manager payloads");
            assertEquals(original, WorldgenContentFingerprint.resources(resources));
            assertEquals("old-payload", read(resources, oldId));
            assertTrue(resources.getResource(newId).isEmpty());
        }
        try (var resources = manager(zipPack(file))) {
            assertEquals(Set.of(newId), candidateIds(resources));
            assertEquals("new-payload", read(resources, newId), "a newly opened manager sees the replacement archive");
            assertTrue(resources.getResource(oldId).isEmpty());
        }
    }

    @Test
    void resourceManagerDelegateCyclesFailWithIOExceptionRatherThanStackOverflow() {
        var delegates = new WorldgenResourceIndex.ManagerDelegate[2];
        for (int i = 0; i < delegates.length; ++i) {
            int other = 1 - i;
            delegates[i] = (WorldgenResourceIndex.ManagerDelegate) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] {WorldgenResourceIndex.ManagerDelegate.class},
                    (proxy, method, args) -> {
                        if (method.getName().equals("indexedDelegate")) return delegates[other];
                        // The guard must use identity, not user-provided hashCode/equals.
                        throw new AssertionError("Unexpected delegate method " + method.getName());
                    });
        }
        assertThrows(IOException.class, () -> WorldgenResourceIndex.requireAuthoritativeManager(delegates[0]));
        assertThrows(IOException.class, () -> WorldgenContentFingerprint.resources(delegates[0]));
    }

    @Test
    void overlayResolutionUsesActivePayloadRatherThanHiddenBaseBytes() throws IOException {
        Path base = temp.resolve("base");
        Path overlay = temp.resolve("overlay");
        file(base, "data/example_mod/custom/a.json", "base-old");
        file(base, "data/example_mod/base_only/b.json", "base-only");
        file(overlay, "data/example_mod/custom/a.json", "overlay");
        file(overlay, "data/example_mod/overlay_only/c.json", "overlay-only");
        assertEquals(Set.of(id("custom/a.json"), id("base_only/b.json"), id("overlay_only/c.json")),
                WorldgenResourceIndex.ids(List.of(overlay(base, overlay))));
        String first = digest(overlay(base, overlay));
        file(base, "data/example_mod/custom/a.json", "base-new");
        assertEquals(first, digest(overlay(base, overlay)), "overridden base resource must not masquerade as active payload");
        file(overlay, "data/example_mod/custom/a.json", "overlay-new");
        assertNotEquals(first, digest(overlay(base, overlay)));
    }

    @Test
    void managerFiltersAreAppliedAfterCandidateDiscovery() throws IOException {
        Path low = temp.resolve("low");
        Path high = temp.resolve("high");
        file(low, "data/example_mod/hidden/a.json", "hidden-old");
        file(low, "data/example_mod/visible/b.json", "visible");
        file(high, "pack.mcmeta", "{\"filter\":{\"block\":[{\"namespace\":\"example_mod\",\"path\":\"hidden/.*\"}]}}");
        try (var resources = manager(pathPack("low", low), pathPack("high", high))) {
            assertTrue(resources.getResourceStack(id("hidden/a.json")).isEmpty());
            assertFalse(resources.getResourceStack(id("visible/b.json")).isEmpty());
        }
        String first = digest(pathPack("low", low), pathPack("high", high));
        file(low, "data/example_mod/hidden/a.json", "hidden-new");
        assertEquals(first, digest(pathPack("low", low), pathPack("high", high)));
        file(low, "data/example_mod/visible/b.json", "changed");
        assertNotEquals(first, digest(pathPack("low", low), pathPack("high", high)));
    }

    @Test
    void completeLowToHighPriorityStackRetainsMergedInputs() throws IOException {
        Path low = temp.resolve("low");
        Path high = temp.resolve("high");
        file(low, "data/example_mod/tags/worldgen/biome/merged.json", "{\"values\":[]}");
        file(high, "data/example_mod/tags/worldgen/biome/merged.json", "{\"replace\":false,\"values\":[]}");
        try (var resources = manager(pathPack("low", low), pathPack("high", high))) {
            assertEquals(List.of("low", "high"), resources.getResourceStack(id("tags/worldgen/biome/merged.json"))
                    .stream().map(resource -> resource.sourcePackId()).toList());
        }
        String first = digest(pathPack("low", low), pathPack("high", high));
        assertNotEquals(first, digest(pathPack("high", high), pathPack("low", low)));
        file(low, "data/example_mod/tags/worldgen/biome/merged.json", "{\"values\":[\"example_mod:changed\"]}");
        assertNotEquals(first, digest(pathPack("low", low), pathPack("high", high)));
    }

    @Test
    void unrecognisedPackSubclassAndCustomManagerFailClosed() throws IOException {
        Path root = temp.resolve("custom");
        file(root, "data/example_mod/custom/payload.json", "payload");
        PathPackResources custom = new PathPackResources(location("custom"), root) {};
        assertThrows(IOException.class, () -> WorldgenResourceIndex.ids(List.of(custom)),
                "unknown subclasses may override listing/getResource behavior");
        try (var customManager = new MultiPackResourceManager(PackType.SERVER_DATA,
                List.of(pathPack("plain", root))) {}) {
            assertThrows(IOException.class, () -> WorldgenContentFingerprint.resources(customManager));
        }
    }

    @Test
    void snapshotZipViewIndexesActiveContentsUntilTheLastLeaseCloses() throws IOException {
        Path source = Files.createDirectory(temp.resolve("source"));
        Path archive = source.resolve("pack.zip");
        String path = "arbitrary_mod_root/deep/payload.json";
        Identifier payload = id(path);
        var format = SharedConstants.getCurrentVersion().packVersion(PackType.SERVER_DATA);
        var metadataType = PackMetadataSection.forPackType(PackType.SERVER_DATA);
        var metadata = new JsonObject();
        metadata.add(metadataType.name(), metadataType.codec().encodeStart(JsonOps.INSTANCE,
                new PackMetadataSection(Component.literal("Snapshot test pack"), new InclusiveRange<>(format)))
                .getOrThrow());
        zip(archive, Map.of("pack.mcmeta", metadata.toString(), "data/example_mod/" + path, "old"));

        try (var snapshot = UserPackSnapshot.capture(source);
             var lease = snapshot.retain();
             var resources = snapshotZipManager(snapshot)) {
            assertEquals(Set.of(payload), candidateIds(resources));
            String original = WorldgenContentFingerprint.resources(resources);
            try (var identical = UserPackSnapshot.capture(source);
                 var identicalResources = snapshotZipManager(identical)) {
                assertNotEquals(snapshot.directory(), identical.directory());
                assertEquals(original, WorldgenContentFingerprint.resources(identicalResources));
            }

            zip(archive, Map.of("pack.mcmeta", metadata.toString(), "data/example_mod/" + path, "new"));
            try (var updated = UserPackSnapshot.capture(source);
                 var updatedResources = snapshotZipManager(updated)) {
                assertEquals(Set.of(payload), candidateIds(updatedResources));
                assertEquals("new", read(updatedResources, payload));
                assertNotEquals(original, WorldgenContentFingerprint.resources(updatedResources));
            }

            snapshot.close();
            assertEquals("old", read(resources, payload), "the active lease keeps the old ZIP alive");
            assertEquals(original, WorldgenContentFingerprint.resources(resources));
            lease.close();
            assertThrows(IOException.class, () -> candidateIds(resources));
            assertThrows(IOException.class, () -> WorldgenContentFingerprint.resources(resources));
        }
    }

    private static MultiPackResourceManager snapshotZipManager(UserPackSnapshot snapshot) {
        var inputs = new PreviewRuntimeInputs(snapshot, List.of());
        var repository = PreviewPackRepository.create(inputs, inputs.builtins());
        repository.reload();
        repository.setSelected(List.of("file/pack.zip"));
        var packs = repository.openAllSelected();
        assertEquals(1, packs.size(), "the official repository must find the snapshot ZIP");
        assertEquals(PreviewPackRepository.ResourceView.class, packs.getFirst().getClass());
        return new MultiPackResourceManager(PackType.SERVER_DATA, packs);
    }

    private static Set<Identifier> candidateIds(ResourceManager resources) throws IOException {
        try (var packs = resources.listPacks()) {
            return WorldgenResourceIndex.ids(packs.toList());
        }
    }

    private static PackResources zipPack(File archive) {
        var metadata = new Pack.Metadata(Component.empty(), PackCompatibility.COMPATIBLE,
                FeatureFlags.DEFAULT_FLAGS, List.of());
        try (var packs = new FilePackResources.FileResourcesSupplier(archive)
                .openResources(location("same-pack"), metadata)) {
            return packs.findFirst().orElseThrow();
        }
    }

    private static void zip(Path archive, Map<String, String> contents) throws IOException {
        try (var zip = new ZipOutputStream(Files.newOutputStream(archive))) {
            for (var entry : contents.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
    }

    private static String read(ResourceManager resources, Identifier id) throws IOException {
        try (var input = resources.getResource(id).orElseThrow().open()) {
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static final class RetargetableFile extends File {
        private String target;
        private RetargetableFile(Path path) {
            super(path.toString());
            target = path.toString();
        }
        private void retarget(Path path) { target = path.toString(); }
        @Override public String getPath() { return target; }
    }

    private static OverlayedPackResources overlay(Path base, Path overlay) {
        return new OverlayedPackResources(pathPack("same-pack", base), List.of(pathPack("same-pack", overlay)));
    }

    private static String digest(PackResources... packs) throws IOException {
        try (var resources = manager(packs)) {
            return WorldgenContentFingerprint.resources(resources);
        }
    }

    private static MultiPackResourceManager manager(PackResources... packs) {
        return new MultiPackResourceManager(PackType.SERVER_DATA, List.of(packs));
    }

    private static PathPackResources pathPack(String name, Path root) {
        return new PathPackResources(location(name), root);
    }

    private static PackLocationInfo location(String name) {
        return new PackLocationInfo(name, Component.literal(name), PackSource.WORLD, Optional.empty());
    }

    private static Identifier id(String path) { return Identifier.fromNamespaceAndPath("example_mod", path); }

    private static void file(Path root, String path, String payload) throws IOException {
        Path file = root.resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, payload);
    }
}
