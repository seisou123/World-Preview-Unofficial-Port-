package caeruleusTait.world.preview.backend.export;

import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderOwner;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.biome.Biome;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import org.junit.jupiter.api.Test;

/**
 * Export-level tests for the storage-backed biome facts fast path (tiny
 * 32x32 PNG, no contours, no grid). The preview storage itself needs the
 * Minecraft client, so the probe is simulated directly; the cases cover the
 * exporter contract:
 * <ul>
 *   <li>facts hit -> pixel color comes from the resolver's per-id category</li>
 *   <li>probe miss (unsampled chunk) -> falls back to the noise sampler</li>
 *   <li>probe answers an id the resolver does not know -> falls back too</li>
 * </ul>
 */
class TerrainMapExporterFactsExportTest {

    @TempDir
    Path tempDir;

    private static final int Y_MIN = -64;
    private static final int Y_MAX = 320;

    /** True where NativeImage.fillRect takes ABGR (1.20.1 and 1.21.1). */
    private static final boolean NATIVE_IMAGE_WANTS_ABGR = nativeImageWantsAbgr();

    /** Stand-alone "minecraft:plains" holder; classifies as PLAINS via id keywords. */
    private static TerrainMapExporter.BiomeSampler plainsSampler() {
        Holder<Biome> plains = Holder.Reference.createStandAlone(
                new HolderOwner<Biome>() {},
                ResourceKey.create(Registries.BIOME, Identifier.parse("minecraft:plains")));
        return (blockX, blockZ) -> plains;
    }

    /**
     * NativeImage pixel order changed in 1.21.11: older builds expose
     * {@code getPixelRGBA}, 1.21.11+ exposes {@code getPixel}. Detect it once
     * so the assertions check the exact color the exporter writes.
     */
    private static boolean nativeImageWantsAbgr() {
        try {
            NativeImage.class.getMethod("getPixelRGBA", int.class, int.class);
            return true;
        } catch (NoSuchMethodException notOlderMapping) {
            return false;
        }
    }

    private static TerrainExportSpec tinySpec() {
        // 512/16 = 32 -> 32x32 pixels, contours and grid disabled.
        return new TerrainExportSpec(256, 16, 0, 0, false, 1);
    }

    private static int[] readPixels(Path pngPath) throws Exception {
        try (InputStream in = Files.newInputStream(pngPath); NativeImage image = NativeImage.read(in)) {
            int width = image.getWidth();
            int height = image.getHeight();
            int[] pixels = new int[width * height];
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    // getPixel returns the color in the format fillRect expects:
                    // ABGR on builds exposing getPixelRGBA (1.20.1/1.21.1),
                    // ARGB from 1.21.6 on (NativeImage switched to ARGB).
                    pixels[y * width + x] = image.getPixel(x, y);
                }
            }
            return pixels;
        }
    }

    private static void assertUniform(int[] pixels, int expected) {
        for (int i = 0; i < pixels.length; i++) {
            assertEquals(expected, pixels[i], "pixel " + i + " must use the expected category color");
        }
    }

    /**
     * Category color in the pixel format NativeImage stores on this version.
     * The exporter keeps ARGB buffers and converts at the NativeImage sink, so
     * pre-1.21.11 builds must expect the channel-swapped value.
     */
    private static int storageColor(TerrainCategory category) {
        int argb = category.argbColor();
        return NATIVE_IMAGE_WANTS_ABGR
                ? ((argb & 0xFF00FF00) | ((argb >>> 16) & 0xFF) | ((argb & 0xFF) << 16))
                : argb;
    }

    private void exportAndCheck(TerrainMapExporter.BiomeFacts facts,
                                TerrainCategory expectedColor) throws Exception {
        TerrainMapExporter exporter = new TerrainMapExporter(2);
        TerrainMapExporter.Result result = exporter.export(
                tinySpec(), plainsSampler(), TerrainMapExporter.categories(facts.resolver()), null, null, facts, Y_MIN, Y_MAX,
                tempDir, "facts_", () -> false, p -> { });

        assertTrue(Files.exists(result.pngPath()), "export must write the PNG");
        String metadata = Files.readString(result.metadataPath());
        assertTrue(metadata.contains("\"heightSource\": \"none\""),
                "contours and heightmap are both off; no height field was requested");

        assertUniform(readPixels(result.pngPath()), storageColor(expectedColor));
    }

    @Test
    void heightmapPngAndCategoryPixelsMetadata() throws Exception {
        TerrainMapExporter exporter = new TerrainMapExporter(2);

        // Without the heightmap request no height file is written.
        TerrainMapExporter.Result plain = exporter.export(
                tinySpec(), plainsSampler(), TerrainMapExporter.categories(null), null, null, null, Y_MIN, Y_MAX,
                tempDir, "plain_", () -> false, p -> { });
        assertTrue(Files.notExists(plain.pngPath().resolveSibling(
                plain.pngPath().getFileName().toString().replace(".png", "_height.png"))),
                "no heightmap PNG without the request");

        // 256/16 = 32 -> 32x32 pixels, heightmap on; every pixel is PLAINS.
        TerrainExportSpec spec = new TerrainExportSpec(256, 16, 0, 0, false, 1, 0, true);
        TerrainMapExporter.Result result = exporter.export(
                spec, plainsSampler(), TerrainMapExporter.categories(null), null, null, null, Y_MIN, Y_MAX,
                tempDir, "height_", () -> false, p -> { });

        String metadata = Files.readString(result.metadataPath());
        assertTrue(metadata.contains("\"categoryPixels\""), "metadata must carry per-category pixel counts");
        assertTrue(metadata.contains("\"PLAINS\": 1024"), "all 32x32 pixels are plains");
        assertTrue(metadata.contains("\"exportHeightmap\": true"), "metadata must record the heightmap request");
        assertTrue(metadata.contains("\"heightmap\""), "metadata must describe the heightmap encoding");

        // Height PNG: same footprint, gray = offset*255/ySpan over the plains
        // estimate height. R=G=B, so the ABGR/ARGB sink difference is a no-op.
        Path heightPath = result.pngPath().resolveSibling(
                result.pngPath().getFileName().toString().replace(".png", "_height.png"));
        assertTrue(Files.exists(heightPath), "heightmap PNG must sit next to the terrain PNG");
        int expectedGray = TerrainMapExporter.grayForOffset(
                TerrainMapExporter.toHeightFieldOffset(
                        TerrainClassifier.categoryHeight(TerrainCategory.PLAINS), Y_MIN, Y_MAX - Y_MIN),
                Y_MAX - Y_MIN);
        int expectedPixel = 0xFF000000 | (expectedGray << 16) | (expectedGray << 8) | expectedGray;
        try (InputStream in = Files.newInputStream(heightPath); NativeImage image = NativeImage.read(in)) {
            for (int y = 0; y < image.getHeight(); y++) {
                for (int x = 0; x < image.getWidth(); x++) {
                    assertEquals(expectedPixel, image.getPixel(x, y), "heightmap pixel " + x + "," + y);
                }
            }
        }
    }

    @Test
    void nonFlatHeightmapDoesNotEnableContoursOnTerrainImage() throws Exception {
        TerrainMapExporter exporter = new TerrainMapExporter(1);
        TerrainMapExporter.BatchHeightProbe probe = new TerrainMapExporter.BatchHeightProbe() {
            @Override
            public void fillGrid(int originX, int originZ, int step, int width, int height, int[] out,
                                 java.util.function.BooleanSupplier cancelled) {
                for (int z = 0; z < height; z++) {
                    for (int x = 0; x < width; x++) {
                        out[z * width + x] = -32 + Math.floorMod(originX + x * step, 128)
                                + Math.floorMod(originZ + z * step, 64);
                    }
                }
            }

            @Override
            public Integer heightAt(int blockX, int blockZ) {
                throw new AssertionError("the batch probe must supply the height channel");
            }
        };
        for (int stride : new int[]{1, 2, 4}) {
            TerrainExportSpec spec = new TerrainExportSpec(256, 16, -17, 31,
                    false, 10, 0, true, TerrainExportColorMode.CATEGORY,
                    TerrainExportSpec.DEFAULT_EXPORT_Y, stride);
            TerrainMapExporter.Result result = exporter.export(spec, plainsSampler(),
                    TerrainMapExporter.categories(null), probe, null, null, Y_MIN, Y_MAX,
                    tempDir, "height_only_" + stride + "_", () -> false, p -> { });
            java.awt.image.BufferedImage terrain = javax.imageio.ImageIO.read(result.pngPath().toFile());
            Path heightPath = result.pngPath().resolveSibling(
                    result.pngPath().getFileName().toString().replace(".png", "_height.png"));
            java.awt.image.BufferedImage heightmap = javax.imageio.ImageIO.read(heightPath.toFile());
            int firstGray = heightmap.getRaster().getSample(0, 0, 0);
            boolean varied = false;
            for (int y = 0; y < spec.imageHeight(); y++) {
                for (int x = 0; x < spec.imageWidth(); x++) {
                    assertEquals(TerrainCategory.PLAINS.argbColor(), terrain.getRGB(x, y),
                            "heightmap alone must not draw contours, stride=" + stride);
                    varied |= heightmap.getRaster().getSample(x, y, 0) != firstGray;
                }
            }
            assertTrue(varied, "the regression must exercise a non-flat heightmap, stride=" + stride);
            String metadata = Files.readString(result.metadataPath());
            assertTrue(metadata.contains("\"exportContours\": false"));
            assertTrue(metadata.contains("\"exportHeightmap\": true"));
        }
    }

    @Test
    void factsHitPaintsStorageCategoryColor() throws Exception {
        // Storage id 1 -> OCEAN, while the noise sampler would say PLAINS.
        TerrainMapExporter.BiomeFacts facts = new TerrainMapExporter.BiomeFacts(
                (blockX, blockZ) -> (short) 1,
                new TerrainMapExporter.IdTableResolver(
                        new TerrainCategory[]{null, TerrainCategory.OCEAN},
                        new short[]{0, 50}));
        exportAndCheck(facts, TerrainCategory.OCEAN);
    }

    @Test
    void probeMissFallsBackToNoiseSampler() throws Exception {
        // Unsamped chunk: the probe answers null for every pixel.
        TerrainMapExporter.BiomeFacts facts = new TerrainMapExporter.BiomeFacts(
                (blockX, blockZ) -> null,
                new TerrainMapExporter.IdTableResolver(
                        new TerrainCategory[]{null, TerrainCategory.OCEAN},
                        new short[]{0, 50}));
        exportAndCheck(facts, TerrainCategory.PLAINS);
    }

    @Test
    void unknownStorageIdFallsBackToNoiseSampler() throws Exception {
        // Misaligned storage id 7 is outside the resolver table.
        TerrainMapExporter.BiomeFacts facts = new TerrainMapExporter.BiomeFacts(
                (blockX, blockZ) -> (short) 7,
                new TerrainMapExporter.IdTableResolver(
                        new TerrainCategory[]{null, TerrainCategory.OCEAN},
                        new short[]{0, 50}));
        exportAndCheck(facts, TerrainCategory.PLAINS);
    }

    /**
     * Both height probes stay untouched when neither contours nor the
     * heightmap consume the height field, and run exactly once per tile when
     * contours are on (32x32 pixels = one 64x64 tile).
     */
    @Test
    void heightChannelIsSkippedWhenNothingConsumesIt() throws Exception {
        final int[] batchCalls = {0};
        final int[] pixelCalls = {0};
        TerrainMapExporter.BatchHeightProbe probe = new TerrainMapExporter.BatchHeightProbe() {
            @Override
            public void fillGrid(int originX, int originZ, int step, int width, int height, int[] out,
                                 java.util.function.BooleanSupplier cancelled) {
                batchCalls[0]++;
                java.util.Arrays.fill(out, 0);
            }

            @Override
            public Integer heightAt(int blockX, int blockZ) {
                pixelCalls[0]++;
                return null;
            }
        };
        TerrainMapExporter exporter = new TerrainMapExporter(2);

        TerrainMapExporter.Result skipped = exporter.export(
                tinySpec(), plainsSampler(), TerrainMapExporter.categories(null),
                probe, null, null, Y_MIN, Y_MAX, tempDir, "skip_", () -> false, p -> { });
        org.junit.jupiter.api.Assertions.assertEquals(0, batchCalls[0],
                "batch height probe must not run without a height consumer");
        org.junit.jupiter.api.Assertions.assertEquals(0, pixelCalls[0],
                "per-pixel height probe must not run without a height consumer");
        org.junit.jupiter.api.Assertions.assertTrue(
                Files.readString(skipped.metadataPath()).contains("\"heightSource\": \"none\""),
                "metadata must record that no height field was requested");

        TerrainExportSpec contours = new TerrainExportSpec(256, 16, 0, 0, true, 10);
        exporter.export(contours, plainsSampler(), TerrainMapExporter.categories(null),
                probe, null, null, Y_MIN, Y_MAX, tempDir, "contours_", () -> false, p -> { });
        org.junit.jupiter.api.Assertions.assertEquals(1, batchCalls[0],
                "one fillGrid per tile: 32x32 pixels is a single tile");
        org.junit.jupiter.api.Assertions.assertEquals(0, pixelCalls[0],
                "the batch probe wins over the per-pixel probe");
    }

    /** Progress reports are one per tile now; the pixel total must stay exact. */
    @Test
    void progressTotalCoversEveryPixel() throws Exception {
        // 384/8*2 = 96 -> 96x96 pixels = 4 tiles of 64x64.
        TerrainExportSpec spec = new TerrainExportSpec(384, 8, 0, 0, false, 1);
        // Workers report concurrently; plain fields would lose updates exactly
        // like a lost 4096 report (the production consumer is an AtomicLong).
        java.util.concurrent.atomic.AtomicLong sum = new java.util.concurrent.atomic.AtomicLong();
        java.util.concurrent.atomic.AtomicInteger maxChunk = new java.util.concurrent.atomic.AtomicInteger();
        TerrainMapExporter exporter = new TerrainMapExporter(2);
        exporter.export(spec, plainsSampler(), TerrainMapExporter.categories(null),
                null, null, null, Y_MIN, Y_MAX, tempDir, "progress_", () -> false,
                pixels -> {
                    sum.addAndGet(pixels);
                    maxChunk.accumulateAndGet((int) pixels, Math::max);
                });
        org.junit.jupiter.api.Assertions.assertEquals(96L * 96L, sum.get(),
                "progress must sum to width*height");
        org.junit.jupiter.api.Assertions.assertEquals(64 * 64, maxChunk.get(),
                "reports are per tile, so a chunk is at most one tile");
    }
}
