package caeruleusTait.world.preview.client.gui.widgets;

import caeruleusTait.world.preview.backend.storage.PreviewSection;
import caeruleusTait.world.preview.backend.storage.PreviewSectionFull;
import caeruleusTait.world.preview.backend.storage.PreviewStorage;
import caeruleusTait.world.preview.backend.terrain.ContourRenderer;
import caeruleusTait.world.preview.backend.terrain.HillshadeRenderer;
import caeruleusTait.world.preview.backend.terrain.NoiseTerrainOverlay;
import caeruleusTait.world.preview.backend.terrain.TerrainPalette;
import com.mojang.blaze3d.platform.NativeImage;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;

import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Headless micro-benchmark for the client-side raster / shading pipeline.
 *
 * <p>The engine itself needs a live {@code PreviewDisplay}/{@code Minecraft},
 * so this measure the same loops over the same data structures without a game.
 * It is a development tool, not a test: every case is gated behind
 * {@code WP_RENDER_BENCH=true} and skipped in normal runs.
 *
 * <pre>
 * WP_RENDER_BENCH=true python C:/tmp/wp-opt-20261213/wpt.py test 26.3 fabric \
 *     --override C:/tmp/wp-opt-20261213/override/render-26.3 \
 *     method:caeruleusTait.world.preview.client.gui.widgets.RenderPipelineBench#baseRasterLoop
 * </pre>
 */
class RenderPipelineBench {

    private static final int TEX_W = 854;
    private static final int TEX_H = 480;
    private static final int WARMUP = 6;
    private static final int REPEATS = 9;

    static volatile long SINK;

    @Test
    void nativeImageProbe() {
        try (NativeImage image = new NativeImage(NativeImage.Format.RGBA, 16, 16, true)) {
            image.fillRect(0, 0, 16, 16, 0xFF204060);
            System.out.println("[RPB] NativeImage headless: ok, pixel="
                    + Integer.toHexString(image.getPixel(1, 1)));
        } catch (Throwable t) {
            System.out.println("[RPB] NativeImage headless: unavailable (" + t + ")");
        }
        assertTrue(true);
    }

    /**
     * Replica of {@code updateTexture}'s BIOMES branch and Z-run batching over
     * real sections.  Deltas: colour tables are constant, gap/selection paths
     * are folded away.  Variants: none (colour + reads only), fillRect (the
     * production sink), rowWrite (a reused IntBuffer over the native pointer).
     */
    @Test
    void baseRasterLoop() {
        requireBench();
        final int palette = 256;
        final int[] colorMap = new int[palette];
        for (int i = 0; i < palette; i++) {
            colorMap[i] = 0xFF000000 | (int) ((i * 2654435761L >>> 8) & 0xFFFFFF);
        }
        final int[] grayscale = new int[palette];
        for (int i = 0; i < palette; i++) {
            final int g = Math.max(32, Math.min(224, ((colorMap[i] >>> 16 & 255)
                    + (colorMap[i] >>> 8 & 255) + (colorMap[i] & 255)) / 3));
            grayscale[i] = 0xFF000000 | (g << 16) | (g << 8) | g;
        }

        NativeImage image = null;
        try {
            image = new NativeImage(NativeImage.Format.RGBA, TEX_W, TEX_H, true);
            image.fillRect(0, 0, 1, 1, 0);
        } catch (Throwable t) {
            System.out.println("[RPB] baseRasterLoop: NativeImage unavailable, stub only (" + t + ")");
        }
        final NativeImage img = image;
        try {
            for (int expand : new int[]{1, 2, 4}) {
                for (int runLen : new int[]{1, 8, 64}) {
                    final int sectionsX = (TEX_W + 64 * expand - 1) / (64 * expand);
                    final int sectionsZ = (TEX_H + 64 * expand - 1) / (64 * expand);
                    final List<PreviewSection> sections = makeSections(sectionsX, sectionsZ, runLen);
                    final List<PreviewSection.AccessData> windows = windows(sections);
                    bench("raster-e" + expand + "-L" + runLen + "-none",
                            () -> rasterPass(sections, windows, colorMap, grayscale, expand, 0, null, sectionsX));
                    bench("raster-e" + expand + "-L" + runLen + "-fillRect",
                            () -> rasterPass(sections, windows, colorMap, grayscale, expand, 1, img, sectionsX));
                    if (img != null) {
                        bench("raster-e" + expand + "-L" + runLen + "-rowWrite",
                                () -> rasterPass(sections, windows, colorMap, grayscale, expand, 2, img, sectionsX));
                    }
                }
            }
        } finally {
            if (image != null) {
                image.close();
            }
        }
    }

    private static final int SECTIONS_X = 14;
    private static final int SECTIONS_Z = 8;

    private static List<PreviewSection> makeSections(int sectionsX, int sectionsZ, int runLen) {
        final List<PreviewSection> sections = new ArrayList<>(sectionsX * sectionsZ);
        for (int sz = 0; sz < sectionsZ; sz++) {
            for (int sx = 0; sx < sectionsX; sx++) {
                final PreviewSection section = new PreviewSectionFull(sx * 64, sz * 64);
                for (int z = 0; z < 64; z++) {
                    for (int x = 0; x < 64; x++) {
                        final int h = (sx * 64 + x) * 73856093 ^ (sz * 64 + z / runLen) * 19349663;
                        section.set(x, z, (short) ((h >>> 8) & 0xFF));
                    }
                }
                sections.add(section);
            }
        }
        return sections;
    }

    private static List<PreviewSection.AccessData> windows(List<PreviewSection> sections) {
        final List<PreviewSection.AccessData> res = new ArrayList<>(sections.size());
        for (PreviewSection section : sections) {
            res.add(section.calcQuartOffsetData(section.quartX(), section.quartZ(),
                    section.quartX() + 64, section.quartZ() + 64));
        }
        return res;
    }

    /**
     * @param sink 0 = no writes, 1 = fillRect, 2 = row buffer writes
     */
    private static long rasterPass(List<PreviewSection> sections,
                                   List<PreviewSection.AccessData> windows,
                                   int[] colorMap, int[] grayscale, int expand, int sink,
                                   NativeImage image, int sectionsX) {
        final int texWidth = TEX_W;
        final int texHeight = TEX_H;
        final int[] row = sink == 2 ? new int[texWidth] : null;
        final IntBuffer pixels = sink == 2
                ? MemoryUtil.memIntBuffer(image.getPointer(), texWidth * texHeight) : null;
        long acc = 0;
        int texX = 0;
        for (int i = 0; i < sections.size(); i++) {
            final PreviewSection data = sections.get(i);
            final PreviewSection.AccessData access = windows.get(i);
            final int startZ = (i / sectionsX) * 64 * expand;
            texX = (i % sectionsX) * 64 * expand;
            if (texX >= texWidth) {
                continue;
            }
            for (int x = access.minX(); x < access.maxX(); x++) {
                if (texX >= texWidth) {
                    break;
                }
                final int paintW = Math.min(expand, texWidth - texX);
                int texZ = startZ;
                int batchStartZ = texZ;
                int batchEndZ = texZ;
                int batchColor = 0xFF000000;
                boolean batchActive = false;
                for (int z = access.minZ(); z < access.maxZ(); z++) {
                    final short rawData = data.get(x, z);
                    int color = 0xFF000000;
                    if (rawData >= 0 && rawData < colorMap.length) {
                        color = colorMap[rawData];
                        acc += rawData;
                    }
                    final int w = Math.min(texWidth - texX, expand);
                    final int h = Math.min(texHeight - texZ, expand);
                    if (batchActive && color == batchColor && w == expand && h == expand) {
                        batchEndZ += expand;
                    } else {
                        if (batchActive && batchEndZ > batchStartZ) {
                            acc += flush(image, pixels, row, texX, batchStartZ,
                                    Math.min(texHeight - batchStartZ, batchEndZ - batchStartZ),
                                    paintW, batchColor, sink);
                        }
                        batchStartZ = texZ;
                        batchColor = color;
                        batchEndZ = texZ + h;
                        batchActive = true;
                    }
                    texZ += expand;
                }
                if (batchActive && batchEndZ > batchStartZ) {
                    acc += flush(image, pixels, row, texX, batchStartZ,
                            Math.min(texHeight - batchStartZ, batchEndZ - batchStartZ),
                            paintW, batchColor, sink);
                }
                texX += expand;
            }
        }
        SINK = acc;
        return acc;
    }

    private static long flush(NativeImage image, IntBuffer pixels, int[] row,
                              int x, int y, int h, int w, int color, int sink) {
        if (sink == 0) {
            return 1;
        }
        if (sink == 1) {
            if (x >= TEX_W || y >= TEX_H) {
                System.out.println("[RPB] clamp: x=" + x + " y=" + y + " w=" + w + " h=" + h);
                return 1;
            }
            image.fillRect(x, y, Math.min(w, TEX_W - x), Math.min(h, TEX_H - y), color);
            return 1;
        }
        final int nativeColor = (color & 0xFF00FF00) | ((color >>> 16) & 0xFF) | ((color & 0xFF) << 16);
        for (int dy = 0; dy < h; dy++) {
            final int base = (y + dy) * TEX_W + x;
            pixels.put(base, nativeColor);
            for (int dx = 1; dx < w; dx++) {
                pixels.put(base + dx, nativeColor);
            }
        }
        return 1;
    }

    /** Hillshade pass alone, at the field sizes the engine uses. */
    @Test
    void heightShade() {
        requireBench();
        final HillshadeRenderer renderer = new HillshadeRenderer(315f, 45f, 0.3f, 1f, 0.5f, true);
        for (int[] size : new int[][]{{854, 480}, {427, 240}, {214, 120}}) {
            short[] heights = terrainHeights(size[0], size[1]);
            byte[] out = new byte[size[0] * size[1]];
            for (float scale : new float[]{1f, 4f}) {
                bench("hillshade-" + size[0] + "x" + size[1] + "-s" + (int) scale,
                        () -> renderer.render(heights, size[0], size[1], scale, out)[0]);
            }
        }
    }

    private static short[] terrainHeights(int w, int h) {
        final short[] heights = new short[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                heights[y * w + x] = (short) (60
                        + Math.sin(x * 0.07) * 12 + Math.cos(y * 0.11) * 9
                        + Math.sin((x + y) * 0.021) * 25);
            }
        }
        return heights;
    }

    /**
     * Replica of the biome shading post-process: slope + optional palette +
     * shade LUT blend, over the full field.  Reports the production loop and
     * its components separately so the profile attributes the cost.
     */
    @Test
    void heightPostProcess() {
        requireBench();
        final int fw = TEX_W;
        final int fh = TEX_H;
        final short[] heights = terrainHeights(fw, fh);
        final int[] colors = new int[fw * fh];
        final int[] paletteColors = new int[fw * fh];
        for (int i = 0; i < colors.length; i++) {
            colors[i] = 0xFF000000 | (i * 2654435761L > 0 ? (int) ((i * 2654435761L >>> 8) & 0xFFFFFF) : 0);
            paletteColors[i] = colors[i];
        }
        final byte[] shade = new byte[fw * fh];
        for (int i = 0; i < shade.length; i++) {
            shade[i] = (byte) (128 + (i * 31 & 63));
        }
        final HillshadeRenderer.ShadeLut lut = new HillshadeRenderer.ShadeLut(128, true);
        final int yMin = -64;
        final int seaLevel = 63;
        final float cellBlocks = 4f;
        final float[] slopes = new float[fw * fh];
        for (int i = 0; i < slopes.length; i++) {
            slopes[i] = (i % 37) * 0.05f;
        }

        bench("post-slopeOnly", () -> {
            long acc = 0;
            for (int fy = 1; fy < fh - 1; fy++) {
                for (int fx = 1; fx < fw - 1; fx++) {
                    final float dx = (heights[fy * fw + fx + 1] - heights[fy * fw + fx - 1]) / (2 * cellBlocks);
                    final float dz = (heights[(fy + 1) * fw + fx] - heights[(fy - 1) * fw + fx]) / (2 * cellBlocks);
                    slopes[fy * fw + fx] = (float) Math.sqrt(dx * dx + dz * dz);
                    acc += (long) (slopes[fy * fw + fx] * 1000);
                }
            }
            SINK = acc;
            return acc;
        });
        bench("post-paletteColor", () -> {
            long acc = 0;
            for (int i = 0; i < paletteColors.length; i++) {
                paletteColors[i] = TerrainPalette.color(heights[i], slopes[i], seaLevel);
                acc += paletteColors[i];
            }
            SINK = acc;
            return acc;
        });
        final TerrainPalette.Lut paletteLut = new TerrainPalette.Lut(yMin, yMin + 2047, seaLevel);
        bench("post-paletteLutColor", () -> {
            long acc = 0;
            for (int i = 0; i < paletteColors.length; i++) {
                paletteColors[i] = paletteLut.color(heights[i], slopes[i]);
                acc += paletteColors[i];
            }
            SINK = acc;
            return acc;
        });
        bench("post-shadeLut", () -> {
            long acc = 0;
            for (int i = 0; i < colors.length; i++) {
                colors[i] = lut.apply(colors[i], shade[i]);
                acc += colors[i];
            }
            SINK = acc;
            return acc;
        });
        bench("post-productionPaletteLoop", () -> productionPost(heights, paletteColors, shade, lut,
                fw, fh, yMin, seaLevel, cellBlocks, true));
        bench("post-productionPaletteLutLoop", () -> productionPostLut(heights, paletteColors, shade,
                lut, paletteLut, fw, fh, yMin, cellBlocks));
        bench("post-productionPlainLoop", () -> productionPost(heights, paletteColors, shade, lut,
                fw, fh, yMin, seaLevel, cellBlocks, false));
    }

    /** Verbatim copy of the per-cell body of applyHeightmapPostProcessing. */
    private static long productionPost(short[] heights, int[] colors, byte[] shade,
                                       HillshadeRenderer.ShadeLut lut, int fw, int fh,
                                       int yMin, int seaLevel, float cellBlocks, boolean palette) {
        long acc = 0;
        for (int fy = 0; fy < fh; fy++) {
            for (int fx = 0; fx < fw; fx++) {
                final int idx = fy * fw + fx;
                int baseColor = colors[idx];
                if (baseColor == 0) {
                    continue;
                }
                if (palette) {
                    final float slope = heightSlope(heights, fx, fy, fw, fh, cellBlocks);
                    baseColor = TerrainPalette.color(heights[idx] + yMin, slope, seaLevel);
                }
                colors[idx] = lut.apply(baseColor, shade[idx]);
                acc += colors[idx];
            }
        }
        SINK = acc;
        return acc;
    }

    /** Same loop with the precomputed height-only palette tables. */
    private static long productionPostLut(short[] heights, int[] colors, byte[] shade,
                                          HillshadeRenderer.ShadeLut lut, TerrainPalette.Lut palette,
                                          int fw, int fh, int yMin, float cellBlocks) {
        long acc = 0;
        for (int fy = 0; fy < fh; fy++) {
            for (int fx = 0; fx < fw; fx++) {
                final int idx = fy * fw + fx;
                int baseColor = colors[idx];
                if (baseColor == 0) {
                    continue;
                }
                final float slope = heightSlope(heights, fx, fy, fw, fh, cellBlocks);
                baseColor = palette.color(heights[idx] + yMin, slope);
                colors[idx] = lut.apply(baseColor, shade[idx]);
                acc += colors[idx];
            }
        }
        SINK = acc;
        return acc;
    }

    private static float heightSlope(short[] heights, int fx, int fy, int fw, int fh, float cellBlocks) {
        final int xm = Math.max(0, fx - 1);
        final int xp = Math.min(fw - 1, fx + 1);
        final int ym = Math.max(0, fy - 1);
        final int yp = Math.min(fh - 1, fy + 1);
        float dx = 0f;
        float dz = 0f;
        if (xp > xm) {
            dx = (heights[fy * fw + xp] - heights[fy * fw + xm]) / ((xp - xm) * cellBlocks);
        }
        if (yp > ym) {
            dz = (heights[yp * fw + fx] - heights[ym * fw + fx]) / ((yp - ym) * cellBlocks);
        }
        return (float) Math.sqrt(dx * dx + dz * dz);
    }

    /** NativeImagePixelSink row-run transfer, dither and non-dither. */
    @Test
    void sinkWrite() {
        requireBench();
        final NativeImagePixelSink sink = new NativeImagePixelSink();
        try (NativeImage image = new NativeImage(NativeImage.Format.RGBA, TEX_W, TEX_H, true)) {
            for (int expand : new int[]{1, 4}) {
                final int fw = TEX_W / expand;
                final int fh = TEX_H / expand;
                final int[] colors = new int[fw * fh];
                for (int i = 0; i < colors.length; i++) {
                    colors[i] = i % 11 == 0 ? 0 : (0xFF000000 | (int) ((i * 2654435761L >>> 8) & 0xFFFFFF));
                }
                for (boolean dither : new boolean[]{false, true}) {
                    bench("sink-e" + expand + (dither ? "-dither" : "-plain"),
                            () -> {
                                sink.write(image, colors, fw, fh, expand, dither);
                                return 1;
                            });
                }
            }
        }
    }

    /** Marching-squares contour overlay. */
    @Test
    void contours() {
        requireBench();
        final int fw = TEX_W;
        final int fh = TEX_H;
        final short[] heights = terrainHeights(fw, fh);
        final int[] colors = new int[fw * fh];
        Arrays.fill(colors, 0xFF204060);
        final ContourRenderer renderer = new ContourRenderer(10, true, 0xC08B4513, 0x608B6914);
        bench("contours-854x480", () -> {
            renderer.render(heights, colors, fw, fh);
            return colors[0];
        });
    }

    /** Noise-view terrain overlay, fed by real section reads (land case). */
    @Test
    void noiseOverlay() {
        requireBench();
        final int side = 64;
        final PreviewSection heights = new PreviewSectionFull(0, 0);
        for (int z = 0; z < 64; z++) {
            for (int x = 0; x < 64; x++) {
                heights.set(x, z, (short) (50 + ((x * 7 + z * 13) % 40)));
            }
        }
        final int seaLevel = 63;
        final int quartStride = 1;
        final PreviewSection.AccessData access = heights.calcQuartOffsetData(0, 0, 64, 64);
        bench("noiseOverlay-land", () -> {
            long acc = 0;
            for (int z = 1; z < side - 1; z++) {
                for (int x = 1; x < side - 1; x++) {
                    final int h = heights.get(x, z);
                    final int east = heights.get(x + 1, z);
                    final int west = heights.get(x - 1, z);
                    final int south = heights.get(x, z + 1);
                    final int north = heights.get(x, z - 1);
                    acc += NoiseTerrainOverlay.apply(0xFF3A6E8C, h, east, west, south, north,
                            NoiseTerrainOverlay.UNKNOWN_HEIGHT, NoiseTerrainOverlay.UNKNOWN_HEIGHT,
                            NoiseTerrainOverlay.UNKNOWN_HEIGHT, NoiseTerrainOverlay.UNKNOWN_HEIGHT,
                            seaLevel);
                }
            }
            SINK = acc;
            return acc;
        });
        arrayOverlayBench(214, seaLevel);

        // Production shape: preload the 64x64 window once, then read the grid.
        final short[] grid = new short[64 * 64];
        bench("noiseOverlay-sectionGrid", () -> {
            for (int gi = 0; gi < 64; gi++) {
                for (int gj = 0; gj < 64; gj++) {
                    grid[gj * 64 + gi] = heights.get(gi, gj);
                }
            }
            long acc = 0;
            for (int gj = 1; gj < 63; gj++) {
                for (int gi = 1; gi < 63; gi++) {
                    acc += PreviewRenderEngine.applyNoiseOverlayFromGrid(
                            0xFF3A6E8C, grid, gi, gj, 64, 64, seaLevel);
                }
            }
            SINK = acc;
            return acc;
        });
    }

    /** Same arithmetic, neighbours from a flat array: isolates storage reads. */
    private static void arrayOverlayBench(int side, int seaLevel) {
        final short[] field = new short[side * side];
        for (int z = 0; z < side; z++) {
            for (int x = 0; x < side; x++) {
                field[z * side + x] = (short) (50 + ((x * 7 + z * 13) % 40));
            }
        }
        bench("noiseOverlay-array", () -> {
            long acc = 0;
            for (int z = 1; z < side - 1; z++) {
                for (int x = 1; x < side - 1; x++) {
                    final int i = z * side + x;
                    acc += NoiseTerrainOverlay.apply(0xFF3A6E8C, field[i], field[i + 1], field[i - 1],
                            field[i + side], field[i - side],
                            NoiseTerrainOverlay.UNKNOWN_HEIGHT, NoiseTerrainOverlay.UNKNOWN_HEIGHT,
                            NoiseTerrainOverlay.UNKNOWN_HEIGHT, NoiseTerrainOverlay.UNKNOWN_HEIGHT,
                            seaLevel);
                }
            }
            SINK = acc;
            return acc;
        });
    }

    /** Minimap regenerate: full-layer bounds are already resolved by the caller. */
    @Test
    void minimapFill() throws Exception {
        requireBench();
        caeruleusTait.world.preview.testing.TestBootstrap.installWorldPreview();
        final PreviewStorage storage = new PreviewStorage(-64, 320);
        final int sectionsX = 12, sectionsZ = 9;
        final int rasterW = 359, rasterH = 227;
        for (int sz = 0; sz < sectionsZ; sz++) {
            for (int sx = 0; sx < sectionsX; sx++) {
                final PreviewSection section = storage.section4(sx * 64, 0, sz * 64, PreviewStorage.FLAG_BIOME);
                for (int z = 0; z < 64; z++) {
                    for (int x = 0; x < 64; x++) {
                        int gx = sx * 64 + x, gz = sz * 64 + z;
                        section.set(x, z, (short) ((gx * 3 + gz * 7 + gx * gz * 5 + (gx >>> 3)) & 0xFF));
                    }
                }
            }
        }
        final int[] colorMap = new int[256];
        for (int i = 0; i < 256; i++) {
            colorMap[i] = 0xFF000000 | (int) (((i * 2654435761L >>> 8) & 0xFF) * 0x010101);
        }
        final int spanX = sectionsX * 64 * 4, spanZ = sectionsZ * 64 * 4;
        final int[] expectedPixels = new int[rasterW * rasterH];
        long expectedChecksum = 1;
        for (int py = 0; py < rasterH; py++) for (int px = 0; px < rasterW; px++) {
            int qx = (int) (((2L * px + 1) * spanX) / (2L * rasterW)) >> 2;
            int qz = (int) (((2L * py + 1) * spanZ) / (2L * rasterH)) >> 2;
            int expected = colorMap[(qx * 3 + qz * 7 + qx * qz * 5 + (qx >>> 3)) & 0xFF];
            expectedPixels[py * rasterW + px] = expected;
            expectedChecksum = expectedChecksum * 31 + expected;
        }
        try (NativeImage image = new NativeImage(NativeImage.Format.RGBA, rasterW, rasterH, true)) {
            final double[] ms = new double[REPEATS];
            for (int round = -WARMUP; round < REPEATS; round++) {
                // Prepare OUTSIDE timing on every warmup/measured round. Alpha=0
                // cannot equal any opaque fixture colour, so a no-op fill fails.
                image.fillRect(0, 0, rasterW, rasterH, 0x00123456);
                final long start = System.nanoTime();
                // Fixture section4(..., 0, ...) stores block Y=0, not Y=63.
                storage.fillMinimapImage(0, 0, 0, spanX, spanZ, colorMap, image, rasterW, rasterH);
                final long elapsed = System.nanoTime() - start;
                // Validate OUTSIDE timing on EVERY round, not just a prefilled
                // image after all rounds. Detect partial writes as well as no-op fills.
                long actualChecksum = 1;
                for (int py = 0; py < rasterH; py++) for (int px = 0; px < rasterW; px++) {
                    int actual = image.getPixel(px, py);
                    org.junit.jupiter.api.Assertions.assertEquals(expectedPixels[py * rasterW + px], actual,
                            "minimap round=" + round + ", pixel=" + px + "," + py);
                    actualChecksum = actualChecksum * 31 + actual;
                }
                org.junit.jupiter.api.Assertions.assertEquals(expectedChecksum, actualChecksum);
                SINK = actualChecksum;
                if (round >= 0) ms[round] = elapsed / 1_000_000.0;
            }
            Arrays.sort(ms);
            System.out.println(String.format(Locale.ROOT, "[RPB] %-34s median=%7.3f ms  min=%7.3f  max=%7.3f",
                    "minimap-359x227", ms[REPEATS / 2], ms[0], ms[REPEATS - 1]));
        }
    }

    // --- plumbing ---

    private interface Body {
        long run();
    }

    private static void bench(String name, Body body) {
        for (int i = 0; i < WARMUP; i++) {
            body.run();
        }
        final double[] ms = new double[REPEATS];
        for (int i = 0; i < REPEATS; i++) {
            final long t0 = System.nanoTime();
            body.run();
            ms[i] = (System.nanoTime() - t0) / 1_000_000.0;
        }
        Arrays.sort(ms);
        System.out.println(String.format(Locale.ROOT, "[RPB] %-34s median=%7.3f ms  min=%7.3f  max=%7.3f",
                name, ms[REPEATS / 2], ms[0], ms[REPEATS - 1]));
    }

    private static void requireBench() {
        assumeTrue("true".equalsIgnoreCase(System.getenv("WP_RENDER_BENCH")),
                "set WP_RENDER_BENCH=true to run the render pipeline bench");
    }
}
