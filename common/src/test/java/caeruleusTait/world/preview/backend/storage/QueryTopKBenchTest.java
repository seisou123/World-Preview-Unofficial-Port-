package caeruleusTait.world.preview.backend.storage;

import caeruleusTait.world.preview.testing.TestBootstrap;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Opt in in the test JVM with -Dworldpreview.queryBench=true. Uses only existing public
 * query/storage APIs so this exact source also runs against pre-Top-K compiled classes.
 * Fixture construction, result checksums and reporting are outside the measured interval.
 */
@org.junit.jupiter.api.extension.ExtendWith(caeruleusTait.world.preview.testing.MinecraftBootstrapExtension.class)
class QueryTopKBenchTest {
    private static volatile Object sink;

    @Test
    void maximumRadiusDenseHitQueries() throws Exception {
        Assumptions.assumeTrue(Boolean.getBoolean("worldpreview.queryBench"), "explicit query benchmark only");
        TestBootstrap.installWorldPreview();
        PreviewStorage storage = denseStorage();
        SiteQuery.Criteria nearest = new SiteQuery.Criteria(0, 0, 0, (short) 1, true,
                Set.of((short) 1), Set.of(), Set.of());
        SiteQuery.Criteria flattest = new SiteQuery.Criteria(0, 0, 0, (short) 1, false,
                Set.of((short) 1), Set.of(), Set.of());
        for (int limit : new int[]{1, 256}) {
            measure("biome", limit, () -> MapTargetQuery.find(storage, MapTargetQuery.Kind.BIOME,
                    (short) 1, 0, 64, 0, 2048, limit, false, () -> false));
            measure("site-nearest", limit, () -> SiteQuery.find(storage,
                    0, 64, 0, 2048, limit, false, nearest, () -> false));
            measure("site-flattest", limit, () -> SiteQuery.find(storage,
                    0, 64, 0, 2048, limit, false, flattest, () -> false));
        }
    }

    private static PreviewStorage denseStorage() {
        PreviewStorage storage = new PreviewStorage(-64, 320);
        // Includes the complete radius-2048 biome square and each site's 5x5 height stencil.
        for (int cx = -129; cx <= 128; cx++) for (int cz = -129; cz <= 128; cz++) {
            ChunkPos chunk = new ChunkPos(cx, cz);
            PreviewSection biomes = storage.section4(chunk, 64, PreviewStorage.FLAG_BIOME);
            PreviewSection heights = storage.section4(chunk, 0, PreviewStorage.FLAG_HEIGHT);
            for (int ox = 0; ox < 4; ox++) for (int oz = 0; oz < 4; oz++) {
                int qx = cx * 4 + ox, qz = cz * 4 + oz;
                biomes.set(qx - biomes.quartX(), qz - biomes.quartZ(), (short) 1);
                heights.set(qx - heights.quartX(), qz - heights.quartZ(), (short) -12);
            }
            biomes.markCompleted(chunk);
            heights.markCompleted(chunk);
        }
        return storage;
    }

    private static void measure(String name, int limit, Supplier<?> query) {
        int warmups = Math.max(1, Integer.getInteger("worldpreview.queryBench.warmups", 6));
        int repeats = Math.max(1, Integer.getInteger("worldpreview.queryBench.repeats", 9));
        com.sun.management.ThreadMXBean allocation = allocationBean();
        long thread = Thread.currentThread().getId();
        long[] nanos = new long[repeats], bytes = new long[repeats];
        long checksum = 0;
        Object expected = null;
        for (int round = -warmups; round < repeats; round++) {
            long before = allocated(allocation, thread);
            long start = System.nanoTime();
            Object result = query.get();
            long elapsed = System.nanoTime() - start;
            long after = allocated(allocation, thread);
            sink = result;
            if (expected == null) expected = result;
            else org.junit.jupiter.api.Assertions.assertEquals(expected, result, "benchmark result changed");
            checksum += result.hashCode();
            if (round >= 0) {
                nanos[round] = elapsed;
                bytes[round] = before < 0 || after < before ? -1 : after - before;
            }
        }
        Arrays.sort(nanos);
        Arrays.sort(bytes);
        System.out.printf(Locale.ROOT,
                "queryBench name=%s radius=2048 K=%d warmups=%d repeats=%d minMs=%.3f medianMs=%.3f "
                        + "minBytes=%d medianBytes=%d checksum=%d result=%s%n",
                name, limit, warmups, repeats, nanos[0] / 1_000_000.0, nanos[repeats / 2] / 1_000_000.0,
                bytes[0], bytes[repeats / 2], checksum, summary(expected));
    }

    private static String summary(Object result) {
        if (result instanceof MapTargetQuery.Result map) {
            return "hits=" + map.hits().size() + ",sampled=" + map.sampledChunks() + ",total=" + map.totalChunks();
        }
        SiteQuery.Result site = (SiteQuery.Result) result;
        return "hits=" + site.hits().size() + ",sampled=" + site.sampled() + ",total=" + site.total()
                + ",missingHeight=" + site.missingHeight();
    }

    private static com.sun.management.ThreadMXBean allocationBean() {
        try {
            var bean = ManagementFactory.getThreadMXBean();
            if (bean instanceof com.sun.management.ThreadMXBean allocation && allocation.isThreadAllocatedMemorySupported()) {
                if (!allocation.isThreadAllocatedMemoryEnabled()) allocation.setThreadAllocatedMemoryEnabled(true);
                return allocation;
            }
        } catch (UnsupportedOperationException | SecurityException ignored) {
            // Timing still works on JVMs without allocation accounting.
        }
        return null;
    }

    private static long allocated(com.sun.management.ThreadMXBean bean, long thread) {
        return bean == null ? -1 : bean.getThreadAllocatedBytes(thread);
    }
}
