package caeruleusTait.world.preview.client.gui.widgets;

import caeruleusTait.world.preview.RenderSettings;
import caeruleusTait.world.preview.WorldPreviewConfig;
import caeruleusTait.world.preview.backend.storage.PreviewSection;
import caeruleusTait.world.preview.client.gui.PreviewDisplayDataProvider;
import caeruleusTait.world.preview.client.gui.StructureIconTextures;
import caeruleusTait.world.preview.client.gui.screens.PreviewContainer;
import caeruleusTait.world.preview.client.gui.widgets.lists.StructurePickList;
import caeruleusTait.world.preview.client.gui.widgets.lists.StructuresList;
import caeruleusTait.world.preview.domain.preview.accuracy.ViewportMapping;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import caeruleusTait.world.preview.testing.MinecraftBootstrapExtension;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** Real close entry points and renderer dispatch, without a GPU/font/window. */
@ExtendWith(MinecraftBootstrapExtension.class)
class StructureIconLifecycleTest {

    @Test
    void containerRetiresEveryOldEntryAndPreservesFirstCloseFailure() throws Exception {
        var firstFailure = new IllegalStateException("first unique texture close");
        var secondFailure = new AssertionError("second unique texture close");
        AtomicInteger closes = new AtomicInteger();
        var owner = owner(texture -> {
            if (closes.incrementAndGet() == 1) throw firstFailure;
            throw secondFailure;
        });
        RecordingStructuresList list = list(owner);
        try (NativeImage a = new NativeImage(8, 8, true);
             NativeImage b = new NativeImage(8, 8, true)) {
            var first = entry(list, (short) 0, a, null);
            var shared = entry(list, (short) 1, a, null);
            var second = entry(list, (short) 2, b, null);
            var method = PreviewContainer.class.getDeclaredMethod("closeStructureEntryTextures", StructuresList.StructureEntry[].class);
            method.setAccessible(true);
            var wrapped = assertThrows(InvocationTargetException.class,
                    () -> method.invoke(null, (Object) new StructuresList.StructureEntry[]{first, shared, second}));
            assertSame(firstFailure, wrapped.getCause());
            assertArrayEquals(new Throwable[]{secondFailure}, firstFailure.getSuppressed());
            assertEquals(2, closes.get());
            for (var retired : new StructuresList.StructureEntry[]{first, shared, second}) {
                assertFalse(retired.hasIconTexture());
                extractSidebar(retired);
            }
            assertTrue(list.draws.isEmpty(), "retired sidebar rows must not dispatch shared/closed textures");
            method.invoke(null, (Object) new StructuresList.StructureEntry[]{first, shared, second});
            assertEquals(2, closes.get());
        } finally {
            owner.close();
        }
    }

    @Test
    void engineClosePreservesIconFailureAndStillClosesDisplayImageAndDummy() throws Exception {
        var first = new IllegalStateException("icon close failed");
        PreviewRenderEngine engine = new PreviewRenderEngine(null);
        NativeImage displayImage = new NativeImage(8, 8, true);
        NativeImage dummy = (NativeImage) get(engine, "dummyIcon");
        try (NativeImage source = new NativeImage(8, 8, true)) {
            engine.reloadIconTextures(new NativeImage[]{source}, new ItemStack[1], null, null,
                    owner(texture -> { throw first; }));
            // Exercise a nested display-close failure without a render device.
            set(engine, "previewTexture", allocate(ThrowingTexture.class));
            set(engine, "previewImg", displayImage);
            assertSame(first, assertThrows(IllegalStateException.class, engine::close));
            assertEquals(1, first.getSuppressed().length);
            assertInstanceOf(IllegalStateException.class, first.getSuppressed()[0]);
            assertThrows(IllegalStateException.class, () -> displayImage.getPixelRGBA(0, 0));
            assertThrows(IllegalStateException.class, () -> dummy.getPixelRGBA(0, 0));
            assertNull(get(engine, "previewTexture"));
            assertNull(get(engine, "previewImg"));
            assertNull(get(engine, "iconTextureOwner"));
            assertDoesNotThrow(() -> { source.getPixelRGBA(0, 0); });
            engine.close();
        } finally {
            displayImage.close();
            dummy.close();
        }
    }

    @Test
    void displayCloseStillClosesVisualizerWhenEngineFails() throws Exception {
        var root = new IllegalStateException("engine close");
        PreviewDisplay display = allocate(PreviewDisplay.class);
        var engine = new PreviewRenderEngine(null) {
            @Override void close() { throw root; }
        };
        var visualizer = new PreviewDataVisualizer(null, null, null);
        NativeImage minimap = new NativeImage(8, 8, true);
        set(visualizer, "minimapImg", minimap);
        set(display, "engine", engine);
        set(display, "dataVisualizer", visualizer);
        try {
            assertSame(root, assertThrows(IllegalStateException.class, display::close));
            assertThrows(IllegalStateException.class, () -> minimap.getPixelRGBA(0, 0), "actual visualizer close must run despite engine failure");
            assertNull(get(visualizer, "minimapImg"));
        } finally {
            minimap.close();
            ((NativeImage) get(engine, "dummyIcon")).close();
        }
    }

    @Test
    void displayCloseAddsVisualizerFailureAsSuppressedInsteadOfMaskingEngineFailure() throws Exception {
        var root = new IllegalStateException("engine root");
        PreviewDisplay display = allocate(PreviewDisplay.class);
        var engine = new PreviewRenderEngine(null) {
            @Override void close() { throw root; }
        };
        var visualizer = new PreviewDataVisualizer(null, null, null);
        set(visualizer, "minimapTexture", allocate(ThrowingTexture.class));
        set(display, "engine", engine);
        set(display, "dataVisualizer", visualizer);
        try {
            assertSame(root, assertThrows(IllegalStateException.class, display::close));
            assertEquals(1, root.getSuppressed().length);
            assertInstanceOf(IllegalStateException.class, root.getSuppressed()[0]);
        } finally {
            ((NativeImage) get(engine, "dummyIcon")).close();
        }
    }

    @Test
    void actualSidebarAndPickerDispatchAirToTextureAndNonemptyItemToItemWithoutChangingBoxes() throws Exception {
        var owner = owner(texture -> {});
        RecordingStructuresList sidebar = list(owner);
        RecordingPicker picker = allocate(RecordingPicker.class);
        picker.draws = new ArrayList<>();
        try (NativeImage image = new NativeImage(24, 12, true)) {
            var air = entry(sidebar, (short) 0, image, Items.AIR);
            var item = entry(sidebar, (short) 1, image, Items.STONE);
            var textureOnly = entry(sidebar, (short) 2, image, null);
            extractSidebar(air);
            extractSidebar(item);
            extractSidebar(textureOnly);
            assertEquals(List.of("texture:12,22,36,34", "item:12,22", "texture:12,22,36,34"), sidebar.draws);
            extractPicker(picker, air);
            extractPicker(picker, item);
            extractPicker(picker, textureOnly);
            assertEquals(List.of("texture:12,26,28,34", "item:12,22", "texture:12,26,28,34"), picker.draws,
                    "picker keeps the existing centered 16x16 fit box and aspect ratio");
            air.closeIconTexture();
            extractSidebar(air);
            extractPicker(picker, air);
            assertEquals(3, sidebar.draws.size(), "retired entry cannot draw a peer's still-live shared handle");
            assertEquals(3, picker.draws.size());
            item.closeIconTexture();
            textureOnly.closeIconTexture();
        } finally {
            owner.close();
        }
    }

    @Test
    void actualMapDispatchUsesTextureForAirOrEmptyAndPreservesVisibilityAndTextureHover() throws Exception {
        TestDisplay host = allocate(TestDisplay.class);
        host.settings = RenderSettings.defaults();
        host.config = WorldPreviewConfig.defaults();
        host.config.sampleStructures = true;
        set(host, "hoverInspector", new HoverInspector(host));
        host.hoverInspector.resizeGrid(64, 64);
        var engine = new RecordingEngine(host);
        try (NativeImage icon = new NativeImage(24, 12, true)) {
            var texture = allocate(DynamicTexture.class);
            set(engine, "structureIcons", new PreviewRenderEngine.IconData[]{new PreviewRenderEngine.IconData(icon, texture)});
            set(engine, "structureRenderInfoMap", new PreviewDisplayDataProvider.StructureRenderInfo[]{() -> true});
            set(engine, "workingVisibleStructures", new long[1]);
            Section section = new Section();
            section.structures.add(new PreviewSection.PreviewStruct(new BlockPos(0, 64, 0), (short) 0,
                    new BoundingBox(0, 0, 0, 0, 0, 0)));
            var helpers = List.of(new PreviewRenderEngine.RenderHelper(null, section, null, null, 0, 0));
            try {
                for (ItemStack item : new ItemStack[]{new ItemStack(Items.AIR), ItemStack.EMPTY, null}) {
                    set(engine, "structureItems", new ItemStack[]{item});
                    host.hoverInspector.clearGridEntries();
                    engine.renderStructures(helpers, null, true);
                    assertTrue(engine.draws.get(engine.draws.size() - 1).startsWith("texture:"));
                    var hoverEntries = (List<?>) get(host.hoverInspector, "frameStructures");
                    assertEquals(1, hoverEntries.size());
                    var box = ((HoverInspector.StructHoverHelperEntry) hoverEntries.get(0)).boundingBox();
                    assertEquals(24, box.maxX() - box.minX());
                    assertEquals(12, box.maxZ() - box.minZ());
                }
                set(engine, "structureItems", new ItemStack[]{new ItemStack(Items.STONE)});
                engine.renderStructures(helpers, null, false);
                assertTrue(engine.draws.get(3).startsWith("item:"));
                assertEquals(3L, ((long[]) get(engine, "workingVisibleStructures"))[0]);
                host.settings.hideAllStructures = true;
                engine.renderStructures(helpers, null, false);
                assertEquals(4, engine.draws.size(), "hide-all must continue to suppress draw dispatch");
                host.settings.hideAllStructures = false;
                set(engine, "structureRenderInfoMap", new PreviewDisplayDataProvider.StructureRenderInfo[]{() -> false});
                engine.renderStructures(helpers, null, false);
                assertEquals(4, engine.draws.size(), "entry visibility remains authoritative");
            } finally {
                engine.close();
            }
        }
    }

    private static StructuresList.StructureEntry entry(StructuresList list, short id, NativeImage image, Item item) {
        return list.createEntry(id, new ResourceLocation("test:icon_" + id), image, item, "Icon", true, true);
    }

    private static RecordingStructuresList list(StructureIconTextures<DynamicTexture> owner) throws Exception {
        var list = allocate(RecordingStructuresList.class);
        list.draws = new ArrayList<>();
        set(list, "iconTextures", owner);
        return list;
    }

    private static void extractSidebar(StructuresList.StructureEntry entry) throws Exception {
        var method = StructuresList.StructureEntry.class.getDeclaredMethod("extractIcon", GuiGraphics.class, int.class, int.class);
        method.setAccessible(true);
        method.invoke(entry, null, 10, 20);
    }

    private static void extractPicker(RecordingPicker picker, StructuresList.StructureEntry entry) throws Exception {
        Constructor<StructurePickList.Row> constructor = StructurePickList.Row.class
                .getDeclaredConstructor(StructurePickList.class, StructuresList.StructureEntry.class);
        constructor.setAccessible(true);
        var row = constructor.newInstance(picker, entry);
        var method = StructurePickList.Row.class.getDeclaredMethod("extractIcon", GuiGraphics.class, int.class, int.class);
        method.setAccessible(true);
        method.invoke(row, null, 10, 20);
    }

    private static StructureIconTextures<DynamicTexture> owner(java.util.function.Consumer<DynamicTexture> closer) {
        return new StructureIconTextures<>((label, image) -> {
            try { return allocate(DynamicTexture.class); }
            catch (Exception failure) { throw new AssertionError(failure); }
        }, closer);
    }

    private static final class RecordingStructuresList extends StructuresList {
        List<String> draws;
        private RecordingStructuresList() { super(null, 0, 0, 0, 0); }
        @Override protected void renderStructureItem(GuiGraphics graphics, ItemStack item, int x, int y) {
            draws.add("item:" + x + "," + y);
        }
        @Override protected void renderStructureTexture(GuiGraphics graphics, DynamicTexture texture,
                                                          int x0, int y0, int x1, int y1) {
            draws.add("texture:" + x0 + "," + y0 + "," + x1 + "," + y1);
        }
    }

    private static final class RecordingPicker extends StructurePickList {
        List<String> draws;
        private RecordingPicker() { super(null, List.of(), null, null); }
        @Override protected void renderStructureItem(GuiGraphics graphics, ItemStack item, int x, int y) {
            draws.add("item:" + x + "," + y);
        }
        @Override protected void renderStructureTexture(GuiGraphics graphics, DynamicTexture texture,
                                                          int x0, int y0, int x1, int y1) {
            draws.add("texture:" + x0 + "," + y0 + "," + x1 + "," + y1);
        }
    }

    private static final class RecordingEngine extends PreviewRenderEngine {
        final List<String> draws = new ArrayList<>();
        RecordingEngine(TestDisplay host) { super(host); }
        @Override ViewportMapping currentMapping() {
            return new ViewportMapping(0, 64, 0, 64, 64, RenderSettings.defaults().toScaleSpec(), 1);
        }
        @Override void renderStructureItem(GuiGraphics graphics, ItemStack item, int x, int y) {
            draws.add("item:" + x + "," + y);
        }
        @Override void renderStructureTexture(GuiGraphics graphics, DynamicTexture texture,
                                              int x0, int y0, int x1, int y1) {
            draws.add("texture:" + x0 + "," + y0 + "," + x1 + "," + y1);
        }
    }

    private static final class TestDisplay extends PreviewDisplay {
        RenderSettings settings;
        WorldPreviewConfig config;
        private TestDisplay() { super(null, null, null); }
        @Override RenderSettings renderSettings() { return settings; }
        @Override WorldPreviewConfig config() { return config; }
        @Override public int getTexWidth() { return 64; }
        @Override public int getTexHeight() { return 64; }
    }

    private static final class Section extends PreviewSection {
        final List<PreviewStruct> structures = new ArrayList<>();
        Section() { super(0, 0); }
        @Override public int size() { return SIZE; }
        @Override public short get(int x, int z) { return 0; }
        @Override public void set(int x, int z, short value) { }
        @Override public List<PreviewStruct> structures() { return structures; }
        @Override public void addStructure(PreviewStruct structure) { structures.add(structure); }
    }

    private static Object get(Object instance, String name) throws Exception {
        return field(instance.getClass(), name).get(instance);
    }

    private static void set(Object instance, String name, Object value) throws Exception {
        field(instance.getClass(), name).set(instance, value);
    }

    private static Field field(Class<?> type, String name) throws Exception {
        while (type != null) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                return field;
            } catch (NoSuchFieldException ignored) { type = type.getSuperclass(); }
        }
        throw new NoSuchFieldException(name);
    }

    /** A real DynamicTexture with an injected failure; skip GPU allocation in its constructor. */
    private static final class ThrowingTexture extends DynamicTexture {
        private ThrowingTexture() { super(null); }

        @Override public void close() { throw new IllegalStateException("texture close failed"); }
    }

    private static <T> T allocate(Class<T> type) throws Exception {
        Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return type.cast(((sun.misc.Unsafe) field.get(null)).allocateInstance(type));
    }
}
