package caeruleusTait.world.preview.client.gui.widgets;

import caeruleusTait.world.preview.RenderSettings;
import caeruleusTait.world.preview.WorldPreviewConfig;
import caeruleusTait.world.preview.backend.WorkManager;
import caeruleusTait.world.preview.backend.storage.PreviewSection;
import caeruleusTait.world.preview.backend.storage.PreviewStorage;
import caeruleusTait.world.preview.client.gui.PreviewDisplayDataProvider;
import caeruleusTait.world.preview.domain.preview.accuracy.ViewportMapping;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Real headless raster passes: no Minecraft instance, window, GPU or worker pool. */
class PreviewRenderDependenciesTest {
    @Test
    void dependencySnapshotCoversDataHeightAndStructuresButNotOtherSections() {
        Section data = new Section((short) 0);
        Section heights = new Section((short) 70);
        Section structures = new Section((short) 0);
        List<PreviewRenderEngine.RenderHelper> helpers = helpers(data, heights, structures);
        PreviewRenderEngine.DependencyVersions versions = new PreviewRenderEngine.DependencyVersions();
        assertTrue(versions.changed(helpers));
        versions.capture(helpers);
        assertFalse(versions.changed(helpers));
        new Section((short) 0).bumpWriteVersion();
        assertFalse(versions.changed(helpers));
        for (Section changed : new Section[]{data, heights, structures}) {
            changed.bumpWriteVersion();
            assertTrue(versions.changed(helpers));
            versions.capture(helpers);
            assertFalse(versions.changed(helpers));
        }
        assertTrue(versions.changed(helpers(data, new Section((short) 70), structures)),
                "section identity is part of the dependency");
    }

    @Test
    void concurrentPublicationRemainsPendingWhenTheStartSnapshotCommits() {
        Section data = new Section((short) 0);
        Section heights = new Section((short) 70);
        Section structures = new Section((short) 0);
        List<PreviewRenderEngine.RenderHelper> helpers = helpers(data, heights, structures);
        for (Section changed : new Section[]{data, heights, structures}) {
            PreviewRenderEngine.DependencyVersions pending = new PreviewRenderEngine.DependencyVersions();
            PreviewRenderEngine.DependencyVersions committed = new PreviewRenderEngine.DependencyVersions();
            pending.capture(helpers);
            changed.bumpWriteVersion();
            committed.copyFrom(pending);
            assertTrue(committed.changed(helpers), "do not record end-of-render versions");
        }
    }

    @Test
    void unchangedOrStructureOnlyPassDoesNotReadPixelsOrUploadEvenWithShading() throws Exception {
        for (int mode = 0; mode < 4; mode++) {
            try (Fixture fixture = new Fixture()) {
                if (mode == 1) {
                    fixture.host.settings.mode = RenderSettings.RenderMode.HEIGHTMAP;
                    fixture.host.config.enableHillshade = true;
                } else if (mode >= 2) {
                    fixture.host.config.biomeTerrainShading = mode == 2;
                    fixture.host.config.biomeTerrainPalette = mode == 3;
                    fixture.host.config.sampleHeightmap = true;
                }
                fixture.paint();
                assertTrue(fixture.engine.textureChanged());
                int[] expected = pixels(fixture.image);
                fixture.data.reads = 0;
                fixture.heights.reads = 0;
                assertFalse(fixture.engine.renderStateChanged());
                assertFalse(fixture.engine.visibleDependenciesChanged(fixture.helpers));
                fixture.paint();
                assertFalse(fixture.engine.textureChanged());
                fixture.structures.bumpWriteVersion();
                assertTrue(fixture.engine.visibleDependenciesChanged(fixture.helpers));
                fixture.paint();
                assertFalse(fixture.engine.textureChanged(), "structure-only mode=" + mode);
                assertEquals(0, fixture.data.reads);
                assertEquals(0, fixture.heights.reads);
                assertArrayEquals(expected, pixels(fixture.image));
            }
        }
    }

    @Test
    void heightOnlyNoiseUpdateRepaintsTheOverlay() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.host.settings.mode = RenderSettings.RenderMode.NOISE_TEMPERATURE;
            fixture.host.config.noiseTerrainOverlay = true;
            fixture.paint();
            int[] before = pixels(fixture.image);
            fixture.heights.fill((short) 20);
            assertTrue(fixture.engine.visibleDependenciesChanged(fixture.helpers));
            fixture.paint();
            assertTrue(fixture.engine.textureChanged());
            assertFalse(Arrays.equals(before, pixels(fixture.image)), "water tint must reach unchanged noise cells");
            assertFalse(fixture.engine.visibleDependenciesChanged(fixture.helpers));
        }
    }

    @Test
    void heightPublicationInsideAPaintIsReplayedWithoutAnotherGlobalWrite() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.host.settings.mode = RenderSettings.RenderMode.NOISE_TEMPERATURE;
            fixture.host.config.noiseTerrainOverlay = true;
            fixture.paint();
            fixture.data.fill((short) 1000);
            fixture.data.onRead = () -> fixture.heights.fill((short) 20);
            fixture.paint();
            assertTrue(fixture.engine.visibleDependenciesChanged(fixture.helpers));
            fixture.paint();
            assertTrue(fixture.engine.textureChanged());
            assertFalse(fixture.engine.visibleDependenciesChanged(fixture.helpers));
        }
    }

    @Test
    void viewportSettingsHighlightAndExplicitInvalidationForceFreshPixels() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.paint();
            fixture.host.settings.setCenter(new BlockPos(16, 64, 0));
            assertTrue(fixture.engine.renderStateChanged());
            fixture.paint();
            fixture.host.texWidth = 7;
            assertTrue(fixture.engine.renderStateChanged());
            fixture.host.texWidth = 8;
            fixture.host.settings.setPixelsPerChunk(8);
            assertTrue(fixture.engine.renderStateChanged());
            fixture.host.settings.setPixelsPerChunk(4);
            fixture.host.config.noiseIsolines = true;
            assertTrue(fixture.engine.renderStateChanged());
            fixture.paint();
            fixture.host.selected = 1;
            assertTrue(fixture.engine.renderStateChanged());
            fixture.paint();
            fixture.host.config.hillshadeAzimuth = 90;
            assertTrue(fixture.engine.renderStateChanged());
            fixture.paint();
            fixture.host.config.colorMap = "world_preview:changed";
            assertTrue(fixture.engine.renderStateChanged());
            fixture.paint();
            fixture.engine.invalidateRasterCache();
            assertTrue(fixture.engine.renderStateChanged());
            fixture.paint();
            assertTrue(fixture.engine.textureChanged());
        }
    }

    @Test
    void partialCountsSurviveStructurePassAndOneFullPassNormalizesThem() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.paint();
            fixture.data.fill((short) 1);
            fixture.paint();
            assertTrue(fixture.engine.partialRasterUsed());
            long[] counts = (long[]) field(fixture.engine, "workingVisibleBiomes");
            assertArrayEquals(new long[]{64, 0}, counts);
            fixture.structures.bumpWriteVersion();
            fixture.paint();
            assertTrue(fixture.engine.partialRasterUsed(), "structure pass must preserve pending final recount");
            fixture.engine.requestFullRaster();
            assertTrue(fixture.engine.renderStateChanged());
            fixture.paint();
            assertArrayEquals(new long[]{0, 64}, counts);
            assertFalse(fixture.engine.partialRasterUsed());
            assertFalse(fixture.engine.renderStateChanged());
        }
    }

    @Test
    void structureOnlyPassRefreshesCountsAndHoverWithoutAccumulatingCachedFrames() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.host.config.sampleStructures = true;
            fixture.paint();
            fixture.structures.addStructure(new PreviewSection.PreviewStruct(new BlockPos(0, 64, 0),
                    (short) 0, new BoundingBox(0, 60, 0, 4, 70, 4)));
            fixture.structures.bumpWriteVersion();
            fixture.engine.captureRenderDependencies(fixture.helpers);
            fixture.engine.beginRaster(fixture.helpers);
            fixture.engine.updateTexture(fixture.helpers);
            fixture.engine.renderStructures(fixture.helpers, null, true);
            fixture.engine.finishRaster();
            fixture.engine.biomesChanged();
            assertFalse(fixture.engine.textureChanged());
            assertEquals(1, fixture.engine.visibleStructures().get((short) 0));
            assertEquals(new BlockPos(0, 64, 0), fixture.host.hoverInspector.nearestStructureCenter((short) 0, BlockPos.ZERO));
            fixture.engine.renderStructures(fixture.helpers, null, false);
            fixture.engine.renderStructures(fixture.helpers, null, false);
            assertEquals(1L, ((long[]) field(fixture.engine, "workingVisibleStructures"))[0]);
            fixture.host.settings.hideAllStructures = true;
            assertTrue(fixture.engine.renderStateChanged());
            fixture.host.hoverInspector.clearGridEntries();
            fixture.engine.captureRenderDependencies(fixture.helpers);
            fixture.engine.beginRaster(fixture.helpers);
            fixture.engine.updateTexture(fixture.helpers);
            fixture.engine.renderStructures(fixture.helpers, null, true);
            fixture.engine.finishRaster();
            fixture.engine.biomesChanged();
            assertFalse(fixture.engine.textureChanged());
            assertEquals(1, fixture.engine.visibleStructures().get((short) 0), "hidden types are still counted");
            assertNull(fixture.host.hoverInspector.nearestStructureCenter((short) 0, BlockPos.ZERO));
        }
    }

    private static List<PreviewRenderEngine.RenderHelper> helpers(Section data, Section heights, Section structures) {
        return List.of(new PreviewRenderEngine.RenderHelper(data, structures, heights,
                new PreviewSection.AccessData(0, 0, 8, 8, false, false), 0, 0));
    }

    private static int[] pixels(NativeImage image) {
        int[] out = new int[image.getWidth() * image.getHeight()];
        for (int y = 0; y < image.getHeight(); y++) {
            for (int x = 0; x < image.getWidth(); x++) out[y * image.getWidth() + x] = image.getPixel(x, y);
        }
        return out;
    }

    private static Object field(Object object, String name) throws Exception {
        Field field = PreviewRenderEngine.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(object);
    }

    private static void set(Object object, String name, Object value) throws Exception {
        Field field = PreviewRenderEngine.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(object, value);
    }

    private static final class Fixture implements AutoCloseable {
        final TestDisplay host;
        final PreviewRenderEngine engine;
        final NativeImage image = new NativeImage(8, 8, true);
        final Section data = new Section((short) 0);
        final Section heights = new Section((short) 90);
        final Section structures = new Section((short) 0);
        final List<PreviewRenderEngine.RenderHelper> helpers = helpers(data, heights, structures);

        Fixture() throws Exception {
            Field unsafeField = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
            unsafeField.setAccessible(true);
            sun.misc.Unsafe unsafe = (sun.misc.Unsafe) unsafeField.get(null);
            host = (TestDisplay) unsafe.allocateInstance(TestDisplay.class);
            host.settings = new RenderSettings();
            host.settings.setCenter(new BlockPos(0, 64, 0));
            host.config = new WorldPreviewConfig();
            host.texWidth = 8;
            host.manager = new WorkManager(host.settings, host.config);
            host.provider = (PreviewDisplayDataProvider) Proxy.newProxyInstance(
                    PreviewDisplayDataProvider.class.getClassLoader(), new Class<?>[]{PreviewDisplayDataProvider.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "yMin" -> -64;
                        case "yMax" -> 320;
                        default -> null;
                    });
            Field hoverField = PreviewDisplay.class.getDeclaredField("hoverInspector");
            hoverField.setAccessible(true);
            hoverField.set(host, new HoverInspector(host));
            host.hoverInspector.resizeGrid(8, 8);
            host.selected = -1;
            engine = new PreviewRenderEngine(host) {
                @Override ViewportMapping currentMapping() {
                    return new ViewportMapping(0, 64, 0, 8, 8, host.settings.toScaleSpec(), 1);
                }
            };
            set(engine, "previewImg", image);
            set(engine, "workingVisibleBiomes", new long[2]);
            set(engine, "workingVisibleStructures", new long[2]);
            set(engine, "colorMap", new int[]{0xFF123456, 0xFFABCDEF});
            set(engine, "colorMapGrayScale", new int[]{0xFF333333, 0xFFBBBBBB});
            set(engine, "cavesMap", new boolean[2]);
            set(engine, "structureIcons", new PreviewRenderEngine.IconData[]{new PreviewRenderEngine.IconData(image, null)});
            set(engine, "structureItems", new ItemStack[1]);
            set(engine, "structureRenderInfoMap", new PreviewDisplayDataProvider.StructureRenderInfo[]{() -> true});
            int[] palette = new int[1024];
            for (int i = 0; i < palette.length; i++) palette[i] = 0xFF000000 | (i * 17 & 0xFFFFFF);
            set(engine, "noiseColorMapTemperature", palette);
            set(engine, "heightColorMap", palette);
        }

        void paint() {
            engine.captureRenderDependencies(helpers);
            engine.beginRaster(helpers);
            engine.updateTexture(helpers);
            engine.finishRaster();
        }

        @Override
        public void close() throws Exception {
            set(engine, "structureIcons", new PreviewRenderEngine.IconData[0]);
            engine.close();
        }
    }

    private static class TestDisplay extends PreviewDisplay {
        RenderSettings settings;
        WorldPreviewConfig config;
        WorkManager manager;
        PreviewDisplayDataProvider provider;
        short selected = -1;
        int texWidth;

        private TestDisplay() { super(null, null, null); }
        @Override RenderSettings renderSettings() { return settings; }
        @Override WorldPreviewConfig config() { return config; }
        @Override WorkManager workManager() { return manager; }
        @Override PreviewDisplayDataProvider dataProvider() { return provider; }
        @Override short selectedBiomeId() { return selected; }
        @Override boolean highlightCaves() { return false; }
        @Override public BlockPos center() { return settings.center(); }
        @Override public int getTexWidth() { return texWidth; }
        @Override public int getTexHeight() { return 8; }
    }

    private static final class Section extends PreviewSection {
        final short[] values = new short[SIZE * SIZE];
        int reads;
        Runnable onRead;
        final java.util.ArrayList<PreviewStruct> structures = new java.util.ArrayList<>();
        Section(short value) { super(0, 0); Arrays.fill(values, value); }
        void fill(short value) { Arrays.fill(values, value); bumpWriteVersion(); }
        @Override public int size() { return SIZE; }
        @Override public short get(int x, int z) {
            reads++;
            if (onRead != null) {
                Runnable callback = onRead;
                onRead = null;
                callback.run();
            }
            return values[x * SIZE + z];
        }
        @Override public void set(int x, int z, short value) { values[x * SIZE + z] = value; }
        @Override public List<PreviewStruct> structures() { return structures; }
        @Override public void addStructure(PreviewStruct value) { structures.add(value); }
    }
}
