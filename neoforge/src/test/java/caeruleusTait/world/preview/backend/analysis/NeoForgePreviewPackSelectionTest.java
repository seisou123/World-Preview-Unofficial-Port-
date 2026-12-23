package caeruleusTait.world.preview.backend.analysis;

import caeruleusTait.world.preview.backend.runtime.PreviewPackRepository;
import caeruleusTait.world.preview.backend.runtime.PreviewRuntimeInputs;
import caeruleusTait.world.preview.backend.runtime.UserPackSnapshot;
import net.minecraft.SharedConstants;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.packs.PackLocationInfo;
import net.minecraft.server.packs.PackResources;
import net.minecraft.server.packs.PackSelectionConfig;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.PathPackResources;
import net.minecraft.server.packs.repository.Pack;
import net.minecraft.server.packs.repository.PackCompatibility;
import net.minecraft.server.packs.repository.PackSource;
import net.minecraft.server.packs.resources.MultiPackResourceManager;
import net.minecraft.world.flag.FeatureFlags;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class NeoForgePreviewPackSelectionTest {
    @TempDir Path temp;

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void selectionRetainsHiddenChildAndOrderWithoutClosingBorrowedDelegates() throws IOException {
        var resourceCloses = new AtomicInteger();
        var parentResource = layer("fixture_parent", "parent", resourceCloses);
        var childResource = layer("fixture_child", "hidden child", resourceCloses);
        var child = pack("fixture_child", true, childResource);
        var parent = pack("fixture_parent", false, parentResource)
                .withChildren(List.of(child));

        try (var snapshot = UserPackSnapshot.capture(null)) {
            var inputs = new PreviewRuntimeInputs(snapshot, List.of(parent));
            var repo = PreviewPackRepository.create(inputs, inputs.builtins());
            repo.reload();
            repo.setSelected(List.of(parent.getId()));
            assertEquals(List.of(parent.getId()), List.copyOf(repo.getSelectedIds()), "Neo's public IDs omit hidden packs");
            assertEquals(List.of(parent.getId(), child.getId()), repo.getSelectedPacks().stream().map(Pack::getId).toList());

            var opened = repo.openAllSelected();
            assertEquals(2, opened.size());
            assertSame(parentResource, assertInstanceOf(PreviewPackRepository.ResourceView.class, opened.get(0)).indexedDelegate());
            assertSame(childResource, assertInstanceOf(PreviewPackRepository.ResourceView.class, opened.get(1)).indexedDelegate());
            var id = ResourceLocation.parse("wp_pack_reload:custom/ordered.txt");
            try (var manager = new MultiPackResourceManager(PackType.SERVER_DATA, opened)) {
                var packIds = new ArrayList<String>();
                var contents = new ArrayList<String>();
                for (var resource : manager.getResourceStack(id)) {
                    packIds.add(resource.sourcePackId());
                    try (var stream = resource.open()) {
                        contents.add(new String(stream.readAllBytes(), StandardCharsets.UTF_8));
                    }
                }
                assertEquals(List.of("fixture_parent", "fixture_child"), packIds);
                assertEquals(List.of("parent", "hidden child"), contents);
            }
            for (var pack : opened) {
                var view = assertInstanceOf(PreviewPackRepository.ResourceView.class, pack);
                assertThrows(IOException.class, view::indexedDelegate, "a manager-close retires only the view");
            }
        }
        assertEquals(0, resourceCloses.get(), "manager and snapshot must not close borrowed resources");
    }

    private PathPackResources layer(String id, String contents, AtomicInteger closes) throws IOException {
        Path root = Files.createDirectory(temp.resolve(id));
        Path payload = root.resolve("data/wp_pack_reload/custom/ordered.txt");
        Files.createDirectories(payload.getParent());
        Files.writeString(payload, contents);
        return new PathPackResources(location(id), root) {
            @Override public void close() { closes.incrementAndGet(); }
        };
    }

    private static Pack pack(String id, boolean hidden, PackResources layer) {
        var metadata = new Pack.Metadata(Component.literal(id), PackCompatibility.COMPATIBLE,
                FeatureFlags.VANILLA_SET, List.of(), hidden);
        return new Pack(location(id), new Pack.ResourcesSupplier() {
            @Override public PackResources openPrimary(PackLocationInfo ignored) {
                throw new AssertionError("the preview repository must keep native Pack metadata");
            }

            @Override public PackResources openFull(PackLocationInfo ignored, Pack.Metadata selected) {
                // NeoForge's withChildren copies child metadata when marking it hidden.
                assertEquals(metadata, selected);
                return layer;
            }
        }, metadata, new PackSelectionConfig(false, Pack.Position.TOP, false));
    }

    private static PackLocationInfo location(String id) {
        return new PackLocationInfo(id, Component.literal(id), PackSource.BUILT_IN, Optional.empty());
    }
}
