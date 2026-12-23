package caeruleusTait.world.preview.backend.analysis;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderOwner;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.biome.Biome;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Same public search API on old/new mains with a prebuilt Proxy stub and every coordinate checked.
 * Counts worker allocations including Proxy boxing/checks and fixed barrier costs, not sampler creation
 * or caller-thread allocation. Latency is caller-observed terminal delivery, not pure CPU or drain time.
 */
class SeedSearchGridPublicApiBenchTest {
    private static final Identifier PLAINS = Identifier.parse("minecraft:plains");
    private static final Holder<Biome> HOLDER = Holder.Reference.createStandAlone(new HolderOwner<Biome>() {},
            ResourceKey.create(Registries.BIOME, PLAINS));

    @Test
    void benchmarkWholeSearchAllocationWithEveryCoordinateChecked() throws Exception {
        Assumptions.assumeTrue(Boolean.getBoolean("worldpreview.seedGridBench"), "explicit whole-search grid A/B");
        int repeats = Integer.getInteger("worldpreview.seedGridBench.repeats", 40);
        assertTrue(repeats == 20 || repeats == 40);
        var bean = ManagementFactory.getPlatformMXBean(com.sun.management.ThreadMXBean.class);
        assertTrue(bean.isThreadAllocatedMemorySupported());
        bean.setThreadAllocatedMemoryEnabled(true);
        for (boolean holders : new boolean[]{false, true}) {
            for (int[] dimensions : new int[][]{{320, 180}, {1908, 952}}) {
                int nx = dimensions[0] + 1, nz = dimensions[1] + 1, count = nx * nz;
                var request = new SeedSearchRequest("minecraft:overworld", BlockPos.ZERO, 64,
                        -dimensions[0] * 2, dimensions[0] * 2,
                        -dimensions[1] * 2, dimensions[1] * 2, 4, "grid-public-ab", 1,
                        List.of(new SearchCriterion.Biome(PLAINS, 0, 0)), 1);
                Probe probe = new Probe(holders, nx, nz, request.viewMinX(), request.viewMinZ());
                var sampler = (SeedSearchService.BiomeSampler) Proxy.newProxyInstance(getClass().getClassLoader(),
                        new Class<?>[]{SeedSearchService.BiomeSampler.class}, (proxy, method, arguments) -> {
                            try {
                                return switch (method.getName()) {
                                    case "supportsHolderSampling" -> holders;
                                    case "possibleBiomes" -> List.of(HOLDER);
                                    case "biomeHoldersOnGrid" -> { probe.gridCalls++; yield null; }
                                    case "biomeHoldersAt" -> { probe.legacyCalls++; yield null; }
                                    case "biomeHolderAt" -> { probe.visit(arguments); yield HOLDER; }
                                    case "sampleContains" -> { probe.visit(arguments); yield true; }
                                    case "close" -> { probe.closes++; yield null; }
                                    case "toString" -> "Exact search-grid benchmark sampler";
                                    case "hashCode" -> System.identityHashCode(proxy);
                                    case "equals" -> proxy == arguments[0];
                                    default -> throw new AssertionError("unexpected sampler method: " + method);
                                };
                            } catch (Throwable failure) {
                                probe.failure = failure;
                                throw failure;
                            }
                        });
                try (var service = new SeedSearchService(null, 1)) {
                    var field = SeedSearchService.class.getDeclaredField("executor");
                    field.setAccessible(true);
                    ThreadPoolExecutor executor = (ThreadPoolExecutor) field.get(service);
                    long[] workers = startWorkers(executor);
                    long[] times = new long[repeats], bytes = new long[repeats];
                    long checksum = 0;
                    for (int run = -8; run < repeats; run++) {
                        probe.reset();
                        CompletableFuture<SeedSearchResult> result = new CompletableFuture<>();
                        long before = quiescentAllocation(executor, bean, workers);
                        long started = System.nanoTime();
                        assertTrue(service.startSearch(request, seed -> sampler, seed -> {}, result::complete, progress -> {}));
                        SeedSearchResult terminal = result.get(10, TimeUnit.SECONDS);
                        long elapsed = System.nanoTime() - started;
                        // Both barriers must enter after AsyncRun/afterExecute, then each records
                        // its own allocation counter before parking. Fixed barrier overhead is
                        // included equally on both mains; latency above ends at terminal delivery.
                        long allocated = quiescentAllocation(executor, bean, workers) - before;
                        if (probe.failure != null) throw new AssertionError(probe.failure);
                        assertInstanceOf(SeedSearchResult.Hit.class, terminal);
                        assertEquals(count, probe.points, "every point must be visited in the original order");
                        assertEquals(1, probe.closes);
                        if (holders) {
                            assertEquals(1, probe.gridCalls + probe.legacyCalls);
                        } else assertEquals(0, probe.gridCalls + probe.legacyCalls);
                        if (run == -8) checksum = probe.checksum;
                        else assertEquals(checksum, probe.checksum);
                        if (run >= 0) { times[run] = elapsed; bytes[run] = allocated; }
                    }
                    Arrays.sort(times);
                    Arrays.sort(bytes);
                    System.out.printf("SEED-GRID-AB holders=%s viewport=%dx%d points=%d repeats=%d gridCallsPerPass=%d legacyCallsPerPass=%d minNs=%d medianNs=%d minWorkerBytes=%d medianWorkerBytes=%d checksum=%016x scope=one-attempt-prebuilt-proxy-stub-worker-only latency=caller-observed-terminal-delivery allocation-includes-barriers=true%n",
                            holders, dimensions[0], dimensions[1], count, repeats, probe.gridCalls, probe.legacyCalls,
                            times[0], times[repeats / 2], bytes[0], bytes[repeats / 2], checksum);
                }
            }
        }
    }

    private static long quiescentAllocation(ThreadPoolExecutor executor, com.sun.management.ThreadMXBean bean,
                                            long[] workers) throws Exception {
        CountDownLatch entered = new CountDownLatch(workers.length);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch exited = new CountDownLatch(workers.length);
        long[] finalBytes = new long[workers.length];
        var visited = new java.util.concurrent.atomic.AtomicIntegerArray(workers.length);
        java.util.concurrent.atomic.AtomicReference<Throwable> failure = new java.util.concurrent.atomic.AtomicReference<>();
        int submitted = 0;
        try {
            for (; submitted < workers.length; submitted++) executor.execute(() -> {
                try {
                    long id = Thread.currentThread().threadId();
                    int index = -1;
                    for (int candidate = 0; candidate < workers.length; candidate++) {
                        if (workers[candidate] == id) { index = candidate; break; }
                    }
                    if (index < 0 || !visited.compareAndSet(index, 0, 1)) {
                        throw new AssertionError("barriers must cover distinct original workers");
                    }
                    long value = bean.getThreadAllocatedBytes(id);
                    if (value < 0) throw new AssertionError("prestarted worker must still be alive");
                    finalBytes[index] = value;
                } catch (Throwable error) {
                    failure.compareAndSet(null, error);
                } finally {
                    entered.countDown();
                }
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("allocation barrier was not released");
                } catch (Throwable error) {
                    failure.compareAndSet(null, error);
                } finally {
                    exited.countDown();
                }
            });
            assertTrue(entered.await(5, TimeUnit.SECONDS), "both workers must leave the search runnable");
            if (failure.get() != null) throw new AssertionError(failure.get());
            long total = 0;
            for (int i = 0; i < workers.length; i++) {
                assertEquals(1, visited.get(i));
                total += finalBytes[i];
            }
            return total;
        } finally {
            for (int i = submitted; i < workers.length; i++) exited.countDown();
            release.countDown();
            assertTrue(exited.await(5, TimeUnit.SECONDS));
            if (failure.get() != null) throw new AssertionError(failure.get());
        }
    }

    private static long[] startWorkers(ThreadPoolExecutor executor) throws Exception {
        executor.prestartAllCoreThreads();
        long[] ids = new long[executor.getCorePoolSize()];
        AtomicInteger index = new AtomicInteger();
        CountDownLatch entered = new CountDownLatch(ids.length), release = new CountDownLatch(1);
        List<java.util.concurrent.Future<?>> tasks = new java.util.ArrayList<>();
        try {
            for (int i = 0; i < ids.length; i++) tasks.add(executor.submit(() -> {
                ids[index.getAndIncrement()] = Thread.currentThread().threadId();
                entered.countDown();
                assertTrue(release.await(5, TimeUnit.SECONDS));
                return null;
            }));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
        } finally {
            release.countDown();
        }
        for (var task : tasks) task.get(5, TimeUnit.SECONDS);
        return ids;
    }

    private static final class Probe {
        final boolean holders;
        final int nx, nz, minX, minZ;
        int points, closes, gridCalls, legacyCalls;
        long checksum;
        volatile Throwable failure;
        Probe(boolean holders, int nx, int nz, int minX, int minZ) {
            this.holders = holders; this.nx = nx; this.nz = nz; this.minX = minX; this.minZ = minZ;
        }
        void reset() { points = closes = gridCalls = legacyCalls = 0; checksum = 0; failure = null; }
        void visit(Object[] arguments) {
            int x = (int) arguments[0], y = (int) arguments[1], z = (int) arguments[2];
            int expectedX = minX + (points / nz) * 4;
            int expectedZ = minZ + (points % nz) * 4;
            if (points >= nx * nz || x != expectedX || z != expectedZ || y != 64) {
                throw new AssertionError("grid order mismatch at " + points + ": " + x + "," + y + "," + z);
            }
            points++;
            checksum = checksum * 31 + x;
            checksum = checksum * 31 + z;
        }
    }
}
