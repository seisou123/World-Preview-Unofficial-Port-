package caeruleusTait.world.preview.backend.export;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.management.ThreadMXBean;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderOwner;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.biome.Biome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;
import java.util.zip.CRC32;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Same public export API against either frozen main; no game, worldgen, or test-only production hook. */
class TerrainExportImageWritePublicApiTest {
    private static final int BPP = 8;
    private static final int[] COLORS = {0xFF19354B, 0xFF812F53, 0xFF2A9D64, 0xFFF0B239};
    private static final short[] ESTIMATES = {31, 52, 73, 94};
    private static final int[] AREAS = {4, 128, 4096}; // 130²: corner, four edge strips, four full tiles
    private static final Holder<Biome> TWO = holder("test:two");
    private static final Holder<Biome> THREE = holder("test:three");

    @TempDir Path output;

    @Test
    void nonSymmetricColorAndHeightFieldsMatchTheOracleAcrossWorkerCounts() throws Exception {
        int parallelWorkers = Math.min(4, Runtime.getRuntime().availableProcessors());
        for (boolean contours : new boolean[]{false, true}) {
            for (boolean heightmap : new boolean[]{false, true}) {
                var spec = spec(130, contours, heightmap, 3);
                var one = runChecked(spec, 1);
                if (parallelWorkers > 1) {
                    var parallel = runChecked(spec, parallelWorkers);
                    assertArrayEquals(one.color(), parallel.color());
                    if (heightmap) assertArrayEquals(one.height(), parallel.height());
                    assertEquals(one.metadata(), parallel.metadata());
                }
                // The separate frozen runs can compare these fingerprints too.
                System.out.printf("TERRAIN-IMAGE-PARITY contours=%s heightmap=%s %s%n",
                        contours, heightmap, one.fingerprint());
            }
        }
    }

    private Capture runChecked(TerrainExportSpec spec, int workers) throws Exception {
        Fixture fixture = new Fixture(spec, true, workers > 1 ? workers : 0);
        TileProgress progress = new TileProgress();
        var result = fixture.export(workers, output, progress::accept);
        int width = spec.imageWidth();
        var color = ImageIO.read(result.pngPath().toFile());
        assertEquals(width, color.getWidth());
        assertEquals(width, color.getHeight());
        var height = spec.exportHeightmap() ? ImageIO.read(heightPath(result).toFile()) : null;
        if (height != null) {
            assertEquals(width, height.getWidth());
            assertEquals(width, height.getHeight());
        }
        int expectedReal = 0, expectedNoise = 0;
        long[] buckets = new long[COLORS.length];
        boolean needHeights = spec.exportContours() || spec.exportHeightmap();
        for (int z = 0; z < width; z++) for (int x = 0; x < width; x++) {
            int id = pixelId(x, z);
            buckets[id]++;
            if (id >= 2) expectedNoise++;
            if (!spec.exportContours()) assertEquals(COLORS[id], color.getRGB(x, z), pixel(x, z));
            int expectedHeight = ESTIMATES[id];
            if (x >= 64 && x < 128) {
                if (scalarKnown(x, z)) {
                    expectedReal++;
                    expectedHeight = terrainHeight(x, z);
                }
            } else {
                if (x % 3 == 0 && z % 3 == 0 && batchKnown(x, z)) expectedReal++;
                expectedHeight = expectedCoarseHeight(x, z, expectedHeight);
            }
            if (height != null) {
                // yMin=0/ySpan=255 makes grayscale lossless for these fixture heights.
                assertEquals(expectedHeight, height.getRaster().getSample(x, z, 0), pixel(x, z));
            }
        }
        Capture capture = capture(spec, result);
        JsonObject metadata = capture.metadata();
        assertEquals(needHeights ? "mixed" : "none", metadata.get("heightSource").getAsString());
        assertEquals(needHeights ? expectedReal : 0, metadata.get("realHeightPixels").getAsInt());
        assertEquals(spec.exportContours(), metadata.get("exportContours").getAsBoolean());
        assertEquals(spec.exportHeightmap(), metadata.get("exportHeightmap").getAsBoolean());
        assertEquals(3, metadata.get("heightSampleStride").getAsInt());
        assertEquals(9, fixture.bandCalls.get());
        assertEquals(expectedNoise, fixture.noiseCalls.get());
        assertEquals(needHeights ? 9 : 0, fixture.batchCalls.get());
        assertEquals(needHeights ? 64 * width : 0, fixture.scalarHeightCalls.get());
        var counts = metadata.getAsJsonObject("fixtureBuckets");
        for (int id = 0; id < buckets.length; id++) assertEquals(buckets[id], counts.get("id" + id).getAsLong());
        assertArrayEquals(new int[]{1, 4, 4}, progress.counts());
        assertTrue(Files.notExists(heightPath(result)) || spec.exportHeightmap());
        return capture;
    }

    @Test
    @Timeout(30)
    void cancellationWaitsForAnInterruptedWriterToLeave() throws Exception {
        assertDrainsWriter(false);
    }

    @Test
    @Timeout(30)
    void fatalTileFailureWaitsForAnInterruptedWriterToLeave() throws Exception {
        assertDrainsWriter(true);
    }

    private void assertDrainsWriter(boolean fatal) throws Exception {
        assumeTrue(!fatal || Runtime.getRuntime().availableProcessors() >= 2,
                "a fatal tile must run concurrently with the held writer");
        var spec = spec(130, false, false, 1);
        int minX = spec.minBlockX(), minZ = spec.minBlockZ();
        CountDownLatch entered = new CountDownLatch(1), interrupted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1), leaving = new CountDownLatch(1);
        AtomicBoolean cancel = new AtomicBoolean(), returned = new AtomicBoolean();
        AtomicInteger lateProgress = new AtomicInteger();
        AtomicReference<Thread> writer = new AtomicReference<>();
        AssertionError fatalFailure = new AssertionError("intentional fatal sampler failure");
        TerrainMapExporter.BiomeSampler sampler = (x, z) -> {
            if (x == minX + BPP && z == minZ) {
                // The first pixel of this tile has already been painted.
                writer.set(Thread.currentThread());
                entered.countDown();
                try {
                    await(release);
                } catch (InterruptedException expected) {
                    interrupted.countDown();
                    // A Future can be cancelled while this worker is still active.
                    // Do not let another interrupt stand in for release of the test gate.
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                    while (release.getCount() != 0) {
                        long remaining = deadline - System.nanoTime();
                        if (remaining <= 0) fail("held writer did not receive its release");
                        try {
                            assertTrue(release.await(remaining, TimeUnit.NANOSECONDS));
                        } catch (InterruptedException again) {
                            // Test the real exit fence, not the interrupt count.
                        }
                    }
                    Thread.currentThread().interrupt();
                } finally {
                    leaving.countDown();
                }
            } else if (fatal && x == minX + 64 * BPP && z == minZ) {
                await(entered);
                throw fatalFailure; // Checked exceptions would deliberately fall back.
            }
            return TWO;
        };
        var caller = Executors.newSingleThreadExecutor();
        try {
            var completion = caller.submit(() -> {
                try {
                    new TerrainMapExporter(4).export(spec, sampler, new FixtureColors(), null, null, null,
                            0, 255, output, "drain_", cancel::get,
                            pixels -> { if (returned.get()) lateProgress.incrementAndGet(); });
                    return (Throwable) null;
                } catch (Throwable failure) {
                    return failure;
                } finally {
                    returned.set(true);
                }
            });
            await(entered);
            if (!fatal) cancel.set(true);
            await(interrupted);
            assertEquals(1L, leaving.getCount(), "the interrupted writer is still in its callback");
            assertThrows(TimeoutException.class, () -> completion.get(100, TimeUnit.MILLISECONDS),
                    "a cancelled Future is not an export-exit fence");
            release.countDown();
            Throwable failure = completion.get(10, TimeUnit.SECONDS);
            if (fatal) assertSame(fatalFailure, failure);
            else assertInstanceOf(CancellationException.class, failure);
            assertEquals(0L, leaving.getCount());
            writer.get().join(TimeUnit.SECONDS.toMillis(5));
            assertFalse(writer.get().isAlive());
            assertEquals(0, lateProgress.get());
            try (var files = Files.list(output)) {
                assertEquals(0L, files.count(), "no final files, history, or .part files after abort");
            }
        } finally {
            release.countDown();
            caller.shutdownNow();
            assertTrue(caller.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    /** Opt-in: run this same test class against either frozen main. No output validation is timed. */
    @Test
    void benchmarkStubExportEndpointAndThreadAllocations() throws Exception {
        assumeTrue(Boolean.getBoolean("worldpreview.terrainImageWriteBench"), "opt-in stub export A/B");
        requireFourWorkers();
        int repeats = Integer.getInteger("worldpreview.terrainImageWriteBench.repeats", 20);
        int width = Integer.getInteger("worldpreview.terrainImageWriteBench.width", 1024);
        assertTrue(repeats == 20 || repeats == 40);
        assertTrue(width == 1024 || width == 2048 || width == 4096);
        var bean = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);
        assumeTrue(bean != null && bean.isThreadAllocatedMemorySupported(), "requires allocated-byte counters");
        boolean enabled = bean.isThreadAllocatedMemoryEnabled();
        if (!enabled) bean.setThreadAllocatedMemoryEnabled(true);
        try {
            for (boolean heights : new boolean[]{false, true}) for (int workers : new int[]{1, 4}) {
                var spec = spec(width, false, heights, 1);
                long[] nanos = new long[repeats], callerBytes = new long[repeats], workerBytes = new long[repeats];
                String fingerprint = null;
                for (int i = -5; i < repeats; i++) {
                    Fixture fixture = new Fixture(spec, false, 0);
                    TerrainMapExporter exporter = new TerrainMapExporter(workers);
                    WorkerAlloc meter = new WorkerAlloc(bean);
                    long before = bean.getCurrentThreadAllocatedBytes();
                    long started = System.nanoTime();
                    var result = fixture.export(exporter, output, meter::sample);
                    long elapsed = System.nanoTime() - started;
                    long allocated = bean.getCurrentThreadAllocatedBytes() - before;
                    long workerAllocated = meter.totalBytes();
                    assertEquals(spec.totalWork(), meter.totalPixels());
                    assertTrue(allocated >= 0 && workerAllocated > 0);
                    assertEquals(workers, meter.workers.size());
                    var capture = capture(spec, result);
                    String signature = capture.fingerprint();
                    if (fingerprint == null) fingerprint = signature;
                    else assertEquals(fingerprint, signature);
                    if (i >= 0) {
                        nanos[i] = elapsed;
                        callerBytes[i] = allocated;
                        workerBytes[i] = workerAllocated;
                    }
                    Files.delete(result.pngPath());
                    if (heights) Files.delete(heightPath(result));
                    Files.delete(result.metadataPath());
                    Files.deleteIfExists(output.resolve("history.jsonl"));
                }
                System.out.printf("TERRAIN-IMAGE-AB width=%d heights=%s workers=%d repeats=%d %s %s %s %s "
                                + "scope=stub-export-endpoint-includes-png-io-and-drain workerWindow=fresh-thread-to-last-tile-progress%n",
                        width, heights, workers, repeats, summary("Ns", nanos), summary("CallerBytes", callerBytes),
                        summary("WorkerBytes", workerBytes), fingerprint);
            }
        } finally {
            if (!enabled) bean.setThreadAllocatedMemoryEnabled(false);
        }
    }

    /** Fresh export pool each run: cumulative bytes on each worker at its last progress callback. */
    private static final class WorkerAlloc {
        final ThreadMXBean bean;
        final Map<Thread, Counter> workers = new ConcurrentHashMap<>();
        WorkerAlloc(ThreadMXBean bean) { this.bean = bean; }
        void sample(long pixels) {
            Counter counter = workers.computeIfAbsent(Thread.currentThread(), thread -> new Counter());
            counter.pixels += pixels;
            counter.bytes = bean.getCurrentThreadAllocatedBytes();
        }
        // Read only after export returned. The window includes fixture and meter work up to
        // the last sample, but omits the last tile's result/dispatch tail and thread teardown.
        long totalBytes() { return workers.values().stream().mapToLong(c -> c.bytes).sum(); }
        long totalPixels() { return workers.values().stream().mapToLong(c -> c.pixels).sum(); }
        private static final class Counter { long bytes, pixels; }
    }

    private static final class Fixture implements TerrainMapExporter.BatchHeightProbe, TerrainMapExporter.BiomeIdProbe {
        final TerrainExportSpec spec;
        final boolean failMiddle;
        final CountDownLatch firstTiles;
        final AtomicInteger bandCalls = new AtomicInteger(), noiseCalls = new AtomicInteger();
        final AtomicInteger batchCalls = new AtomicInteger(), scalarHeightCalls = new AtomicInteger();
        final TerrainMapExporter.TerrainColorSource colors = new FixtureColors();
        final TerrainMapExporter.BiomeFacts facts = new TerrainMapExporter.BiomeFacts(this,
                new TerrainMapExporter.IdTableResolver(new TerrainCategory[]{TerrainCategory.OCEAN, TerrainCategory.PLAINS},
                        Arrays.copyOf(ESTIMATES, 2)));

        Fixture(TerrainExportSpec spec, boolean failMiddle, int overlappingTiles) {
            this.spec = spec;
            this.failMiddle = failMiddle;
            this.firstTiles = overlappingTiles == 0 ? null : new CountDownLatch(overlappingTiles);
        }
        int x(int blockX) { return (blockX - spec.minBlockX()) / BPP; }
        int z(int blockZ) { return (blockZ - spec.minBlockZ()) / BPP; }
        TerrainMapExporter.Result export(int workers, Path dir, LongConsumer progress) throws Exception {
            return export(new TerrainMapExporter(workers), dir, progress);
        }
        TerrainMapExporter.Result export(TerrainMapExporter exporter, Path dir, LongConsumer progress) throws Exception {
            return exporter.export(spec, (bx, bz) -> {
                if (failMiddle) noiseCalls.incrementAndGet(); // no contended per-pixel counter in the benchmark
                return pixelId(x(bx), z(bz)) == 2 ? TWO : THREE;
            }, colors, this, null, facts, 0, 255, dir, "image_", () -> false, progress);
        }
        @Override public Short biomeIdAt(int blockX, int blockZ) {
            int id = pixelId(x(blockX), z(blockZ));
            return id < 2 ? (short) id : null;
        }
        @Override public boolean biomeIdBand(int ox, int oz, int step, int w, int h, short[] out,
                                             BooleanSupplier cancelled) throws InterruptedException {
            if (firstTiles != null && firstTiles.getCount() > 0) {
                firstTiles.countDown();
                await(firstTiles);
            }
            bandCalls.incrementAndGet();
            assertEquals(BPP, step);
            assertEquals(w * h, out.length);
            int x0 = x(ox), z0 = z(oz);
            for (int iz = 0; iz < h; iz++) for (int ix = 0; ix < w; ix++) {
                int id = pixelId(x0 + ix, z0 + iz);
                if (id < 2 && ((x0 + ix) & 1) == 0) out[iz * w + ix] = (short) id;
            }
            return true;
        }
        @Override public Integer heightAt(int blockX, int blockZ) {
            scalarHeightCalls.incrementAndGet();
            int x = x(blockX), z = z(blockZ);
            return scalarKnown(x, z) ? terrainHeight(x, z) : null;
        }
        @Override public void fillGrid(int ox, int oz, int step, int w, int h, int[] out,
                                       BooleanSupplier cancelled) throws Exception {
            batchCalls.incrementAndGet();
            int x0 = x(ox), z0 = z(oz), stride = spec.heightSampleStride();
            assertEquals(BPP * stride, step);
            assertEquals(w * h, out.length);
            if (failMiddle && x0 == 64 / stride * stride) {
                Arrays.fill(out, 254);
                throw new Exception("intentional partial height grid failure");
            }
            for (int iz = 0; iz < h; iz++) for (int ix = 0; ix < w; ix++) {
                int x = x0 + ix * stride, z = z0 + iz * stride;
                if (batchKnown(x, z)) out[iz * w + ix] = terrainHeight(x, z);
            }
        }
    }

    private static final class FixtureColors implements TerrainMapExporter.TerrainColorSource {
        @Override public int colorForId(short id) { return COLORS[id]; }
        @Override public int bucketForId(short id) { return id; }
        @Override public int colorForHolder(Holder<Biome> holder) { return COLORS[bucketForHolder(holder)]; }
        @Override public int bucketForHolder(Holder<Biome> holder) { return holder == TWO ? 2 : 3; }
        @Override public int bucketCount() { return COLORS.length; }
        @Override public String modeName() { return "asymmetric_fixture"; }
        @Override public long resolveHolder(Holder<Biome> holder) {
            int id = bucketForHolder(holder);
            return TerrainMapExporter.TerrainColorSource.pack(COLORS[id], id, ESTIMATES[id]);
        }
        @Override public void writeLegend(JsonObject metadata, long[] counts) {
            JsonObject buckets = new JsonObject();
            for (int i = 0; i < counts.length; i++) buckets.addProperty("id" + i, counts[i]);
            metadata.add("fixtureBuckets", buckets);
        }
    }

    private static int pixelId(int x, int z) { return (x / 7 + 3 * (z / 11) + x / 64 + 2 * (z / 64)) & 3; }
    private static boolean scalarKnown(int x, int z) { return (x + 2 * z) % 5 != 0; }
    private static boolean batchKnown(int x, int z) { return (x / 3 + 2 * (z / 3)) % 7 != 0; }
    private static int terrainHeight(int x, int z) { return 20 + (x / 4 + z / 7 + x * z / 173) % 200; }

    /** Whole-image stride-3 oracle, independent of tile layout and exporter helpers. */
    private static int expectedCoarseHeight(int x, int z, int fallback) {
        int x0 = x - x % 3, z0 = z - z % 3;
        int sum = 0, total = 0;
        for (int dz = 0; dz <= 3; dz += 3) for (int dx = 0; dx <= 3; dx += 3) {
            int qx = x0 + dx, qz = z0 + dz;
            if (qx > 129 || qz > 129 || !batchKnown(qx, qz)) continue;
            int weight = (3 - Math.abs(qx - x)) * (3 - Math.abs(qz - z));
            sum += weight * terrainHeight(qx, qz);
            total += weight;
        }
        return total == 0 ? fallback : (2 * sum + total) / (2 * total);
    }

    private static TerrainExportSpec spec(int width, boolean contours, boolean heightmap, int stride) {
        return new TerrainExportSpec(width * BPP / 2, BPP, -103, 216, contours, 10, 0, heightmap,
                TerrainExportColorMode.BIOMES, 64, stride);
    }

    private static Holder<Biome> holder(String id) {
        return Holder.Reference.createStandAlone(new HolderOwner<Biome>() {},
                ResourceKey.create(Registries.BIOME, ResourceLocation.parse(id)));
    }

    private static void requireFourWorkers() {
        assertTrue(Runtime.getRuntime().availableProcessors() >= 4,
                "use -XX:ActiveProcessorCount=4 for the one/four-worker comparison");
    }

    private static void await(CountDownLatch gate) throws InterruptedException {
        assertTrue(gate.await(10, TimeUnit.SECONDS), "export test gate timed out");
    }

    private static String pixel(int x, int z) { return "pixel (" + x + "," + z + ")"; }

    private static Path heightPath(TerrainMapExporter.Result result) {
        String file = result.pngPath().getFileName().toString();
        return result.pngPath().resolveSibling(file.substring(0, file.length() - 4) + "_height.png");
    }

    private static Capture capture(TerrainExportSpec spec, TerrainMapExporter.Result result) throws Exception {
        var metadata = JsonParser.parseString(Files.readString(result.metadataPath())).getAsJsonObject();
        assertNotNull(metadata.remove("timestamp"));
        byte[] height = null;
        if (spec.exportHeightmap()) {
            assertEquals(heightPath(result).getFileName().toString(),
                    metadata.getAsJsonObject("heightmap").remove("file").getAsString());
            height = Files.readAllBytes(heightPath(result));
        } else {
            assertFalse(metadata.has("heightmap"));
        }
        return new Capture(Files.readAllBytes(result.pngPath()), height, metadata);
    }

    private record Capture(byte[] color, byte[] height, JsonObject metadata) {
        String fingerprint() {
            return "color=" + signature(color) + " height=" + (height == null ? "none" : signature(height))
                    + " json=" + signature(metadata.toString().getBytes(StandardCharsets.UTF_8));
        }
        private static String signature(byte[] data) {
            CRC32 crc = new CRC32();
            crc.update(data);
            return "%d:%08x".formatted(data.length, crc.getValue());
        }
    }

    private static final class TileProgress {
        final AtomicInteger[] counts = {new AtomicInteger(), new AtomicInteger(), new AtomicInteger()};
        void accept(long pixels) {
            for (int i = 0; i < AREAS.length; i++) if (pixels == AREAS[i]) {
                counts[i].incrementAndGet();
                return;
            }
            fail("unexpected tile area " + pixels);
        }
        int[] counts() { return Arrays.stream(counts).mapToInt(AtomicInteger::get).toArray(); }
    }

    private static String summary(String unit, long[] values) {
        Arrays.sort(values);
        return "min" + unit + "=" + values[0] + " median" + unit + "=" + values[values.length / 2];
    }
}
