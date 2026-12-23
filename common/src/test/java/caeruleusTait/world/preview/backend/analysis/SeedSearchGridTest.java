package caeruleusTait.world.preview.backend.analysis;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderOwner;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.biome.Biome;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

class SeedSearchGridTest {
    private static final Identifier PLAINS = Identifier.parse("minecraft:plains");
    private static final Holder<Biome> HOLDER = Holder.Reference.createStandAlone(new HolderOwner<Biome>() {},
            ResourceKey.create(Registries.BIOME, PLAINS));

    @Test
    void compactCoordinatesMatchIndependentInclusiveOracleAtIntegerLimitsAndRandomRanges() {
        List<int[]> ranges = new ArrayList<>(List.of(
                new int[]{Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE, 4},
                new int[]{Integer.MAX_VALUE - 9, Integer.MAX_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE + 9, 4},
                new int[]{Integer.MIN_VALUE, Integer.MAX_VALUE, -1, 1, Integer.MAX_VALUE},
                new int[]{-9, 12, -11, 8, 5}));
        Random random = new Random(0x5345454447524944L);
        for (int i = 0; i < 200; i++) {
            int x = random.nextInt(100_000) - 50_000;
            int z = random.nextInt(100_000) - 50_000;
            ranges.add(new int[]{x, x + random.nextInt(50), z, z + random.nextInt(50), 1 + random.nextInt(19)});
        }
        for (int[] r : ranges) {
            var grid = new SeedSearchGrid(request(r[0], r[1], r[2], r[3], r[4], false));
            List<BlockPos> expected = new ArrayList<>();
            for (long x = r[0]; x <= r[1]; x += r[4]) {
                for (long z = r[2]; z <= r[3]; z += r[4]) expected.add(new BlockPos((int) x, 73, (int) z));
            }
            assertEquals(expected.size(), grid.size());
            for (int i = 0; i < expected.size(); i++) {
                assertEquals(expected.get(i).getX(), grid.xAt(i));
                assertEquals(expected.get(i).getZ(), grid.zAt(i));
                assertEquals(73, grid.y());
            }
            assertArrayEquals(expected.toArray(BlockPos[]::new), grid.materialize(() -> false));
            assertThrows(IndexOutOfBoundsException.class, () -> grid.xAt(-1));
            assertThrows(IndexOutOfBoundsException.class, () -> grid.zAt(grid.size()));
        }
    }

    @Test
    void commonDisplaySizesRemainLegalWithoutAllocatingTheirCoordinates() throws Exception {
        for (int[] shape : new int[][]{{1908, 952}, {2548, 1312}, {3828, 2032}}) {
            SeedSearchGrid grid = new SeedSearchGrid(request(0, shape[0] * 4, 0, shape[1] * 4, 4, false));
            assertEquals((shape[0] + 1) * (shape[1] + 1), grid.size());
            assertNull(materialized(grid));
            assertEquals(shape[0] * 4, grid.xAt(grid.size() - 1));
            assertEquals(shape[1] * 4, grid.zAt(grid.size() - 1));
            assertNull(materialized(grid));
        }
        assertThrows(IllegalArgumentException.class,
                () -> request(Integer.MIN_VALUE, Integer.MAX_VALUE, 0, 0, 1, false));
        assertThrows(IllegalArgumentException.class,
                () -> request(0, 65535, 0, 65535, 1, false));
        assertEquals(Integer.MAX_VALUE, SeedSearchGrid.checkedSize(Integer.MAX_VALUE, 1));
        assertThrows(IllegalArgumentException.class, () -> SeedSearchGrid.checkedSize(Long.MAX_VALUE, Long.MAX_VALUE));
    }

    @Test
    void structureOnlySearchNeverNeedsAnUnrepresentableBiomeLattice() throws Exception {
        var request = request(Integer.MIN_VALUE, Integer.MAX_VALUE, Integer.MIN_VALUE, Integer.MAX_VALUE, 1, true);
        var grid = new SeedSearchGrid(request);
        assertEquals(0, grid.size());
        assertNull(materialized(grid));
        AtomicInteger probes = new AtomicInteger();
        class Probe implements SeedSearchService.BiomeSampler, SeedSearchService.StructureProbe {
            @Override public boolean sampleContains(int x, int y, int z, Identifier biome) { throw new AssertionError(); }
            @Override public BlockPos nearestStructure(Set<Identifier> types, BlockPos anchor, int radius) {
                probes.incrementAndGet();
                return anchor;
            }
        }
        assertInstanceOf(SeedSearchResult.Hit.class, run(request, new Probe()));
        assertEquals(1, probes.get());
    }

    @Test
    void materializationIsSharedAcrossConcurrentLegacyConsumersAndNeverPublishesAPartialArray() throws Exception {
        SeedSearchGrid grid = new SeedSearchGrid(request(-123, 128, -19, 71, 3, false));
        var executor = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            var a = executor.submit(() -> { assertTrue(start.await(5, TimeUnit.SECONDS)); return grid.materialize(() -> false); });
            var b = executor.submit(() -> { assertTrue(start.await(5, TimeUnit.SECONDS)); return grid.materialize(() -> false); });
            start.countDown();
            BlockPos[] points = a.get(5, TimeUnit.SECONDS);
            assertSame(points, b.get(5, TimeUnit.SECONDS));
            assertEquals(grid.size(), points.length);
            for (int i = 0; i < points.length; i++) assertNotNull(points[i]);
        } finally {
            start.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
        SeedSearchGrid cancelled = new SeedSearchGrid(request(0, 100, 0, 100, 1, false));
        AtomicInteger polls = new AtomicInteger();
        assertThrows(CancellationException.class, () -> cancelled.materialize(() -> polls.incrementAndGet() == 17));
        assertNull(materialized(cancelled));
        assertEquals(cancelled.size(), cancelled.materialize(() -> false).length);
        assertThrows(CancellationException.class, () -> cancelled.materialize(() -> true));
    }

    @Test
    void legacyBatchReceivesTheExactSameCompleteArrayAcrossCandidates() throws Exception {
        SeedSearchRequest request = new SeedSearchRequest("minecraft:overworld", BlockPos.ZERO, 73,
                -5, 6, -9, 4, 4, "grid-test", 2, List.of(new SearchCriterion.Biome(PLAINS, 0, 0)), 2);
        AtomicReference<BlockPos[]> first = new AtomicReference<>();
        AtomicInteger batches = new AtomicInteger();
        AtomicInteger closes = new AtomicInteger();
        var sampler = new SeedSearchService.BiomeSampler() {
            @Override public boolean supportsHolderSampling() { return true; }
            @Override public Collection<Holder<Biome>> possibleBiomes() { return List.of(HOLDER); }
            @Override public boolean sampleContains(int x, int y, int z, Identifier biome) { throw new AssertionError(); }
            @Override public Holder<Biome> biomeHolderAt(int x, int y, int z) { throw new AssertionError("batch must win"); }
            @Override public Holder<Biome>[] biomeHoldersAt(BlockPos[] points, BooleanSupplier cancelled) {
                if (first.compareAndSet(null, points)) {
                    List<BlockPos> expected = new ArrayList<>();
                    for (int x = -5; x <= 6; x += 4) for (int z = -9; z <= 4; z += 4) expected.add(new BlockPos(x, 73, z));
                    assertArrayEquals(expected.toArray(BlockPos[]::new), points);
                } else assertSame(first.get(), points);
                batches.incrementAndGet();
                @SuppressWarnings("unchecked") Holder<Biome>[] result = new Holder[points.length];
                java.util.Arrays.fill(result, HOLDER);
                return result;
            }
            @Override public void close() { closes.incrementAndGet(); }
        };
        assertInstanceOf(SeedSearchResult.Multiple.class, run(request, sampler));
        assertEquals(2, batches.get());
        assertEquals(2, closes.get());
    }

    @Test
    void invalidLegacyBatchResultsFallBackOverTheWholeGridInOriginalOrder() throws Exception {
        for (int invalid : new int[]{0, 1, 2}) {
            List<BlockPos> actual = new ArrayList<>();
            AtomicInteger batches = new AtomicInteger();
            var request = request(Integer.MAX_VALUE - 8, Integer.MAX_VALUE,
                    Integer.MIN_VALUE, Integer.MIN_VALUE + 8, 4, false);
            var sampler = new SeedSearchService.BiomeSampler() {
                @Override public boolean supportsHolderSampling() { return true; }
                @Override public Collection<Holder<Biome>> possibleBiomes() { return List.of(HOLDER); }
                @Override public boolean sampleContains(int x, int y, int z, Identifier biome) { throw new AssertionError(); }
                @Override public Holder<Biome> biomeHolderAt(int x, int y, int z) { actual.add(new BlockPos(x, y, z)); return HOLDER; }
                @Override public Holder<Biome>[] biomeHoldersAt(BlockPos[] points, BooleanSupplier cancelled) {
                    batches.incrementAndGet();
                    if (invalid == 0) return null;
                    @SuppressWarnings("unchecked") Holder<Biome>[] result = new Holder[points.length - (invalid == 1 ? 1 : 0)];
                    java.util.Arrays.fill(result, HOLDER);
                    if (invalid == 2) result[result.length / 2] = null;
                    return result;
                }
            };
            assertInstanceOf(SeedSearchResult.Hit.class, run(request, sampler));
            assertEquals(1, batches.get());
            assertArrayEquals(new SeedSearchGrid(request).materialize(() -> false), actual.toArray(BlockPos[]::new));
        }
    }

    @Test
    void compactHolderHookCanKeepEveryPointWithoutEverMaterializingTheLegacyGrid() throws Exception {
        List<BlockPos> actual = new ArrayList<>();
        AtomicReference<SeedSearchGrid> observed = new AtomicReference<>();
        var request = request(-5, 8, -11, 2, 4, false);
        var sampler = new SeedSearchService.BiomeSampler() {
            @Override public boolean supportsHolderSampling() { return true; }
            @Override public Collection<Holder<Biome>> possibleBiomes() { return List.of(HOLDER); }
            @Override public boolean sampleContains(int x, int y, int z, Identifier biome) { throw new AssertionError(); }
            @Override public Holder<Biome>[] biomeHoldersOnGrid(SeedSearchGrid grid, BooleanSupplier cancelled) {
                observed.set(grid);
                return null;
            }
            @Override public Holder<Biome>[] biomeHoldersAt(BlockPos[] points, BooleanSupplier cancelled) { throw new AssertionError(); }
            @Override public Holder<Biome> biomeHolderAt(int x, int y, int z) { actual.add(new BlockPos(x, y, z)); return HOLDER; }
        };
        assertInstanceOf(SeedSearchResult.Hit.class, run(request, sampler));
        assertEquals(observed.get().size(), actual.size());
        assertNull(materialized(observed.get()));
        assertArrayEquals(new SeedSearchGrid(request).materialize(() -> false), actual.toArray(BlockPos[]::new));
    }

    @Test
    void lightweightSamplerExplicitlyDeclinesTheCompactGridWithoutNeedingItsWorldgenFields() throws Exception {
        var method = LightweightSeedSampler.class.getDeclaredMethod("biomeHoldersOnGrid", SeedSearchGrid.class, BooleanSupplier.class);
        assertEquals(LightweightSeedSampler.class, method.getDeclaringClass());
        var grid = new SeedSearchGrid(request(0, 3816, 0, 1904, 4, false));
        var field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        var sampler = (LightweightSeedSampler) ((sun.misc.Unsafe) field.get(null)).allocateInstance(LightweightSeedSampler.class);
        assertNull(sampler.biomeHoldersOnGrid(grid, () -> false));
        assertNull(materialized(grid));
    }

    @Test
    void distancesAcrossOppositeIntegerEdgesDoNotWrapToNearbyHits() throws Exception {
        var request = new SeedSearchRequest("minecraft:overworld", new BlockPos(Integer.MIN_VALUE, 73, 0), 73,
                Integer.MAX_VALUE, Integer.MAX_VALUE, 0, 0, 4, "grid-test", 1,
                List.of(new SearchCriterion.Biome(PLAINS, 0, 4)), 1);
        assertInstanceOf(SeedSearchResult.Miss.class, run(request, (x, y, z, target) -> true));
        var holder = new SeedSearchService.BiomeSampler() {
            @Override public boolean supportsHolderSampling() { return true; }
            @Override public boolean sampleContains(int x, int y, int z, Identifier biome) { throw new AssertionError(); }
            @Override public Collection<Holder<Biome>> possibleBiomes() { return List.of(HOLDER); }
            @Override public Holder<Biome> biomeHolderAt(int x, int y, int z) { return HOLDER; }
        };
        assertInstanceOf(SeedSearchResult.Miss.class, run(request, holder));
    }

    @Test
    void structureScoreDistanceDoesNotWrapAcrossOppositeIntegerEdges() throws Exception {
        var request = new SeedSearchRequest("minecraft:overworld", new BlockPos(Integer.MIN_VALUE, 73, 0), 73,
                0, 0, 0, 0, 4, "grid-test", 1,
                List.of(new SearchCriterion.Structure(Identifier.parse("minecraft:village_plains"), 128)), 1);
        class Probe implements SeedSearchService.BiomeSampler, SeedSearchService.StructureProbe {
            @Override public boolean sampleContains(int x, int y, int z, Identifier biome) { throw new AssertionError(); }
            @Override public BlockPos nearestStructure(Set<Identifier> types, BlockPos anchor, int radius) {
                return new BlockPos(Integer.MAX_VALUE, 73, 0);
            }
        }
        var hit = assertInstanceOf(SeedSearchResult.Hit.class, run(request, new Probe()));
        assertEquals(50.0, hit.score(), "the probe owns range validation; score must not mistake a wrapped distance for nearby");
    }

    private static SeedSearchRequest request(int minX, int maxX, int minZ, int maxZ, int step, boolean structure) {
        List<SearchCriterion> criteria = structure
                ? List.of(new SearchCriterion.Structure(Identifier.parse("minecraft:village_plains"), 128))
                : List.of(new SearchCriterion.Biome(PLAINS, 0, 0));
        return new SeedSearchRequest("minecraft:overworld", BlockPos.ZERO, 73,
                minX, maxX, minZ, maxZ, step, "grid-test", 1, criteria, 1);
    }

    private static Object materialized(SeedSearchGrid grid) throws Exception {
        Field field = SeedSearchGrid.class.getDeclaredField("legacyPoints");
        field.setAccessible(true);
        return field.get(grid);
    }

    private static SeedSearchResult run(SeedSearchRequest request, SeedSearchService.BiomeSampler sampler) throws Exception {
        CompletableFuture<SeedSearchResult> result = new CompletableFuture<>();
        Class<?>[] contracts = sampler instanceof SeedSearchService.StructureProbe
                ? new Class<?>[]{SeedSearchService.BiomeSampler.class, SeedSearchService.StructureProbe.class}
                : new Class<?>[]{SeedSearchService.BiomeSampler.class};
        var checked = (SeedSearchService.BiomeSampler) java.lang.reflect.Proxy.newProxyInstance(
                SeedSearchGridTest.class.getClassLoader(), contracts, (proxy, method, arguments) -> {
                    try {
                        return method.invoke(sampler, arguments);
                    } catch (java.lang.reflect.InvocationTargetException failure) {
                        result.completeExceptionally(failure.getCause());
                        throw failure.getCause();
                    }
                });
        try (var service = new SeedSearchService(null, 1)) {
            assertTrue(service.startSearch(request, seed -> checked, seed -> {}, result::complete, count -> {}));
            return result.get(5, TimeUnit.SECONDS);
        }
    }
}
