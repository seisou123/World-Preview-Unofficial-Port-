package caeruleusTait.world.preview.backend.export;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Direct real-height coverage is not interpolation support coverage or probe work. */
class TerrainExportHeightSourceTest {
    @TempDir
    Path tempDir;

    private static final int BPP = 8;
    private static final BiPredicate<Integer, Integer> ALL = (x, z) -> true;
    private static final BiPredicate<Integer, Integer> NONE = (x, z) -> false;
    // Contains points at/beyond both seams that do not all share either the
    // old tile-local phase or the global stride-3 phase.
    private static final BiPredicate<Integer, Integer> PARTIAL = (x, z) -> Math.floorMod(x + 3 * z, 7) != 0;

    @Test
    void scalarAnswersCountEveryOutputPixelIndependentlyOfStrideOrLatticePhase() throws Exception {
        // width 130 = 64 + 64 + 2: stride 3 formerly counted 45^2 local
        // nodes, then 44^2 global nodes, although all 16900 scalar answers
        // were unchanged. Both are wrong for the direct scalar path.
        for (int stride = 1; stride <= 4; stride++) {
            TerrainExportSpec spec = spec(stride, true);
            for (boolean stored : new boolean[]{false, true}) {
                for (boolean partial : new boolean[]{false, true}) {
                    BiPredicate<Integer, Integer> known = partial ? PARTIAL : ALL;
                    byte[] single = null;
                    for (int workers : new int[]{1, 4}) {
                        ScalarProbe probe = new ScalarProbe(spec, known, workers == 4);
                        Exported actual = run(spec, workers, probe, stored);
                        int expectedReal = 0;
                        for (int z = 0; z < 130; z++) for (int x = 0; x < 130; x++) {
                            boolean available = known.test(x, z);
                            assertEquals(available ? height(x, z) : stored ? 50 : 0, pixel(actual, x, z));
                            if (available) expectedReal++;
                        }
                        assertEquals(16900, probe.calls.get(), "scalar is queried exactly once per output pixel");
                        assertMetadata(spec, actual, expectedReal, partial ? "mixed" : "real", stored);
                        if (workers == 1) single = Files.readAllBytes(actual.heightPath());
                        else {
                            assertTrue(probe.gate.overlapped.get());
                            assertArrayEquals(single, Files.readAllBytes(actual.heightPath()));
                        }
                    }
                }
            }
        }
    }

    @Test
    void isolatedScalarAnswerOutsideBothOldAndGlobalPhaseStillCountsAsReal() throws Exception {
        // This pixel is off-lattice even at stride 2/3/4, including the final
        // two-pixel tile. A sole real answer must not be labeled estimated.
        BiPredicate<Integer, Integer> one = (x, z) -> x == 129 && z == 127;
        for (int stride = 1; stride <= 4; stride++) for (boolean stored : new boolean[]{false, true}) {
            TerrainExportSpec spec = spec(stride, true);
            ScalarProbe probe = new ScalarProbe(spec, one, false);
            Exported actual = run(spec, 1, probe, stored);
            assertEquals(height(129, 127), pixel(actual, 129, 127));
            assertEquals(stored ? 50 : 0, pixel(actual, 128, 127));
            assertMetadata(spec, actual, 1, "mixed", stored);
        }
    }

    @Test
    void failedBatchDiscardsItsPartialWritesAndCountsEverySuccessfulScalarAnswer() throws Exception {
        for (int stride = 1; stride <= 4; stride++) for (boolean stored : new boolean[]{false, true}) {
            TerrainExportSpec spec = spec(stride, true);
            for (boolean partialScalar : new boolean[]{false, true}) {
                BiPredicate<Integer, Integer> known = partialScalar ? PARTIAL : ALL;
                BatchProbe probe = new BatchProbe(spec, known, ALL, false, true, true);
                Exported actual = run(spec, 4, probe, stored);
                int expectedReal = 0;
                for (int z = 0; z < 130; z++) for (int x = 0; x < 130; x++) {
                    boolean available = known.test(x, z);
                    assertEquals(available ? height(x, z) : stored ? 50 : 0, pixel(actual, x, z));
                    if (available) expectedReal++;
                }
                assertEquals(9, probe.batchCalls.get());
                assertTrue(probe.gate.overlapped.get());
                assertEquals(16900, probe.scalarCalls.get());
                assertMetadata(spec, actual, expectedReal, partialScalar ? "mixed" : "real", stored);
            }
        }
    }

    @Test
    void successfulAndFailedTilesUseTheirOwnDirectAnswerCounts() throws Exception {
        for (int stride = 1; stride <= 4; stride++) for (boolean stored : new boolean[]{false, true}) {
            TerrainExportSpec spec = spec(stride, true);
            byte[] single = null;
            for (int workers : new int[]{1, 4}) {
                BatchProbe probe = new BatchProbe(spec, PARTIAL, ALL, true, false, workers == 4);
                Exported actual = run(spec, workers, probe, stored);
                int expectedReal = 0;
                for (int z = 0; z < 130; z++) for (int x = 0; x < 130; x++) {
                    // The middle X tile fails, all other tiles keep the batch.
                    boolean failed = x >= 64 && x < 128;
                    if (failed) {
                        boolean available = PARTIAL.test(x, z);
                        assertEquals(available ? height(x, z) : stored ? 50 : 0, pixel(actual, x, z));
                        if (available) expectedReal++;
                    } else {
                        assertEquals(batchHeight(spec, x, z, ALL).intValue(), pixel(actual, x, z));
                        if (x % stride == 0 && z % stride == 0) expectedReal++;
                    }
                }
                assertEquals(9, probe.batchCalls.get());
                assertEquals(64 * 130, probe.scalarCalls.get(), "fallback is confined to failed output tiles");
                assertMetadata(spec, actual, expectedReal, "mixed", stored);
                if (workers == 1) single = Files.readAllBytes(actual.heightPath());
                else {
                    assertTrue(probe.gate.overlapped.get());
                    assertArrayEquals(single, Files.readAllBytes(actual.heightPath()));
                }
            }
        }
    }

    @Test
    void partialSuccessfulBatchCountsKnownNodesOnlyAndNeverFillsHolesWithScalar() throws Exception {
        for (int stride = 1; stride <= 4; stride++) for (boolean stored : new boolean[]{false, true}) {
            TerrainExportSpec spec = spec(stride, true);
            // A missing patch gives fully unknown neighborhoods; isolated
            // misses also produce partially supported, renormalized outputs.
            BiPredicate<Integer, Integer> known = (x, z) -> PARTIAL.test(x, z)
                    && !(x >= 56 && x <= 72 && z >= 56 && z <= 72);
            BatchProbe probe = new BatchProbe(spec, ALL, known, false, false, true);
            Exported actual = run(spec, 4, probe, stored);
            int expectedReal = 0, derived = 0, estimated = 0;
            for (int z = 0; z < 130; z++) for (int x = 0; x < 130; x++) {
                Integer expected = batchHeight(spec, x, z, known);
                assertEquals(expected == null ? stored ? 50 : 0 : expected.intValue(), pixel(actual, x, z));
                boolean direct = x % stride == 0 && z % stride == 0 && known.test(x, z);
                if (direct) expectedReal++;
                else if (expected != null) derived++;
                else estimated++;
            }
            assertEquals(9, probe.batchCalls.get());
            assertTrue(probe.gate.overlapped.get());
            assertEquals(0, probe.scalarCalls.get(), "successful partial batch has no scalar hole-filling");
            assertTrue(estimated > 0);
            if (stride > 1) assertTrue(derived > 0, "derived real support is deliberately excluded from direct count");
            assertMetadata(spec, actual, expectedReal, "mixed", stored);
        }
    }

    @Test
    void missingProbeUnknownBatchAndScalarMissesAreEstimatesButUnusedHeightsAreNone() throws Exception {
        for (int stride = 1; stride <= 4; stride++) for (boolean stored : new boolean[]{false, true}) {
            for (int path = 0; path < 4; path++) {
                TerrainExportSpec spec = spec(stride, true);
                ScalarProbe scalar = new ScalarProbe(spec, NONE, false);
                BatchProbe batch = new BatchProbe(spec, ALL, NONE, false, false, false);
                // The fourth path is an exception, not a nullable scalar miss.
                TerrainMapExporter.HeightProbe throwing = (x, z) -> { throw new Exception("unavailable scalar"); };
                TerrainMapExporter.HeightProbe probe = switch (path) {
                    case 0 -> null;
                    case 1 -> scalar;
                    case 2 -> batch;
                    default -> throwing;
                };
                Exported actual = run(spec, 1, probe, stored);
                for (int z = 0; z < 130; z++) for (int x = 0; x < 130; x++) {
                    assertEquals(stored ? 50 : 0, pixel(actual, x, z));
                }
                assertMetadata(spec, actual, 0, "estimated", stored);
                if (path == 1) assertEquals(16900, scalar.calls.get());
                if (path == 2) {
                    assertEquals(9, batch.batchCalls.get());
                    assertEquals(0, batch.scalarCalls.get());
                }
            }
            TerrainExportSpec noHeights = spec(stride, false);
            AtomicInteger unexpected = new AtomicInteger();
            TerrainMapExporter.HeightProbe unused = (x, z) -> { unexpected.incrementAndGet(); return 100; };
            Exported actual = run(noHeights, 1, unused, stored);
            assertMetadata(noHeights, actual, 0, "none", stored);
            assertEquals(0, unexpected.get());
            assertTrue(Files.notExists(actual.heightPath()));
        }
    }

    private static TerrainExportSpec spec(int stride, boolean heights) {
        return new TerrainExportSpec(520, BPP, -103, -87, false, 10, 0, heights,
                TerrainExportColorMode.CATEGORY, 64, stride);
    }

    private static int height(int x, int z) {
        return 30 + x / 16 + z / 16 + x * z / 128;
    }

    /** Independent whole-image support oracle, no tile indices or exporter helpers. */
    private static Integer batchHeight(TerrainExportSpec spec, int x, int z, BiPredicate<Integer, Integer> known) {
        int stride = spec.heightSampleStride();
        int lastNode = (129 / stride) * stride;
        int left = Math.min((x / stride) * stride, lastNode);
        int top = Math.min((z / stride) * stride, lastNode);
        int right = Math.min(left + stride, lastNode);
        int bottom = Math.min(top + stride, lastNode);
        int fx = right == left ? 0 : x - left;
        int fz = bottom == top ? 0 : z - top;
        int[] xs = {left, right}, zs = {top, bottom};
        int[] wx = {stride - fx, fx}, wz = {stride - fz, fz};
        long sum = 0, total = 0;
        for (int iz = 0; iz < 2; iz++) for (int ix = 0; ix < 2; ix++) {
            if (!known.test(xs[ix], zs[iz])) continue;
            long weight = (long) wx[ix] * wz[iz];
            sum += height(xs[ix], zs[iz]) * weight;
            total += weight;
        }
        return total == 0 ? null : (int) Math.round((double) sum / total);
    }

    private record Exported(JsonObject meta, BufferedImage heights, Path heightPath, long progress) {}

    private Exported run(TerrainExportSpec spec, int workers, TerrainMapExporter.HeightProbe probe,
                         boolean stored) throws Exception {
        if (workers == 4) assertTrue(Runtime.getRuntime().availableProcessors() >= 2,
                "use -XX:ActiveProcessorCount=4 for the multi-worker cases");
        var facts = stored ? new TerrainMapExporter.BiomeFacts((x, z) -> (short) 1,
                new TerrainMapExporter.IdTableResolver(new TerrainCategory[]{null, TerrainCategory.OCEAN},
                        new short[]{0, 50})) : null;
        AtomicLong progress = new AtomicLong();
        var result = new TerrainMapExporter(workers).export(spec, (x, z) -> null,
                TerrainMapExporter.categories(facts == null ? null : facts.resolver()), probe, null, facts,
                0, 255, tempDir, "source_", () -> false, progress::addAndGet);
        Path heightPath = result.pngPath().resolveSibling(result.pngPath().getFileName().toString().replace(".png", "_height.png"));
        return new Exported(JsonParser.parseString(Files.readString(result.metadataPath())).getAsJsonObject(),
                spec.exportHeightmap() ? ImageIO.read(heightPath.toFile()) : null, heightPath, progress.get());
    }

    private static int pixel(Exported actual, int x, int z) {
        return actual.heights().getRaster().getSample(x, z, 0); // ySpan=255: no quantization blind spots.
    }

    private static void assertMetadata(TerrainExportSpec spec, Exported actual, int expectedReal,
                                       String source, boolean stored) {
        assertEquals(expectedReal, actual.meta().get("realHeightPixels").getAsInt());
        assertEquals(source, actual.meta().get("heightSource").getAsString());
        assertEquals(spec.totalWork(), actual.progress());
        assertEquals(spec.totalWork(), actual.meta().getAsJsonObject("categoryPixels")
                .get(stored ? "OCEAN" : "UNKNOWN").getAsLong());
        assertTrue(expectedReal >= 0 && expectedReal <= spec.totalWork());
    }

    private static final class OverlapGate {
        final CountDownLatch entered;
        final AtomicInteger entrants = new AtomicInteger();
        final AtomicBoolean overlapped = new AtomicBoolean();

        OverlapGate(boolean concurrent) {
            entered = concurrent ? new CountDownLatch(2) : null;
        }

        void await() throws InterruptedException {
            if (entered != null && entrants.incrementAndGet() <= 2) {
                entered.countDown();
                assertTrue(entered.await(10, TimeUnit.SECONDS), "two scalar tiles must overlap; no timeout skip");
                overlapped.set(true);
            }
        }
    }

    private static final class ScalarProbe implements TerrainMapExporter.HeightProbe {
        final TerrainExportSpec spec;
        final BiPredicate<Integer, Integer> known;
        final AtomicInteger calls = new AtomicInteger();
        final OverlapGate gate;

        ScalarProbe(TerrainExportSpec spec, BiPredicate<Integer, Integer> known, boolean concurrent) {
            this.spec = spec;
            this.known = known;
            gate = new OverlapGate(concurrent);
        }

        @Override
        public Integer heightAt(int blockX, int blockZ) throws InterruptedException {
            calls.incrementAndGet();
            gate.await();
            int x = (blockX - spec.minBlockX()) / BPP, z = (blockZ - spec.minBlockZ()) / BPP;
            return known.test(x, z) ? height(x, z) : null;
        }
    }

    private static final class BatchProbe implements TerrainMapExporter.BatchHeightProbe {
        final TerrainExportSpec spec;
        final BiPredicate<Integer, Integer> scalarKnown;
        final BiPredicate<Integer, Integer> batchKnown;
        final boolean failMiddle;
        final boolean failAll;
        final OverlapGate gate;
        final AtomicInteger batchCalls = new AtomicInteger();
        final AtomicInteger scalarCalls = new AtomicInteger();

        BatchProbe(TerrainExportSpec spec, BiPredicate<Integer, Integer> scalarKnown,
                   BiPredicate<Integer, Integer> batchKnown, boolean failMiddle, boolean failAll, boolean concurrent) {
            this.spec = spec;
            this.scalarKnown = scalarKnown;
            this.batchKnown = batchKnown;
            this.failMiddle = failMiddle;
            this.failAll = failAll;
            gate = new OverlapGate(concurrent);
        }

        @Override
        public void fillGrid(int originX, int originZ, int step, int width, int height, int[] out,
                             BooleanSupplier cancelled) throws Exception {
            batchCalls.incrementAndGet();
            gate.await();
            int firstX = (originX - spec.minBlockX()) / BPP, firstZ = (originZ - spec.minBlockZ()) / BPP;
            if (failAll || (failMiddle && firstX >= 60 && firstX < 120)) {
                java.util.Arrays.fill(out, 250); // Writes before an exception must never survive.
                throw new Exception("deliberate batch failure");
            }
            for (int z = 0; z < height; z++) for (int x = 0; x < width; x++) {
                int px = firstX + x * spec.heightSampleStride(), pz = firstZ + z * spec.heightSampleStride();
                if (batchKnown.test(px, pz)) out[z * width + x] = height(px, pz);
            }
        }

        @Override
        public Integer heightAt(int blockX, int blockZ) {
            scalarCalls.incrementAndGet();
            int x = (blockX - spec.minBlockX()) / BPP, z = (blockZ - spec.minBlockZ()) / BPP;
            return scalarKnown.test(x, z) ? height(x, z) : null;
        }
    }
}
