package caeruleusTait.world.preview.backend.export;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiPredicate;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Height-sampling-stride tests: the batch probe receives a coarse grid at
 * {@code bpp * stride}, exact grid nodes keep the stride-1 heights, only known
 * output batch nodes count as direct real heights, scalar answers count per
 * output pixel, and out-of-range strides are rejected by the spec.
 */
class TerrainExportStrideTest {

    @TempDir
    Path tempDir;

    private static final int Y_MIN = -64;
    private static final int Y_MAX = 320;

    /** Records every fillGrid call: (originX, originZ, step, width, height). */
    private static final class RecordingProbe implements TerrainMapExporter.BatchHeightProbe {
        final List<int[]> calls = Collections.synchronizedList(new ArrayList<>());

        @Override
        public void fillGrid(int originX, int originZ, int step, int width, int height, int[] out,
                             java.util.function.BooleanSupplier cancelled) {
            calls.add(new int[]{originX, originZ, step, width, height});
            for (int row = 0; row < height; row++) {
                for (int col = 0; col < width; col++) {
                    int x = originX + col * step;
                    int z = originZ + row * step;
                    out[row * width + col] = 100 + x / 16 + z / 16;
                }
            }
        }

        @Override
        public Integer heightAt(int blockX, int blockZ) {
            return 100 + blockX / 16 + blockZ / 16;
        }
    }

    private Path exportContours(int stride, RecordingProbe probe, String prefix) throws Exception {
        TerrainMapExporter exporter = new TerrainMapExporter(2);
        TerrainExportSpec spec = new TerrainExportSpec(256, 16, 0, 0, true, 10, 0, false,
                TerrainExportColorMode.CATEGORY, 64, stride);
        return exporter.export(spec, (blockX, blockZ) -> null,
                TerrainMapExporter.categories(null), probe, null, null,
                Y_MIN, Y_MAX, tempDir, prefix, () -> false, p -> { }).pngPath();
    }

    @Test
    void coarseGridIsRequestedAtTheStride() throws Exception {
        RecordingProbe probe = new RecordingProbe();
        exportContours(2, probe, "s2_");
        assertEquals(1, probe.calls.size(), "one 32x32-pixel tile is one fillGrid call");
        int[] call = probe.calls.get(0);
        assertEquals(32, call[2], "step doubles to bpp * stride");
        assertEquals(16, call[3], "width covers every 2nd pixel");
        assertEquals(16, call[4], "height covers every 2nd pixel");

        RecordingProbe probe4 = new RecordingProbe();
        exportContours(4, probe4, "s4_");
        assertEquals(64, probe4.calls.get(0)[2], "step quadruples to bpp * stride");
        assertEquals(8, probe4.calls.get(0)[3]);
    }

    @Test
    void onlyExactNodesCountAsRealHeights() throws Exception {
        RecordingProbe probe1 = new RecordingProbe();
        Path png1 = exportContours(1, probe1, "r1_");
        assertTrue(Files.readString(metadataFor(png1)).contains("\"heightSource\": \"real\""),
                "stride 1: every pixel is a real height");

        RecordingProbe probe2 = new RecordingProbe();
        Path png2 = exportContours(2, probe2, "r2_");
        assertTrue(Files.readString(metadataFor(png2)).contains("\"heightSource\": \"mixed\""),
                "stride 2: interpolated pixels are not real heights");
        assertTrue(Files.readString(metadataFor(png2)).contains("\"realHeightPixels\": 256"),
                "16x16 grid nodes of a 32x32 tile count as real");
    }

    @Test
    void strideIsRecordedInTheMetadata() throws Exception {
        RecordingProbe probe = new RecordingProbe();
        Path png = exportContours(4, probe, "m4_");
        assertTrue(Files.readString(metadataFor(png)).contains("\"heightSampleStride\": 4"));
    }

    @Test
    void outOfRangeStridesAreRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> new TerrainExportSpec(256, 16, 0, 0, false, 1, 0, false,
                        TerrainExportColorMode.CATEGORY, 64, 0));
        assertThrows(IllegalArgumentException.class,
                () -> new TerrainExportSpec(256, 16, 0, 0, false, 1, 0, false,
                        TerrainExportColorMode.CATEGORY, 64, 5));
    }

    @Test
    void nonNodePixelsCarryTheInterpolatedHeightNotTheEstimate() throws Exception {
        // Linear plane probe: worldY = 120 + blockX/16 + blockZ/16. At bpp 16
        // with minBlock (-256,-256) that is 88 + px + pz, so stride-2 node
        // (0,0) holds 88, node (2,0) holds 90, and pixel (1,0) must carry the
        // interpolated 89. The UNKNOWN-category estimate is 70: writing the
        // estimate at non-node pixels instead embeds biome-constant plateaus
        // under real node values, and every node/plateau gap straddles a minor
        // contour level -- the lattice-locked checkerboard of spurious lines.
        TerrainMapExporter exporter = new TerrainMapExporter(2);
        TerrainExportSpec spec = new TerrainExportSpec(256, 16, 0, 0, true, 10, 0, true,
                TerrainExportColorMode.CATEGORY, 64, 2);
        Path png = exporter.export(spec, (blockX, blockZ) -> null,
                TerrainMapExporter.categories(null), new PlaneProbe(), null, null,
                Y_MIN, Y_MAX, tempDir, "ip_", () -> false, p -> { }).pngPath();
        Path heightPng = png.resolveSibling(
                png.getFileName().toString().replace(".png", "_height.png"));
        BufferedImage image = ImageIO.read(heightPng.toFile());
        assertEquals(100, sample(image, 0, 0), "node (0,0) keeps the real 88 (offset 152)");
        assertEquals(101, sample(image, 1, 0),
                "non-node (1,0) carries the interpolated 89 (offset 153), not the estimate 70");
        assertEquals(104, sample(image, 3, 3),
                "cell center (3,3) is the bilinear mean of its four nodes");
    }

    /** worldY = 120 + blockX/16 + blockZ/16: a linear plane. */
    private static final class PlaneProbe implements TerrainMapExporter.BatchHeightProbe {
        @Override
        public void fillGrid(int originX, int originZ, int step, int width, int height, int[] out,
                             java.util.function.BooleanSupplier cancelled) {
            for (int row = 0; row < height; row++) {
                for (int col = 0; col < width; col++) {
                    out[row * width + col] = 120 + (originX + col * step) / 16 + (originZ + row * step) / 16;
                }
            }
        }

        @Override
        public Integer heightAt(int blockX, int blockZ) {
            return 120 + blockX / 16 + blockZ / 16;
        }
    }

    @Test
    void globalLinearPlaneHasNoTileSeamsBeforeAnyContourFiltering() throws Exception {
        // 64, 65, 128, 129 and 130 pixels: full/partial tiles including a final
        // tile smaller than the stride. Negative off-grid block origins must not
        // shift the lattice away from export pixel (0,0). Stride 3 also exercises
        // the phase that does not divide the 64px tile size.
        for (int radius : new int[]{256, 260, 512, 516, 520}) {
            for (int stride : new int[]{1, 2, 3, 4}) {
                TerrainExportSpec spec = seamSpec(radius, stride);
                byte[] singleHeight = null, singleTerrain = null;
                for (int workers : new int[]{1, 4}) {
                    LatticeProbe probe = new LatticeProbe(spec, (x, z) -> true, false);
                    AtomicLong progress = new AtomicLong();
                    var result = exportSeam(spec, workers, probe, null, progress, "plane_");
                    Path heightPath = heightFor(result.pngPath());
                    BufferedImage image = ImageIO.read(heightPath.toFile());
                    BufferedImage terrain = ImageIO.read(result.pngPath().toFile());
                    int lastNode = ((spec.imageWidth() - 1) / stride) * stride;
                    for (int z = 0; z < image.getHeight(); z++) for (int x = 0; x < image.getWidth(); x++) {
                        // An affine plane interpolates to itself across EVERY tile
                        // boundary. Only the final full-image lattice tail clamps.
                        int worldY = 20 + Math.min(x, lastNode) + Math.min(z, lastNode);
                        assertEquals(gray(worldY), sample(image, x, z),
                                "plane radius=" + radius + ", stride=" + stride + ", pixel=" + x + "," + z);
                        assertEquals(TerrainCategory.UNKNOWN.argbColor(), terrain.getRGB(x, z),
                                "height-only export must not rely on contour/component filtering");
                    }
                    int nodes = (spec.imageWidth() - 1) / stride + 1;
                    JsonObject meta = metadata(result);
                    assertEquals(nodes * nodes, meta.get("realHeightPixels").getAsInt(),
                            "only unique output lattice nodes count, not tile halos");
                    assertEquals(spec.totalWork(), meta.getAsJsonObject("categoryPixels").get("UNKNOWN").getAsLong(),
                            "halo must not add output samples/statistics");
                    assertEquals(spec.totalWork(), progress.get(), "halo probes must not increase progress");
                    assertProbeBounds(spec, probe);
                    if (workers == 1) {
                        singleHeight = Files.readAllBytes(heightPath);
                        singleTerrain = Files.readAllBytes(result.pngPath());
                    } else {
                        assertArrayEquals(singleHeight, Files.readAllBytes(heightPath), "worker-independent height PNG");
                        assertArrayEquals(singleTerrain, Files.readAllBytes(result.pngPath()), "worker-independent terrain PNG");
                    }
                }
            }
        }
    }

    @Test
    void missingCoarseCornersMatchGlobalNodeOracleAndPreserveFallbackCounts() throws Exception {
        for (int stride : new int[]{1, 2, 3, 4}) {
            TerrainExportSpec spec = seamSpec(520, stride);
            // A whole unknown neighbourhood crosses both 64px seams, while
            // scattered missing corners exercise weighted partial interpolation.
            BiPredicate<Integer, Integer> known = (x, z) -> !(x >= 56 && x <= 72 && z >= 56 && z <= 72)
                    && Math.floorMod(x + 3 * z, 13) != 0;
            List<NavigableMap<Integer, Integer>> weights = new ArrayList<>();
            for (int pixel = 0; pixel < spec.imageWidth(); pixel++) {
                weights.add(axisWeights(spec.imageWidth(), stride, pixel));
            }
            for (boolean storedFacts : new boolean[]{false, true}) {
                TerrainMapExporter.BiomeFacts facts = storedFacts ? oceanFacts() : null;
                byte[] single = null;
                for (int workers : new int[]{1, 4}) {
                    LatticeProbe probe = new LatticeProbe(spec, known, false);
                    AtomicLong progress = new AtomicLong();
                    var result = exportSeam(spec, workers, probe, facts, progress, "missing_");
                    BufferedImage image = ImageIO.read(heightFor(result.pngPath()).toFile());
                    int expectedReal = 0;
                    for (int z = 0; z < spec.imageHeight(); z++) for (int x = 0; x < spec.imageWidth(); x++) {
                        Integer height = globalNodeOracle(weights.get(x), weights.get(z), known);
                        int fallback = storedFacts ? 50 : 0;
                        assertEquals(gray(height == null ? fallback : height), sample(image, x, z),
                                "missing stride=" + stride + ", facts=" + storedFacts + ", pixel=" + x + "," + z);
                        if (x % stride == 0 && z % stride == 0 && known.test(x, z)) expectedReal++;
                    }
                    assertEquals(expectedReal, metadata(result).get("realHeightPixels").getAsInt());
                    assertEquals(spec.totalWork(), progress.get());
                    assertEquals(0, probe.scalarCalls.get(), "partial unknown batch must not trigger per-pixel probing");
                    assertProbeBounds(spec, probe);
                    if (workers == 1) single = Files.readAllBytes(heightFor(result.pngPath()));
                    else assertArrayEquals(single, Files.readAllBytes(heightFor(result.pngPath())));
                }
            }
        }
    }

    @Test
    void failedCoarseBatchStillFallsBackPerPixelWithoutCountingHaloAsOutput() throws Exception {
        for (int stride : new int[]{1, 2, 3, 4}) {
            TerrainExportSpec spec = seamSpec(520, stride);
            BiPredicate<Integer, Integer> known = (x, z) -> Math.floorMod(x + z, 11) != 0;
            LatticeProbe probe = new LatticeProbe(spec, known, true);
            AtomicLong progress = new AtomicLong();
            var result = exportSeam(spec, 4, probe, null, progress, "failed_");
            BufferedImage image = ImageIO.read(heightFor(result.pngPath()).toFile());
            int expectedReal = 0;
            for (int z = 0; z < spec.imageHeight(); z++) for (int x = 0; x < spec.imageWidth(); x++) {
                assertEquals(gray(known.test(x, z) ? 20 + x + z : 0), sample(image, x, z));
                if (known.test(x, z)) expectedReal++;
            }
            assertEquals(spec.totalWork(), probe.scalarCalls.get(), "failed batch falls back only for output pixels");
            assertEquals(spec.totalWork(), progress.get());
            assertEquals(expectedReal, metadata(result).get("realHeightPixels").getAsInt());
        }
    }

    private static TerrainExportSpec seamSpec(int radius, int stride) {
        return new TerrainExportSpec(radius, 8, -103, -87, false, 10, 0, true,
                TerrainExportColorMode.CATEGORY, 64, stride);
    }

    private TerrainMapExporter.Result exportSeam(TerrainExportSpec spec, int workers, LatticeProbe probe,
                                                  TerrainMapExporter.BiomeFacts facts, AtomicLong progress,
                                                  String prefix) throws Exception {
        return new TerrainMapExporter(workers).export(spec, (x, z) -> null,
                TerrainMapExporter.categories(facts == null ? null : facts.resolver()), probe, null, facts,
                Y_MIN, Y_MAX, tempDir, prefix, () -> false, progress::addAndGet);
    }

    private static TerrainMapExporter.BiomeFacts oceanFacts() {
        return new TerrainMapExporter.BiomeFacts((x, z) -> (short) 1,
                new TerrainMapExporter.IdTableResolver(new TerrainCategory[]{null, TerrainCategory.OCEAN},
                        new short[]{0, 50}));
    }

    private static final class LatticeProbe implements TerrainMapExporter.BatchHeightProbe {
        final TerrainExportSpec spec;
        final BiPredicate<Integer, Integer> known;
        final boolean failBatch;
        final List<int[]> calls = Collections.synchronizedList(new ArrayList<>());
        final AtomicLong scalarCalls = new AtomicLong();

        LatticeProbe(TerrainExportSpec spec, BiPredicate<Integer, Integer> known, boolean failBatch) {
            this.spec = spec;
            this.known = known;
            this.failBatch = failBatch;
        }

        @Override
        public void fillGrid(int originX, int originZ, int step, int width, int height, int[] out,
                             java.util.function.BooleanSupplier cancelled) throws Exception {
            calls.add(new int[]{originX, originZ, step, width, height});
            if (failBatch) throw new Exception("deliberate batch failure");
            for (int z = 0; z < height; z++) for (int x = 0; x < width; x++) {
                Integer value = height(originX + x * step, originZ + z * step);
                if (value != null) out[z * width + x] = value;
            }
        }

        @Override
        public Integer heightAt(int blockX, int blockZ) {
            scalarCalls.incrementAndGet();
            return height(blockX, blockZ);
        }

        private Integer height(int blockX, int blockZ) {
            int x = (blockX - spec.minBlockX()) / spec.blocksPerPixel();
            int z = (blockZ - spec.minBlockZ()) / spec.blocksPerPixel();
            if (known.test(x, z)) return 20 + x + z;
            return null;
        }
    }

    /** Independent, whole-image lattice reference: no tile coordinates or exporter helpers. */
    private static Integer globalNodeOracle(NavigableMap<Integer, Integer> xWeights,
                                             NavigableMap<Integer, Integer> zWeights,
                                             BiPredicate<Integer, Integer> known) {
        long sum = 0, weight = 0;
        for (var zw : zWeights.entrySet()) for (var xw : xWeights.entrySet()) {
            if (!known.test(xw.getKey(), zw.getKey())) continue;
            long w = (long) xw.getValue() * zw.getValue();
            sum += (20 + xw.getKey() + zw.getKey()) * w;
            weight += w;
        }
        return weight == 0 ? null : (int) Math.round((double) sum / weight);
    }

    private static NavigableMap<Integer, Integer> axisWeights(int length, int stride, int pixel) {
        NavigableMap<Integer, Integer> nodes = new TreeMap<>();
        for (int node = 0; node < length; node += stride) nodes.put(node, 0);
        Integer left = nodes.floorKey(pixel), right = nodes.ceilingKey(pixel);
        NavigableMap<Integer, Integer> weights = new TreeMap<>();
        if (right == null || right.equals(left)) weights.put(left, stride);
        else {
            weights.put(left, right - pixel);
            weights.put(right, pixel - left);
        }
        return weights;
    }

    private static void assertProbeBounds(TerrainExportSpec spec, LatticeProbe probe) {
        int stride = spec.heightSampleStride(), bpp = spec.blocksPerPixel();
        int tiles = (spec.imageWidth() + 63) / 64;
        assertEquals(tiles * tiles, probe.calls.size(), "one bounded batch per tile");
        long actualNodes = 0, axisNodes = 0;
        int lastNode = ((spec.imageWidth() - 1) / stride) * stride;
        for (int start = 0; start < spec.imageWidth(); start += 64) {
            int lastPixel = Math.min(start + 63, spec.imageWidth() - 1);
            int first = start - start % stride;
            int last = Math.min(lastNode, ((lastPixel + stride - 1) / stride) * stride);
            axisNodes += (last - first) / stride + 1;
        }
        for (int[] call : probe.calls) {
            int x = (call[0] - spec.minBlockX()) / bpp, z = (call[1] - spec.minBlockZ()) / bpp;
            assertEquals(0, x % stride, "batch lattice phase X");
            assertEquals(0, z % stride, "batch lattice phase Z");
            assertEquals(bpp * stride, call[2]);
            assertTrue(x >= 0 && z >= 0);
            assertTrue(x + (call[3] - 1) * stride <= lastNode, "no probes beyond full-image right edge");
            assertTrue(z + (call[4] - 1) * stride <= lastNode, "no probes beyond full-image bottom edge");
            assertTrue(call[3] <= (64 + stride - 1) / stride + 2, "bounded tile support width");
            assertTrue(call[4] <= (64 + stride - 1) / stride + 2, "bounded tile support height");
            actualNodes += (long) call[3] * call[4];
        }
        assertEquals(axisNodes * axisNodes, actualNodes, "support-node count includes only required tile halos");
    }

    private static JsonObject metadata(TerrainMapExporter.Result result) throws Exception {
        return JsonParser.parseString(Files.readString(result.metadataPath())).getAsJsonObject();
    }

    private static Path heightFor(Path png) {
        return png.resolveSibling(png.getFileName().toString().replace(".png", "_height.png"));
    }

    private static int gray(int worldY) {
        int offset = Math.max(0, Math.min(Y_MAX - Y_MIN, worldY - Y_MIN));
        return offset * 255 / (Y_MAX - Y_MIN);
    }

    private static int sample(BufferedImage image, int x, int y) {
        return image.getRaster().getSample(x, y, 0);
    }

    private static Path metadataFor(Path png) {
        return png.resolveSibling(png.getFileName().toString().replace(".png", ".json"));
    }
}
