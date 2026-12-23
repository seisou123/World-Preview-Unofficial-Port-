package caeruleusTait.world.preview.backend.storage;

import caeruleusTait.world.preview.testing.TestBootstrap;
import com.mojang.blaze3d.platform.NativeImage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Contract of the minimap sampler: one sample per pixel, deterministic
 * regardless of section storage order, and bounds taken from the sampled
 * cells rather than from the section grid.
 */
class PreviewStorageMinimapTest {
    private static final int Y_MIN = -64;
    private static final int Y_MAX = 320;
    private static final int BACKGROUND = 0x71335577;
    private static final int[] COLORS = {0xFF112233, 0xFF445566, 0xFF778899, 0x00000000};

    @BeforeEach
    void installCompressionEnabledPreview() throws Exception {
        TestBootstrap.installWorldPreview(true);
    }

    private static NativeImage image(int width, int height) {
        NativeImage image = new NativeImage(NativeImage.Format.RGBA, width, height, true);
        image.fillRect(0, 0, width, height, BACKGROUND);
        return image;
    }

    /** Read-back of one pixel (kept behind a helper: the accessor name and its
     *  channel order differ between MC versions). */
    private static int pixel(NativeImage image, int x, int y) {
        return image.getPixelRGBA(x, y);
    }

    /** The background as the image stores it, for version-neutral comparisons. */
    private static int backgroundPixel() {
        try (NativeImage probe = image(1, 1)) {
            return pixel(probe, 0, 0);
        }
    }

    private static PreviewSectionCompressed.Full section(PreviewStorage storage, int quartX, int quartZ) {
        PreviewSection section = storage.section4(quartX, 0, quartZ, PreviewStorage.FLAG_BIOME);
        assertInstanceOf(PreviewSectionCompressed.Full.class, section,
                "the minimap fixture must exercise compressed sections");
        return (PreviewSectionCompressed.Full) section;
    }

    private static void fill(PreviewSection section, java.util.function.IntBinaryOperator biome) {
        for (int x = 0; x < PreviewSection.SIZE; x++) {
            for (int z = 0; z < PreviewSection.SIZE; z++) {
                section.set(x, z, (short) biome.applyAsInt(x, z));
            }
        }
    }

    private static void paint(PreviewStorage storage, NativeImage image, int[] bounds, int width, int height) {
        storage.fillMinimapImage(0, bounds[0], bounds[1], bounds[2] - bounds[0], bounds[3] - bounds[1],
                COLORS, image, width, height);
    }

    @Test
    void fullySampledLayerPaintsEveryPixelWithItsSingleColour() {
        PreviewStorage storage = new PreviewStorage(Y_MIN, Y_MAX);
        fill(section(storage, 0, 0), (x, z) -> 0);

        int[] bounds = storage.minimapBounds(0);
        assertArrayEquals(new int[]{0, 0, 256, 256}, bounds,
                "a fully written section spans 64 quart cells, i.e. 256 blocks");

        try (NativeImage image = image(80, 80)) {
            paint(storage, image, bounds, 80, 80);
            final int expected = pixel(image, 0, 0);
            assertNotEquals(backgroundPixel(), expected, "the data area must not keep the background");
            for (int y = 0; y < 80; y++) {
                for (int x = 0; x < 80; x++) {
                    assertEquals(expected, pixel(image, x, y), "pixel " + x + "," + y);
                }
            }
        }
    }

    @Test
    void outputIgnoresSectionInsertionOrder() {
        final int a = paintTwoSections(false);
        final int b = paintTwoSections(true);
        assertEquals(a, b,
                "the picture must not depend on hash-map iteration order of the layer");
    }

    /**
     * Two adjacent 256-block sections, filled with different biomes. The old
     * painter let whichever section the hash map visited last own a shared
     * pixel, so the two insertion orders produced different pictures.
     *
     * @return a checksum of the painted image
     */
    private static int paintTwoSections(boolean reversed) {
        PreviewStorage storage = new PreviewStorage(Y_MIN, Y_MAX);
        if (reversed) {
            fill(section(storage, 64, 0), (x, z) -> 1);
            fill(section(storage, 0, 0), (x, z) -> 0);
        } else {
            fill(section(storage, 0, 0), (x, z) -> 0);
            fill(section(storage, 64, 0), (x, z) -> 1);
        }
        int[] bounds = storage.minimapBounds(0);
        assertArrayEquals(new int[]{0, 0, 512, 256}, bounds);

        try (NativeImage image = image(64, 32)) {
            paint(storage, image, bounds, 64, 32);
            int checksum = 17;
            for (int y = 0; y < 32; y++) {
                for (int x = 0; x < 64; x++) {
                    checksum = checksum * 31 + pixel(image, x, y);
                }
            }
            return checksum;
        }
    }

    @Test
    void biomeBorderLandsOnTheSampledGeometry() {
        PreviewStorage storage = new PreviewStorage(Y_MIN, Y_MAX);
        // Quart cells 0..31 (blocks 0..128) are biome 0, the rest biome 1.
        fill(section(storage, 0, 0), (x, z) -> x < 32 ? 0 : 1);

        int[] bounds = storage.minimapBounds(0);
        try (NativeImage image = image(64, 64)) {
            paint(storage, image, bounds, 64, 64);

            final int left = pixel(image, 2, 32);
            final int right = pixel(image, 61, 32);
            assertNotEquals(backgroundPixel(), left);
            assertNotEquals(backgroundPixel(), right);
            assertNotEquals(left, right, "both biomes must be visible, not just the last writer");

            // The border at block 128 sits exactly at the horizontal midpoint.
            assertEquals(left, pixel(image, 30, 32), "left of the border");
            assertEquals(right, pixel(image, 33, 32), "right of the border");
            assertEquals(left, pixel(image, 31, 0), "left edge column stays biome 0");
            assertEquals(right, pixel(image, 32, 63), "right edge column stays biome 1");
        }
    }

    @Test
    void unsampledCellsKeepTheBackground() {
        PreviewStorage storage = new PreviewStorage(Y_MIN, Y_MAX);
        PreviewSection section = section(storage, 0, 0);
        // Only the north-west corner is sampled; the rest of the section stays
        // at the never-written sentinel.
        for (int x = 0; x < 8; x++) {
            for (int z = 0; z < 8; z++) {
                section.set(x, z, (short) 0);
            }
        }

        int[] bounds = {0, 0, 256, 256};
        try (NativeImage image = image(64, 64)) {
            paint(storage, image, bounds, 64, 64);
            assertNotEquals(backgroundPixel(), pixel(image, 0, 0), "sampled corner is painted");
            assertEquals(backgroundPixel(), pixel(image, 63, 63), "unsampled corner stays background");
            assertEquals(backgroundPixel(), pixel(image, 40, 40), "unsampled middle stays background");
        }
    }

    @Test
    void boundsCoverSampledCellsNotTheSectionGrid() {
        PreviewStorage storage = new PreviewStorage(Y_MIN, Y_MAX);
        section(storage, 0, 0).set(0, 0, (short) 0);

        int[] bounds = storage.minimapBounds(0);
        assertNotNull(bounds);
        assertArrayEquals(new int[]{0, 0, 4, 4}, bounds,
                "one written quart cell covers 4 blocks, not the section's 256");
    }

    @Test
    void emptyLayerHasNoBoundsAndPaintsNothing() {
        PreviewStorage storage = new PreviewStorage(Y_MIN, Y_MAX);
        section(storage, 0, 0); // allocated, never written

        assertNull(storage.minimapBounds(0), "an allocated but empty section is not content");

        try (NativeImage image = image(16, 16)) {
            storage.fillMinimapImage(0, 0, 0, 256, 256, COLORS, image, 16, 16);
            for (int y = 0; y < 16; y++) {
                for (int x = 0; x < 16; x++) {
                    assertEquals(backgroundPixel(), pixel(image, x, y), "pixel " + x + "," + y);
                }
            }
        }
    }

    @Test
    void nonBiomeLayersAndOutOfRangeHeightsAreIgnored() {
        PreviewStorage storage = new PreviewStorage(Y_MIN, Y_MAX);
        storage.section4(0, 0, 0, PreviewStorage.FLAG_HEIGHT).set(0, 0, (short) 4);

        try (NativeImage image = image(16, 16)) {
            storage.fillMinimapImage(0, 0, 0, 256, 256, COLORS, image, 16, 16);
            storage.fillMinimapImage(-4096, 0, 0, 256, 256, COLORS, image, 16, 16);
            storage.fillMinimapImage(4096, 0, 0, 256, 256, COLORS, image, 16, 16);
            for (int y = 0; y < 16; y++) {
                for (int x = 0; x < 16; x++) {
                    assertEquals(backgroundPixel(), pixel(image, x, y), "pixel " + x + "," + y);
                }
            }
        }
    }

    @Test
    void transparentColourIsARealSample() {
        PreviewStorage storage = new PreviewStorage(Y_MIN, Y_MAX);
        fill(section(storage, 0, 0), (x, z) -> 3); // COLORS[3] == 0

        int[] bounds = storage.minimapBounds(0);
        try (NativeImage image = image(8, 8)) {
            paint(storage, image, bounds, 8, 8);
            for (int y = 0; y < 8; y++) {
                for (int x = 0; x < 8; x++) {
                    assertEquals(0, pixel(image, x, y),
                            "ARGB 0 is a colour, not 'unwritten' at " + x + "," + y);
                }
            }
        }
    }

    @Test
    void degenerateSizesAreNoOps() {
        PreviewStorage storage = new PreviewStorage(Y_MIN, Y_MAX);
        fill(section(storage, 0, 0), (x, z) -> 0);
        int[] bounds = storage.minimapBounds(0);

        try (NativeImage image = image(8, 8)) {
            assertDoesNotThrow(() -> storage.fillMinimapImage(0, 0, 0, 0, 256, COLORS, image, 8, 8));
            assertDoesNotThrow(() -> storage.fillMinimapImage(0, 0, 0, 256, 0, COLORS, image, 8, 8));
            assertDoesNotThrow(() -> storage.fillMinimapImage(0, 0, 0, 256, 256, COLORS, image, 0, 0));
            assertNotNull(bounds);
        }
    }
}
