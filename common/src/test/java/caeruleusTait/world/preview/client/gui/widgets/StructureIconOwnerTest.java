package caeruleusTait.world.preview.client.gui.widgets;

import caeruleusTait.world.preview.client.gui.StructureIconTextures;
import caeruleusTait.world.preview.client.gui.widgets.lists.StructuresList;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** Actual engine/entry lifetimes with fake GPU uploader/closer and real borrowed pixel images. */
class StructureIconOwnerTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static final class Uploads {
        final AtomicInteger uploaded = new AtomicInteger();
        final AtomicInteger closed = new AtomicInteger();
        boolean failNext;

        StructureIconTextures<DynamicTexture> owner() {
            return new StructureIconTextures<>((label, image) -> {
                if (failNext) {
                    failNext = false;
                    throw new IllegalStateException("fake upload failure");
                }
                uploaded.incrementAndGet();
                try {
                    return allocate(DynamicTexture.class);
                } catch (Exception failure) {
                    throw new AssertionError(failure);
                }
            }, texture -> closed.incrementAndGet());
        }
    }

    @Test
    void engineSharesStructurePlayerSpawnImagesAndClosesUniqueResourcesOnReloadAndClose() throws Exception {
        Uploads uploads = new Uploads();
        PreviewRenderEngine engine = new PreviewRenderEngine(null);
        try (NativeImage image = new NativeImage(19, 7, true)) {
            try {
                engine.reloadIconTextures(new NativeImage[]{image, image}, new ItemStack[2], image, image, uploads.owner());
                assertEquals(1, uploads.uploaded.get());
                var icons = icons(engine);
                assertSame(icons[0].texture(), icons[1].texture());
                assertSame(image, icons[0].img());
                assertEquals(19, icons[0].img().getWidth());
                engine.reloadIconTextures(new NativeImage[]{image}, new ItemStack[1], image, image, uploads.owner());
                assertEquals(2, uploads.uploaded.get(), "a reload owns a new GPU generation");
                assertEquals(1, uploads.closed.get());
                assertNotSame(icons[0].texture(), icons(engine)[0].texture());
            } finally {
                engine.close();
            }
            assertEquals(2, uploads.closed.get());
            image.setPixelRGBA(0, 0, 0xFFABCDEF);
            assertEquals(0xFFABCDEF, image.getPixelRGBA(0, 0), "engine must not close borrowed source pixels");
        }
    }

    @Test
    void engineSkipsOnlyNonemptyItemsAndPreservesBorrowedImageDimensions() throws Exception {
        Uploads uploads = new Uploads();
        PreviewRenderEngine engine = new PreviewRenderEngine(null);
        try (NativeImage itemImage = new NativeImage(23, 9, true);
             NativeImage emptyImage = new NativeImage(5, 17, true)) {
            try {
                engine.reloadIconTextures(new NativeImage[]{itemImage, emptyImage, emptyImage},
                        new ItemStack[]{new ItemStack(Items.STONE), new ItemStack(Items.AIR), null},
                        null, null, uploads.owner());
                var icons = icons(engine);
                assertNull(icons[0].texture());
                assertSame(itemImage, icons[0].img());
                assertEquals(23, icons[0].img().getWidth());
                assertEquals(9, icons[0].img().getHeight());
                assertNotNull(icons[1].texture(), "empty item still needs Finder-style fallback resources");
                assertSame(icons[1].texture(), icons[2].texture());
                assertEquals(1, uploads.uploaded.get());
            } finally {
                engine.close();
            }
            assertEquals(1, uploads.closed.get());
        }
    }

    @Test
    void failedEngineReloadClosesPreviousAndPartiallyUploadedGenerationAndCanRetry() throws Exception {
        AtomicInteger attempted = new AtomicInteger();
        AtomicInteger closed = new AtomicInteger();
        PreviewRenderEngine engine = new PreviewRenderEngine(null);
        try (NativeImage a = new NativeImage(8, 8, true);
             NativeImage b = new NativeImage(8, 8, true)) {
            try {
                engine.reloadIconTextures(new NativeImage[]{a}, new ItemStack[1], null, null,
                        fakeOwner(attempted, closed, -1));
                assertThrows(IllegalStateException.class, () -> engine.reloadIconTextures(
                        new NativeImage[]{a, b}, new ItemStack[2], null, null, fakeOwner(attempted, closed, 3)));
                assertEquals(2, closed.get(), "close both old generation and successful partial upload");
                assertEquals(0, icons(engine).length, "no partially initialized icon array may escape");
                assertNull(field(engine, "playerIcon"));
                assertNull(field(engine, "spawnIcon"));
                engine.reloadIconTextures(new NativeImage[]{b}, new ItemStack[1], null, null,
                        fakeOwner(attempted, closed, -1));
                assertNotNull(icons(engine)[0].texture());
            } finally {
                engine.close();
            }
            assertEquals(3, closed.get());
        }
    }

    @Test
    void retiringAnEntryDoesNotCloseItsPeersOrReplacementAndRetiredPickersCannotDrawIt() throws Exception {
        Uploads uploads = new Uploads();
        StructuresList list = allocate(StructuresList.class);
        var owner = uploads.owner();
        set(list, "iconTextures", owner);
        try (NativeImage image = new NativeImage(21, 6, true)) {
            var first = list.createEntry((short) 0, ResourceLocation.parse("test:first"), image, null, "First", true, true);
            var peer = list.createEntry((short) 1, ResourceLocation.parse("test:peer"), image, null, "Peer", false, true);
            // Container creates the replacement collection before retiring old entries.
            var replacement = list.createEntry((short) 2, ResourceLocation.parse("test:new"), image, null, "New", true, false);
            assertSame(first.iconTexture(), peer.iconTexture());
            assertSame(peer.iconTexture(), replacement.iconTexture());
            assertEquals(1, uploads.uploaded.get());
            assertEquals(21, replacement.iconWidth());
            assertEquals(6, replacement.iconHeight());
            assertTrue(first.show());
            assertFalse(peer.show());
            first.closeIconTexture();
            first.closeIconTexture();
            assertFalse(first.hasIconTexture());
            assertNull(first.iconTexture(), "retired finder/picker reference must not expose a live peer's handle");
            assertTrue(peer.hasIconTexture());
            assertEquals(0, uploads.closed.get());
            peer.closeIconTexture();
            assertTrue(replacement.hasIconTexture());
            assertEquals(0, uploads.closed.get());
            replacement.closeIconTexture();
            assertEquals(1, uploads.closed.get());
            assertFalse(replacement.hasIconTexture());
            owner.close();
            assertEquals(1, uploads.closed.get());
        } finally {
            owner.close();
        }
    }

    @Test
    void entryNonemptyItemsSkipUploadButAirRetainsFallbackAndMetadataFailureCannotStrandLease() throws Exception {
        Uploads uploads = new Uploads();
        StructuresList list = allocate(StructuresList.class);
        var owner = uploads.owner();
        set(list, "iconTextures", owner);
        try (NativeImage image = new NativeImage(9, 13, true)) {
            var item = list.createEntry((short) 0, ResourceLocation.parse("test:item"), image, Items.STONE, "Item", true, true);
            assertFalse(item.hasIconTexture());
            assertFalse(item.displayItem().isEmpty());
            assertEquals(0, uploads.uploaded.get());
            assertThrows(NullPointerException.class, () -> list.createEntry((short) 1, null, image, null, "Bad", true, true));
            assertEquals(0, uploads.uploaded.get(), "acquire happens after potentially failing metadata/widget construction");
            var empty = list.createEntry((short) 2, ResourceLocation.parse("test:air"), image, Items.AIR, "Air", true, true);
            assertTrue(empty.displayItem().isEmpty());
            assertTrue(empty.hasIconTexture(), "FinderSymbol must retain fallback for a nonnull empty item");
            assertEquals(1, uploads.uploaded.get());
            item.closeIconTexture();
            assertEquals(0, uploads.closed.get());
            empty.closeIconTexture();
            assertEquals(1, uploads.closed.get());
            uploads.failNext = true;
            assertThrows(IllegalStateException.class, () -> list.createEntry((short) 3,
                    ResourceLocation.parse("test:failure"), image, null, "Failure", true, true));
            var retry = list.createEntry((short) 4, ResourceLocation.parse("test:retry"), image, null, "Retry", true, true);
            assertTrue(retry.hasIconTexture());
            retry.closeIconTexture();
            assertEquals(2, uploads.closed.get());
        } finally {
            owner.close();
        }
    }

    @Test
    void factoryBatchFailureRetiresAllEntriesAndSuppressesEveryCleanupFailure() throws Exception {
        StructuresList list = allocate(StructuresList.class);
        AtomicInteger closes = new AtomicInteger();
        var owner = new StructureIconTextures<DynamicTexture>((label, image) -> {
            try {
                return allocate(DynamicTexture.class);
            } catch (Exception failure) {
                throw new AssertionError(failure);
            }
        }, texture -> {
            closes.incrementAndGet();
            throw new IllegalStateException("fake closer failure");
        });
        set(list, "iconTextures", owner);
        try (NativeImage a = new NativeImage(8, 8, true);
             NativeImage b = new NativeImage(8, 8, true)) {
            var first = list.createEntry((short) 2, ResourceLocation.parse("test:first"), a, null, "First", true, true);
            var second = list.createEntry((short) 1, ResourceLocation.parse("test:second"), b, null, "Second", true, true);
            var root = new IllegalArgumentException("batch creator failed");
            java.util.stream.Stream<StructuresList.StructureEntry> candidates = java.util.stream.Stream.concat(
                    java.util.stream.Stream.of(first, null, second),
                    java.util.stream.Stream.<StructuresList.StructureEntry>generate(() -> { throw root; }).limit(1));
            var method = Class.forName("caeruleusTait.world.preview.client.gui.screens.SidebarEntryFactory")
                    .getDeclaredMethod("collectStructureEntries", java.util.stream.Stream.class);
            method.setAccessible(true);
            var wrapped = assertThrows(java.lang.reflect.InvocationTargetException.class,
                    () -> method.invoke(null, candidates));
            assertSame(root, wrapped.getCause(), "cleanup must not replace the original construction failure");
            assertEquals(2, root.getSuppressed().length, "a failing closer must not abort cleanup of later entries");
            assertEquals(2, closes.get());
            assertFalse(first.hasIconTexture());
            assertFalse(second.hasIconTexture());
            first.closeIconTexture();
            second.closeIconTexture();
            owner.close();
            assertEquals(2, closes.get(), "failed cleanup still retires handles exactly once");
        } finally {
            owner.close();
        }
    }

    @Test
    void factoryBatchKeepsFilteringAndIdSortWithoutRetiringSuccessfulEntries() throws Exception {
        StructuresList list = allocate(StructuresList.class);
        Uploads uploads = new Uploads();
        var owner = uploads.owner();
        set(list, "iconTextures", owner);
        try (NativeImage image = new NativeImage(8, 8, true)) {
            var high = list.createEntry((short) 9, ResourceLocation.parse("test:high"), image, null, "High", true, true);
            var low = list.createEntry((short) 1, ResourceLocation.parse("test:low"), image, null, "Low", false, false);
            var method = Class.forName("caeruleusTait.world.preview.client.gui.screens.SidebarEntryFactory")
                    .getDeclaredMethod("collectStructureEntries", java.util.stream.Stream.class);
            method.setAccessible(true);
            var entries = (StructuresList.StructureEntry[]) method.invoke(null, java.util.stream.Stream.of(high, null, low));
            assertArrayEquals(new StructuresList.StructureEntry[]{low, high}, entries);
            assertTrue(low.hasIconTexture());
            assertTrue(high.hasIconTexture());
            assertEquals(0, uploads.closed.get());
            low.closeIconTexture();
            high.closeIconTexture();
            assertEquals(1, uploads.closed.get());
        } finally {
            owner.close();
        }
    }

    private static StructureIconTextures<DynamicTexture> fakeOwner(AtomicInteger attempts, AtomicInteger closed,
                                                                    int failureAt) {
        return new StructureIconTextures<>((label, image) -> {
            if (attempts.incrementAndGet() == failureAt) throw new IllegalStateException("fake upload failure");
            try {
                return allocate(DynamicTexture.class);
            } catch (Exception failure) {
                throw new AssertionError(failure);
            }
        }, texture -> closed.incrementAndGet());
    }

    private static PreviewRenderEngine.IconData[] icons(PreviewRenderEngine engine) throws Exception {
        return (PreviewRenderEngine.IconData[]) field(engine, "structureIcons");
    }

    private static Object field(Object instance, String name) throws Exception {
        Field field = instance.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(instance);
    }

    private static void set(Object instance, String name, Object value) throws Exception {
        Field field = instance.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(instance, value);
    }

    private static <T> T allocate(Class<T> type) throws Exception {
        Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return type.cast(((sun.misc.Unsafe) field.get(null)).allocateInstance(type));
    }
}
