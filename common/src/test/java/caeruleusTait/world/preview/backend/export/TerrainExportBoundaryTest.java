package caeruleusTait.world.preview.backend.export;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.IntBinaryOperator;
import java.util.function.LongConsumer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Int-coordinate support boundaries, deliberately separate from the ordinary stride tests. */
class TerrainExportBoundaryTest {
    @TempDir
    Path tempDir;

    private static final int RADIUS = 520;
    private static final int BPP = 8;
    private static final int RAW_SPAN = 30_000;
    // A genuine integer bilinear field: its mixed difference is nonzero.
    private static final IntBinaryOperator CROSS = (x, z) -> 20 + 2 * x + 3 * z + x * z;
    // Nonlinear integer field whose interpolated heights survive PNG grayscale without quantization.
    private static final IntBinaryOperator PNG_FIELD = (x, z) -> 16 + x * z / 128 + x / 16 + z / 16;
    private static final BiPredicate<Integer, Integer> ALL = (x, z) -> true;
    private static final BiPredicate<Integer, Integer> PARTIAL = (x, z) ->
            !(x >= 56 && x <= 72 && z >= 56 && z <= 72) && Math.floorMod(x + 3 * z, 13) != 0;

    @Test
    void witnessDistinguishesLegalTileFromAlreadyInvalidRequestExtent() {
        long origin = (long) Integer.MAX_VALUE - 500 - RADIUS;
        assertEquals(2_147_482_627L, origin);
        assertEquals(2_147_483_139L, origin + 64 * BPP);
        assertEquals(2_147_483_643L, origin + 127 * BPP);
        assertTrue(origin + 129 * BPP > Integer.MAX_VALUE,
                "the request's own final output is a pre-existing overflow, not part of this fix");
        for (int stride : new int[]{2, 3, 4}) {
            int first = 64 / stride;
            int last = (127 + stride - 1) / stride;
            long oldLast = origin + 64 * BPP + (63 / stride) * stride * BPP;
            long haloLast = origin + (long) last * stride * BPP;
            assertTrue(oldLast <= Integer.MAX_VALUE, "old tile-local batch fit");
            assertTrue(haloLast > Integer.MAX_VALUE, "new halo caused the regression");
            assertTrue(origin + (long) first * stride * BPP <= Integer.MAX_VALUE);
        }
        // MIN cannot be reached by right/bottom halo in a legal tile. The
        // corresponding regression is stride 3's PRECEDING support node.
        long minOrigin = (long) Integer.MIN_VALUE - 509;
        assertTrue(minOrigin + 64 * BPP >= Integer.MIN_VALUE);
        assertTrue(minOrigin + 63 * BPP < Integer.MIN_VALUE);
    }

    @Test
    void legalBoundaryTilesKeepRealDataAndExactCrossTermHeights() throws Exception {
        // Only the isolated legal tiles are tested for these already-invalid
        // full extents. No assertion blesses wrapped output pixels elsewhere.
        for (boolean xAxis : new boolean[]{true, false}) {
            for (boolean maximum : new boolean[]{true, false}) {
                int center = maximum ? Integer.MAX_VALUE - 500 : Integer.MIN_VALUE + 11;
                for (int stride = 1; stride <= 4; stride++) {
                    TerrainExportSpec spec = spec(xAxis ? center : -103, xAxis ? -87 : center, stride);
                    int[][] tasks = xAxis ? new int[][]{{64, 64}, {64, 0}} : new int[][]{{64, 64}, {0, 64}};
                    for (boolean partial : new boolean[]{false, true}) {
                        BiPredicate<Integer, Integer> known = partial ? PARTIAL : ALL;
                        for (boolean stored : new boolean[]{false, true}) {
                            List<TileView> single = null;
                            for (int workers : new int[]{1, 4}) {
                                StrictProbe probe = new StrictProbe(spec, CROSS, known, workers == 4);
                                AtomicLong progress = new AtomicLong();
                                List<TileView> actual = sampleTiles(spec, tasks, workers, probe, stored, progress);
                                for (int i = 0; i < tasks.length; i++) {
                                    assertTile(spec, tasks[i], actual.get(i), CROSS, known, stored ? 50 : 0);
                                }
                                assertEquals(8192, progress.get(), "support nodes never advance output progress");
                                assertEquals(2, probe.calls.size(), "one successful legal batch per tile");
                                assertEquals(0, probe.scalarCalls.get(), "legal batch must not fall to estimates");
                                assertCalls(spec, probe);
                                if (workers == 1) single = actual;
                                else {
                                    assertTrue(probe.overlapped.get(), "two batch calls actually overlapped");
                                    for (int i = 0; i < actual.size(); i++) {
                                        assertArrayEquals(single.get(i).heights(), actual.get(i).heights());
                                        assertEquals(single.get(i).realCount(), actual.get(i).realCount());
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    void fullyLegalExtentsMatchWholeImageOracleAtAllFourEdgesAndNegativeOrigin() throws Exception {
        int low = Integer.MIN_VALUE + RADIUS;
        int high = Integer.MAX_VALUE - RADIUS;
        int[][] centers = {{low, -87}, {high, -87}, {-103, low}, {-103, high}, {-103, -87}};
        for (int[] center : centers) for (int stride = 1; stride <= 4; stride++) {
            TerrainExportSpec spec = spec(center[0], center[1], stride);
            assertTrue(originX(spec) >= Integer.MIN_VALUE && originZ(spec) >= Integer.MIN_VALUE);
            assertTrue(originX(spec) + (long) (spec.imageWidth() - 1) * BPP <= Integer.MAX_VALUE);
            assertTrue(originZ(spec) + (long) (spec.imageHeight() - 1) * BPP <= Integer.MAX_VALUE);
            HeightOracle expectedField = new HeightOracle(spec, PNG_FIELD, PARTIAL);
            byte[] singleHeight = null, singleColor = null;
            for (int workers : new int[]{1, 4}) {
                StrictProbe probe = new StrictProbe(spec, PNG_FIELD, PARTIAL, workers == 4);
                AtomicLong progress = new AtomicLong();
                var result = new TerrainMapExporter(workers).export(spec, (x, z) -> null,
                        TerrainMapExporter.categories(null), probe, null, null, 0, 255,
                        tempDir, "boundary_", () -> false, progress::addAndGet);
                JsonObject meta = JsonParser.parseString(Files.readString(result.metadataPath())).getAsJsonObject();
                Path heightPath = result.pngPath().resolveSibling(
                        result.pngPath().getFileName().toString().replace(".png", "_height.png"));
                BufferedImage image = ImageIO.read(heightPath.toFile());
                BufferedImage colors = ImageIO.read(result.pngPath().toFile());
                int expectedReal = 0;
                for (int z = 0; z < image.getHeight(); z++) for (int x = 0; x < image.getWidth(); x++) {
                    Integer expected = expectedField.at(x, z);
                    assertEquals(expected == null ? 0 : expected.intValue(), image.getRaster().getSample(x, z, 0),
                            "lossless height oracle stride=" + stride + ", pixel=" + x + "," + z);
                    assertEquals(TerrainCategory.UNKNOWN.argbColor(), colors.getRGB(x, z));
                    if (x % stride == 0 && z % stride == 0 && PARTIAL.test(x, z)) expectedReal++;
                }
                assertEquals(expectedReal, meta.get("realHeightPixels").getAsInt());
                assertTrue(expectedReal > 0, "not an all-estimate expectation");
                assertEquals("mixed", meta.get("heightSource").getAsString());
                assertEquals(spec.totalWork(), meta.getAsJsonObject("categoryPixels").get("UNKNOWN").getAsLong());
                assertEquals(spec.totalWork(), progress.get());
                assertEquals(9, probe.calls.size());
                assertEquals(0, probe.scalarCalls.get());
                assertCalls(spec, probe);
                if (workers == 1) {
                    singleHeight = Files.readAllBytes(heightPath);
                    singleColor = Files.readAllBytes(result.pngPath());
                } else {
                    assertTrue(probe.overlapped.get());
                    assertArrayEquals(singleHeight, Files.readAllBytes(heightPath));
                    assertArrayEquals(singleColor, Files.readAllBytes(result.pngPath()));
                }
            }
        }
    }

    @Test
    void adjacentBatchFailureAndCallLocalMissingHaloDoNotContaminateOtherTile() throws Exception {
        // Batch availability is local, not globally memoized. A tile's missing
        // shared node stays missing there even when its neighbour knows it;
        // a failed neighbour falls back only for its own output pixels.
        for (int stride = 1; stride <= 4; stride++) {
            TerrainExportSpec spec = spec(-103, -87, stride);
            int shared = ((63 + stride - 1) / stride) * stride;
            for (boolean failRight : new boolean[]{false, true}) {
                for (int workers : new int[]{1, 4}) {
                    StrictProbe probe = new StrictProbe(spec, CROSS, ALL, workers == 4);
                    probe.failRight = failRight;
                    probe.missingOnLeft = failRight ? -1 : shared;
                    AtomicLong progress = new AtomicLong();
                    var tiles = sampleTiles(spec, new int[][]{{0, 0}, {64, 0}}, workers, probe, false, progress);
                    BiPredicate<Integer, Integer> leftKnown = failRight ? ALL : (x, z) -> x != shared;
                    assertTile(spec, new int[]{0, 0}, tiles.get(0), CROSS, leftKnown, 0);
                    assertTile(spec, new int[]{64, 0}, tiles.get(1), CROSS, failRight ? (x, z) -> false : ALL, 0);
                    assertEquals(failRight ? 4096 : 0, probe.scalarCalls.get(),
                            "null scalar fallback on a failed batch; no assertion of the old scalar real-count bug");
                    assertEquals(8192, progress.get());
                    assertEquals(2, probe.calls.size());
                    if (!failRight && stride > 1) {
                        assertEquals(1, probe.missingSharedCalls.get(), "left tile saw the shared node as missing");
                        assertEquals(1, probe.knownSharedCalls.get(), "right tile independently filled that node");
                    }
                    if (workers == 4) assertTrue(probe.overlapped.get());
                }
            }
        }
    }

    private static TerrainExportSpec spec(int centerX, int centerZ, int stride) {
        return new TerrainExportSpec(RADIUS, BPP, centerX, centerZ, false, 10, 0, true,
                TerrainExportColorMode.CATEGORY, 64, stride);
    }

    private static long originX(TerrainExportSpec spec) {
        return (long) spec.centerX() - spec.coverageRadius();
    }

    private static long originZ(TerrainExportSpec spec) {
        return (long) spec.centerZ() - spec.coverageRadius();
    }

    /** Whole-image legal node list, independent of tile bounds and exporter helpers. */
    private static NavigableMap<Integer, Integer> weights(long origin, int length, int stride, int pixel) {
        NavigableMap<Integer, Integer> nodes = new TreeMap<>();
        for (int node = 0; node < length; node += stride) {
            long block = origin + (long) node * BPP;
            if (block >= Integer.MIN_VALUE && block <= Integer.MAX_VALUE) nodes.put(node, 0);
        }
        NavigableMap<Integer, Integer> result = new TreeMap<>();
        Integer before = nodes.floorKey(pixel), after = nodes.ceilingKey(pixel);
        if (before == null && after == null) return result;
        if (before == null) result.put(after, stride);
        else if (after == null || before.equals(after)) result.put(before, stride);
        else {
            result.put(before, after - pixel);
            result.put(after, pixel - before);
        }
        return result;
    }

    private static final class HeightOracle {
        final List<NavigableMap<Integer, Integer>> xs = new ArrayList<>();
        final List<NavigableMap<Integer, Integer>> zs = new ArrayList<>();
        final IntBinaryOperator field;
        final BiPredicate<Integer, Integer> known;

        HeightOracle(TerrainExportSpec spec, IntBinaryOperator field, BiPredicate<Integer, Integer> known) {
            this.field = field;
            this.known = known;
            for (int pixel = 0; pixel < spec.imageWidth(); pixel++) {
                xs.add(weights(originX(spec), spec.imageWidth(), spec.heightSampleStride(), pixel));
            }
            for (int pixel = 0; pixel < spec.imageHeight(); pixel++) {
                zs.add(weights(originZ(spec), spec.imageHeight(), spec.heightSampleStride(), pixel));
            }
        }

        Integer at(int x, int z) {
            long sum = 0, total = 0;
            for (var zw : zs.get(z).entrySet()) for (var xw : xs.get(x).entrySet()) {
                if (!known.test(xw.getKey(), zw.getKey())) continue;
                long w = (long) xw.getValue() * zw.getValue();
                sum += w * field.applyAsInt(xw.getKey(), zw.getKey());
                total += w;
            }
            return total == 0 ? null : (int) Math.round((double) sum / total);
        }
    }

    private static void assertTile(TerrainExportSpec spec, int[] task, TileView tile, IntBinaryOperator field,
                                   BiPredicate<Integer, Integer> known, int fallback) {
        HeightOracle expectedField = new HeightOracle(spec, field, known);
        int expectedReal = 0;
        for (int row = 0; row < 64; row++) for (int col = 0; col < 64; col++) {
            int x = task[0] + col, z = task[1] + row;
            Integer expected = expectedField.at(x, z);
            assertEquals(expected == null ? fallback : expected.intValue(), tile.heights()[row * 64 + col] & 0xFFFF,
                    "exact raw height center=" + spec.centerX() + "," + spec.centerZ()
                            + ", stride=" + spec.heightSampleStride() + ", pixel=" + x + "," + z);
            if (x % spec.heightSampleStride() == 0 && z % spec.heightSampleStride() == 0 && known.test(x, z)) {
                expectedReal++;
            }
            assertEquals(fallback == 50 ? TerrainCategory.OCEAN.argbColor() : TerrainCategory.UNKNOWN.argbColor(),
                    tile.pixels()[row * 64 + col]);
        }
        assertEquals(expectedReal, tile.realCount(), "only known output lattice nodes count, never halo");
        assertEquals(4096, tile.stats()[fallback == 50 ? TerrainCategory.OCEAN.ordinal() : TerrainCategory.UNKNOWN.ordinal()]);
    }

    private static void assertCalls(TerrainExportSpec spec, StrictProbe probe) {
        int stride = spec.heightSampleStride();
        for (int[] call : probe.calls) {
            long x = (call[0] - originX(spec)) / BPP, z = (call[1] - originZ(spec)) / BPP;
            assertEquals(0, x % stride, "keep X lattice phase");
            assertEquals(0, z % stride, "keep Z lattice phase");
            assertEquals(BPP * stride, call[2], "never clamp/move individual nodes");
            assertTrue(x >= 0 && z >= 0);
            assertTrue(x + (long) (call[3] - 1) * stride < spec.imageWidth());
            assertTrue(z + (long) (call[4] - 1) * stride < spec.imageHeight());
        }
    }

    private static final class StrictProbe implements TerrainMapExporter.BatchHeightProbe {
        final TerrainExportSpec spec;
        final IntBinaryOperator field;
        final BiPredicate<Integer, Integer> known;
        final List<int[]> calls = Collections.synchronizedList(new ArrayList<>());
        final AtomicLong scalarCalls = new AtomicLong();
        final CountDownLatch entered;
        final java.util.concurrent.atomic.AtomicBoolean overlapped = new java.util.concurrent.atomic.AtomicBoolean();
        final AtomicInteger entrants = new AtomicInteger();
        final AtomicInteger missingSharedCalls = new AtomicInteger();
        final AtomicInteger knownSharedCalls = new AtomicInteger();
        boolean failRight;
        int missingOnLeft = -1;

        StrictProbe(TerrainExportSpec spec, IntBinaryOperator field, BiPredicate<Integer, Integer> known,
                    boolean requireOverlap) {
            this.spec = spec;
            this.field = field;
            this.known = known;
            entered = requireOverlap ? new CountDownLatch(2) : null;
        }

        @Override
        public void fillGrid(int originX, int originZ, int step, int width, int height, int[] out,
                             BooleanSupplier cancelled) throws Exception {
            calls.add(new int[]{originX, originZ, step, width, height});
            // Mirror NoiseHeightSampler26's long endpoint guard, but fail the
            // test (not a swallowed Exception) on an illegal batch request.
            assertTrue(width > 0 && height > 0 && step > 0);
            assertTrue(originX + (long) (width - 1) * step <= Integer.MAX_VALUE, "illegal X halo");
            assertTrue(originZ + (long) (height - 1) * step <= Integer.MAX_VALUE, "illegal Z halo");
            int px = Math.toIntExact((originX - originX(spec)) / BPP);
            int pz = Math.toIntExact((originZ - originZ(spec)) / BPP);
            assertEquals(originX(spec) + (long) px * BPP, originX, "no wrapped mathematical X origin");
            assertEquals(originZ(spec) + (long) pz * BPP, originZ, "no wrapped mathematical Z origin");
            int lastX = px + (width - 1) * spec.heightSampleStride();
            int lastZ = pz + (height - 1) * spec.heightSampleStride();
            assertTrue(originX(spec) + (long) px * BPP >= Integer.MIN_VALUE, "no wrapped MIN X support");
            assertTrue(originZ(spec) + (long) pz * BPP >= Integer.MIN_VALUE, "no wrapped MIN Z support");
            assertTrue(originX(spec) + (long) lastX * BPP <= Integer.MAX_VALUE);
            assertTrue(originZ(spec) + (long) lastZ * BPP <= Integer.MAX_VALUE);
            if (entered != null && entrants.incrementAndGet() <= 2) {
                entered.countDown();
                assertTrue(entered.await(10, TimeUnit.SECONDS), "two tiles must overlap; no timeout skip");
                overlapped.set(true);
            }
            if (failRight && px > 0) throw new Exception("deliberate right-tile batch failure");
            if (missingOnLeft >= px && missingOnLeft <= lastX) {
                if (px == 0) missingSharedCalls.incrementAndGet();
                else knownSharedCalls.incrementAndGet();
            }
            for (int z = 0; z < height; z++) for (int x = 0; x < width; x++) {
                int nodeX = px + x * spec.heightSampleStride();
                int nodeZ = pz + z * spec.heightSampleStride();
                if (known.test(nodeX, nodeZ) && !(px == 0 && nodeX == missingOnLeft)) {
                    out[z * width + x] = field.applyAsInt(nodeX, nodeZ);
                }
            }
        }

        @Override
        public Integer heightAt(int blockX, int blockZ) {
            scalarCalls.incrementAndGet();
            return null; // Same as the real batch-only sampler, not a convenient scalar rescue.
        }
    }

    private record TileView(short[] heights, int[] pixels, int realCount, long[] stats) {}

    /** Isolate a legal tile without assigning semantics to the invalid rest of its request. */
    private static List<TileView> sampleTiles(TerrainExportSpec spec, int[][] starts, int workers, StrictProbe probe,
                                              boolean stored, AtomicLong progress) throws Exception {
        if (workers == 4) assertTrue(Runtime.getRuntime().availableProcessors() >= 2,
                "run with -XX:ActiveProcessorCount=4 to exercise real multi-worker exports");
        Class<?> taskClass = Class.forName(TerrainMapExporter.class.getName() + "$TileTask");
        Constructor<?> constructor = taskClass.getDeclaredConstructor(int.class, int.class, int.class, int.class);
        constructor.setAccessible(true);
        Method sample = TerrainMapExporter.class.getDeclaredMethod("sampleTile", taskClass, TerrainExportSpec.class,
                TerrainMapExporter.BiomeSampler.class, TerrainMapExporter.TerrainColorSource.class,
                TerrainMapExporter.HeightProbe.class, TerrainMapExporter.BiomeFacts.class,
                int[].class, short[].class, int.class, int.class, int.class, BooleanSupplier.class, LongConsumer.class);
        sample.setAccessible(true);
        int imageWidth = spec.imageWidth();
        int[] colors = new int[imageWidth * spec.imageHeight()];
        short[] heights = new short[colors.length];
        var facts = stored ? new TerrainMapExporter.BiomeFacts((x, z) -> (short) 1,
                new TerrainMapExporter.IdTableResolver(new TerrainCategory[]{null, TerrainCategory.OCEAN},
                        new short[]{0, 50})) : null;
        var executor = Executors.newFixedThreadPool(workers);
        try {
            var futures = new ArrayList<java.util.concurrent.Future<TileView>>();
            for (int[] start : starts) {
                Object task = constructor.newInstance(start[0], start[1], 64, 64);
                futures.add(executor.submit(() -> {
                    try {
                        Object result = sample.invoke(null, task, spec, (TerrainMapExporter.BiomeSampler) (x, z) -> null,
                                TerrainMapExporter.categories(facts == null ? null : facts.resolver()), probe, facts,
                                colors, heights, imageWidth, 0, RAW_SPAN,
                                (BooleanSupplier) () -> false, (LongConsumer) progress::addAndGet);
                        int[] tileColors = new int[64 * 64];
                        short[] tileHeights = new short[tileColors.length];
                        for (int row = 0; row < 64; row++) {
                            int origin = (start[1] + row) * imageWidth + start[0];
                            System.arraycopy(colors, origin, tileColors, row * 64, 64);
                            System.arraycopy(heights, origin, tileHeights, row * 64, 64);
                        }
                        return new TileView(tileHeights, tileColors,
                                (int) component(result, "realHeightCount"), (long[]) component(result, "statCounts"));
                    } catch (InvocationTargetException e) {
                        if (e.getCause() instanceof Error error) throw error;
                        if (e.getCause() instanceof Exception exception) throw exception;
                        throw e;
                    }
                }));
            }
            List<TileView> results = new ArrayList<>();
            for (var future : futures) results.add(future.get(20, TimeUnit.SECONDS));
            return results;
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(20, TimeUnit.SECONDS), "no worker survives the test");
        }
    }

    private static Object component(Object record, String name) throws Exception {
        Method accessor = record.getClass().getDeclaredMethod(name);
        accessor.setAccessible(true);
        return accessor.invoke(record);
    }
}
