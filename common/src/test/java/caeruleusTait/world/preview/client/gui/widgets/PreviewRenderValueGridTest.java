package caeruleusTait.world.preview.client.gui.widgets;

import caeruleusTait.world.preview.RenderSettings;
import caeruleusTait.world.preview.WorldPreviewConfig;
import caeruleusTait.world.preview.backend.WorkManager;
import caeruleusTait.world.preview.backend.color.ColorMap;
import caeruleusTait.world.preview.backend.storage.PreviewSection;
import caeruleusTait.world.preview.backend.terrain.NoiseIsolines;
import caeruleusTait.world.preview.client.gui.PreviewDisplayDataProvider;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Real updateTexture passes; no Minecraft instance, GPU texture or worker submission. */
class PreviewRenderValueGridTest {
    private static final int BACKGROUND = 0xFF345678;
    private static final int BANDS = 8;
    private static final RenderSettings.RenderMode[] MODES = {
            RenderSettings.RenderMode.NOISE_TEMPERATURE,
            RenderSettings.RenderMode.NOISE_HUMIDITY,
            RenderSettings.RenderMode.NOISE_CONTINENTALNESS,
            RenderSettings.RenderMode.NOISE_EROSION,
            RenderSettings.RenderMode.NOISE_DEPTH,
            RenderSettings.RenderMode.NOISE_WEIRDNESS
    };
    private static final String[] PALETTES = {
            "noiseColorMapTemperature", "noiseColorMapHumidity", "noiseColorMapContinentalness",
            "noiseColorMapErosion", "noiseColorMapDepth", "noiseColorMapWeirdness"
    };
    // Nonzero section-window origins, stride 1/2/4, non-divisible spans,
    // enlarged cells, texture offsets, and a vertically clipped final cell.
    // Horizontal cells stay full-width: this test does not change the raster's
    // existing full-column fillRect contract.
    private static final Window[] WINDOWS = {
            new Window(4, 3, 5, 7, 5, 2, 1, false),
            new Window(2, 5, 7, 7, 5, 1, 2, false),
            new Window(1, 7, 9, 9, 13, 3, 1, false),
            new Window(8, 3, 5, 5, 4, 2, 1, true)
    };

    @Test
    void realRasterMatchesCoordinateReferenceWithAndWithoutIsolines() throws Exception {
        int changedKnown = 0;
        int unchangedKnown = 0;
        int unknown = 0;
        for (int mode = 0; mode < MODES.length; mode++) {
            for (Window window : WINDOWS) {
                try (Fixture fixture = new Fixture(MODES[mode], mode, window)) {
                    int[] flat = fixture.paint(false);
                    assertArrayEquals(fixture.reference(false), flat, fixture.label("flat pixels"));
                    fixture.assertReadCounts(1);
                    int[] lines = fixture.paint(true);
                    assertArrayEquals(fixture.reference(true), lines, fixture.label("isoline pixels"));
                    // Compare actual off/on semantics separately from the read budget.
                    // Isolines must not mean "same pixels as disabled".
                    for (int gi = 0; gi < fixture.cols; gi++) {
                        for (int gj = 0; gj < fixture.rows; gj++) {
                            int pixel = fixture.samplePixel(gi, gj);
                            short value = fixture.data.valueAt(gi, gj);
                            if (value == Short.MIN_VALUE) {
                                assertEquals(0xFF000000, flat[pixel]);
                                assertEquals(flat[pixel], lines[pixel]);
                                unknown++;
                            } else if (flat[pixel] != lines[pixel]) {
                                changedKnown++;
                            } else {
                                unchangedKnown++;
                            }
                        }
                    }
                }
            }
        }
        assertTrue(changedKnown > 0, "fixture must exercise actual band crossings");
        assertTrue(unchangedKnown > 0, "fixture must exercise non-crossings/window edges");
        assertTrue(unknown > 0, "fixture must exercise unsampled centres");
    }

    @Test
    void unknownAndOutsideWindowNeighboursDoNotCreateFalseIsolines() throws Exception {
        Window window = new Window(2, 5, 7, 3, 3, 2, 1, false);
        try (Fixture fixture = new Fixture(MODES[0], 0, window)) {
            // Only (0,0) is known. The neighbouring lattice cells inside the
            // access window are unknown; cells outside it contain poison data.
            fixture.data.fillUnknown();
            fixture.data.setSample(0, 0, (short) 24576);
            int[] flat = fixture.paint(false);
            int[] lines = fixture.paint(true);
            assertArrayEquals(fixture.reference(false), flat);
            assertArrayEquals(fixture.reference(true), lines);
            assertArrayEquals(flat, lines, "unknown neighbours must never count as another band");
            assertNotEquals(0xFF000000, lines[fixture.samplePixel(0, 0)]);
        }
    }

    @Test
    void isolineGridMustSupplyBothPaletteAndNeighboursWithOneReadPerSample() throws Exception {
        // The isoline prefetch replaces the palette's storage read rather than adding to it.
        for (int mode = 0; mode < MODES.length; mode++) {
            for (Window window : WINDOWS) {
                try (Fixture fixture = new Fixture(MODES[mode], mode, window)) {
                    fixture.paint(false);
                    fixture.assertReadCounts(1);
                    fixture.paint(true);
                    fixture.assertReadCounts(1);
                }
            }
        }
    }

    private record Window(int pixelsPerChunk, int minX, int minZ, int spanX, int spanZ,
                          int textureX, int textureZ, boolean clipBottom) {}

    private static final class Fixture implements AutoCloseable {
        final TestDisplay host;
        final PreviewRenderEngine engine;
        final NativeImage image;
        final CountingSection data;
        final List<PreviewRenderEngine.RenderHelper> helpers;
        final RenderSettings.RenderMode mode;
        final Window window;
        final int expand;
        final int stride;
        final int cols;
        final int rows;
        final int width;
        final int height;
        final int[] palette = new int[1024];

        Fixture(RenderSettings.RenderMode mode, int paletteNumber, Window window) throws Exception {
            this.mode = mode;
            this.window = window;
            Field unsafeField = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
            unsafeField.setAccessible(true);
            sun.misc.Unsafe unsafe = (sun.misc.Unsafe) unsafeField.get(null);
            host = (TestDisplay) unsafe.allocateInstance(TestDisplay.class);
            host.settings = new RenderSettings();
            host.settings.setCenter(new BlockPos(0, 64, 0));
            host.settings.setPixelsPerChunk(window.pixelsPerChunk());
            host.settings.mode = mode;
            host.config = new WorldPreviewConfig();
            host.config.noiseTerrainOverlay = false;
            host.config.noiseIsolineBands = BANDS;
            host.config.sampleStructures = false;
            host.manager = new WorkManager(host.settings, host.config);
            host.provider = (PreviewDisplayDataProvider) Proxy.newProxyInstance(
                    PreviewDisplayDataProvider.class.getClassLoader(),
                    new Class<?>[]{PreviewDisplayDataProvider.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "yMin" -> -64;
                        case "yMax" -> 320;
                        default -> null;
                    });
            expand = host.settings.quartExpand();
            stride = host.settings.quartStride();
            cols = (window.spanX() + stride - 1) / stride;
            rows = (window.spanZ() + stride - 1) / stride;
            width = window.textureX() + cols * expand + 2;
            height = window.textureZ() + rows * expand + (window.clipBottom() ? -1 : 2);
            host.texWidth = width;
            host.texHeight = height;
            image = new NativeImage(width, height, true);
            data = new CountingSection(window, stride, cols, rows);
            PreviewSection.AccessData access = new PreviewSection.AccessData(
                    window.minX(), window.minZ(), window.minX() + window.spanX(),
                    window.minZ() + window.spanZ(), false, false);
            helpers = List.of(new PreviewRenderEngine.RenderHelper(data,
                    new CountingSection(window, stride, cols, rows), null, access,
                    window.textureX(), window.textureZ()));
            engine = new PreviewRenderEngine(host);
            set(engine, "previewImg", image);
            set(engine, "workingVisibleBiomes", new long[0]);
            set(engine, "workingVisibleStructures", new long[0]);
            // Distinct, opaque, non-black palette colours for every tested mode.
            for (int i = 0; i < palette.length; i++) {
                palette[i] = 0xFF000000 | (((i + 31 * paletteNumber) & 255) << 16)
                        | (((i * 3 + 80) & 255) << 8) | ((i * 7 + 120) & 255);
            }
            set(engine, PALETTES[paletteNumber], palette);
        }

        int[] paint(boolean isolines) {
            host.config.noiseIsolines = isolines;
            engine.invalidateRasterCache();
            image.fillRect(0, 0, width, height, ColorMap.argbToAbgr(BACKGROUND));
            data.resetReads();
            engine.captureRenderDependencies(helpers);
            assertTrue(engine.beginRaster(helpers), label("must exercise full real raster"));
            engine.updateTexture(helpers);
            assertTrue(engine.textureChanged(), label("must write NativeImage"));
            engine.finishRaster();
            int[] pixels = new int[width * height];
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) pixels[y * width + x] = ColorMap.argbToAbgr(image.getPixelRGBA(x, y));
            }
            return pixels;
        }

        int[] reference(boolean isolines) {
            int[] pixels = new int[width * height];
            Arrays.fill(pixels, BACKGROUND);
            // Independent coordinate-window oracle: never uses the production
            // grid helpers or CountingSection.get(), so it cannot pollute counts.
            int maxX = window.minX() + window.spanX();
            int maxZ = window.minZ() + window.spanZ();
            for (int x = window.minX(), gi = 0; x < maxX; x += stride, gi++) {
                for (int z = window.minZ(), gj = 0; z < maxZ; z += stride, gj++) {
                    short value = data.values[x * PreviewSection.SIZE + z];
                    int color = 0xFF000000;
                    if (value != Short.MIN_VALUE) {
                        float normalized = value / (float) Short.MAX_VALUE;
                        int index = Math.min(1023, Math.max(0, 512 + (int) (normalized * 512)));
                        color = palette[index];
                        if (isolines) {
                            int east = x + stride < maxX
                                    ? data.values[(x + stride) * PreviewSection.SIZE + z] : NoiseIsolines.UNKNOWN;
                            int south = z + stride < maxZ
                                    ? data.values[x * PreviewSection.SIZE + z + stride] : NoiseIsolines.UNKNOWN;
                            color = NoiseIsolines.apply(color, value, east, south, BANDS);
                        }
                    }
                    int px = window.textureX() + gi * expand;
                    int py = window.textureZ() + gj * expand;
                    for (int dy = 0; dy < expand && py + dy < height; dy++) {
                        for (int dx = 0; dx < expand && px + dx < width; dx++) {
                            pixels[(py + dy) * width + px + dx] = color;
                        }
                    }
                }
            }
            return pixels;
        }

        void assertReadCounts(int expectedPerSample) {
            assertEquals(cols * rows * expectedPerSample, data.reads,
                    label("storage reads; the palette must reuse the preloaded valueGrid"));
            for (int gi = 0; gi < cols; gi++) {
                for (int gj = 0; gj < rows; gj++) {
                    assertEquals(expectedPerSample, data.readCounts[data.index(gi, gj)],
                            label("reads at lattice cell " + gi + "," + gj));
                }
            }
        }

        int samplePixel(int gi, int gj) {
            return (window.textureZ() + gj * expand) * width + window.textureX() + gi * expand;
        }

        String label(String detail) {
            return mode + " " + window + " isolines=" + host.config.noiseIsolines + ": " + detail;
        }

        @Override public void close() { engine.close(); }
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field field = PreviewRenderEngine.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static final class TestDisplay extends PreviewDisplay {
        RenderSettings settings;
        WorldPreviewConfig config;
        WorkManager manager;
        PreviewDisplayDataProvider provider;
        int texWidth;
        int texHeight;
        private TestDisplay() { super(null, null, null); }
        @Override RenderSettings renderSettings() { return settings; }
        @Override WorldPreviewConfig config() { return config; }
        @Override WorkManager workManager() { return manager; }
        @Override PreviewDisplayDataProvider dataProvider() { return provider; }
        @Override short selectedBiomeId() { return -1; }
        @Override boolean highlightCaves() { return false; }
        @Override public BlockPos center() { return settings.center(); }
        @Override public int getTexWidth() { return texWidth; }
        @Override public int getTexHeight() { return texHeight; }
    }

    private static final class CountingSection extends PreviewSection {
        private static final short[] SAMPLES = {
                Short.MIN_VALUE, -32767, -24576, -1, 0, 1, 16384, 32767
        };
        final short[] values = new short[SIZE * SIZE];
        final int[] readCounts = new int[SIZE * SIZE];
        final Window window;
        final int stride;
        final int cols;
        final int rows;
        int reads;
        CountingSection(Window window, int stride, int cols, int rows) {
            super(0, 0);
            this.window = window;
            this.stride = stride;
            this.cols = cols;
            this.rows = rows;
            Arrays.fill(values, (short) 30000); // poison outside the sampled access window
            for (int gi = 0; gi < cols; gi++) {
                for (int gj = 0; gj < rows; gj++) setSample(gi, gj, SAMPLES[(gi * 3 + gj) % SAMPLES.length]);
            }
        }
        int index(int gi, int gj) {
            return (window.minX() + gi * stride) * SIZE + window.minZ() + gj * stride;
        }
        short valueAt(int gi, int gj) { return values[index(gi, gj)]; }
        void setSample(int gi, int gj, short value) { values[index(gi, gj)] = value; }
        void fillUnknown() {
            for (int gi = 0; gi < cols; gi++) {
                for (int gj = 0; gj < rows; gj++) setSample(gi, gj, Short.MIN_VALUE);
            }
        }
        void resetReads() { reads = 0; Arrays.fill(readCounts, 0); }
        @Override public int size() { return SIZE; }
        @Override public short get(int x, int z) {
            assertTrue(x >= window.minX() && x < window.minX() + window.spanX()
                            && z >= window.minZ() && z < window.minZ() + window.spanZ()
                            && (x - window.minX()) % stride == 0 && (z - window.minZ()) % stride == 0,
                    "read outside access-window lattice: " + x + "," + z);
            reads++;
            readCounts[x * SIZE + z]++;
            return values[x * SIZE + z];
        }
        @Override public void set(int x, int z, short value) { values[x * SIZE + z] = value; }
        @Override public List<PreviewStruct> structures() { return List.of(); }
        @Override public void addStructure(PreviewStruct value) { throw new UnsupportedOperationException(); }
    }
}
