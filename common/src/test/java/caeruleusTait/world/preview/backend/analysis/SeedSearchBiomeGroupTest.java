package caeruleusTait.world.preview.backend.analysis;

import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static caeruleusTait.world.preview.backend.analysis.SeedSearchFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests the {@link SearchCriterion.BiomeGroup} record (validation + request
 * accessors) and the any-of group evaluation path of {@link SeedSearchService}
 * using fake samplers (no real world generation).
 */
class SeedSearchBiomeGroupTest {

    private static final long TIMEOUT_SECONDS = 10;

    private SeedSearchService service;
    private CompletableFuture<SeedSearchResult> completion;
    private AtomicReference<Throwable> workerFailure;

    @BeforeEach
    void setUp() {
        completion = new CompletableFuture<>();
        workerFailure = new AtomicReference<>();
        service = new SeedSearchService(1, callback -> {
            try {
                callback.run();
            } catch (Throwable failure) {
                recordWorkerFailure(failure);
                throw failure;
            }
        });
    }

    @AfterEach
    void tearDown() {
        // Never close from a worker callback: close waits for that worker to exit.
        service.close();
        var failure = workerFailure.get();
        if (failure != null) {
            fail("Unexpected seed-search worker failure", failure);
        }
    }

    /**
     * Sampler with seed-dependent, position-dependent semantics:
     * even seeds match {@code jungle}, odd seeds match {@code desert} — but only
     * on the thin sliver of sample points at {@code x == 0}. {@code plains}
     * never matches for any seed.
     */
    private static class GroupFakeSampler implements SeedSearchService.BiomeSampler {
        private final long seed;

        GroupFakeSampler(long seed) {
            this.seed = seed;
        }

        private ResourceLocation matchBiome() {
            return (seed % 2 == 0) ? JUNGLE : DESERT;
        }

        @Override
        public boolean sampleContains(int x, int y, int z, ResourceLocation targetBiome) {
            return x == 0 && matchBiome().equals(targetBiome);
        }

        @Override
        public boolean sampleContainsAny(int x, int y, int z, Set<ResourceLocation> biomes) {
            for (ResourceLocation id : biomes) {
                if (sampleContains(x, y, z, id)) {
                    return true;
                }
            }
            return false;
        }
    }

    private SeedSearchService.SeedContextFactory factory() {
        return seed -> {
            var sampler = onWorker(() -> new GroupFakeSampler(seed));
            // Deliberately do not implement StructureProbe: the AND test relies
            // on its absence. Observe both identifier-sampling entry points.
            return new SeedSearchService.BiomeSampler() {
                @Override
                public boolean sampleContains(int x, int y, int z, ResourceLocation target) throws Exception {
                    return onWorker(() -> sampler.sampleContains(x, y, z, target));
                }

                @Override
                public boolean sampleContainsAny(int x, int y, int z, Set<ResourceLocation> biomes) throws Exception {
                    return onWorker(() -> sampler.sampleContainsAny(x, y, z, biomes));
                }

                @Override
                public void close() throws Exception {
                    onWorker(() -> {
                        sampler.close();
                        return null;
                    });
                }
            };
        };
    }

    private <T> T onWorker(Callable<T> action) throws Exception {
        try {
            return action.call();
        } catch (Throwable failure) {
            recordWorkerFailure(failure);
            throw failure;
        }
    }

    private void recordWorkerFailure(Throwable failure) {
        workerFailure.compareAndSet(null, failure);
        completion.completeExceptionally(failure);
    }

    private SeedSearchResult searchAndAwait(SeedSearchRequest request) throws Exception {
        assertTrue(service.startSearch(request, factory(), seed -> {}, completion::complete, attempts -> {}));
        // A timeout is a test failure, not a skipped test or a fixed timing delay.
        return completion.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    private static SeedSearchRequest request(int maxHits, SearchCriterion... criteria) {
        return requestAt16(maxHits, criteria);
    }

    @Test
    @DisplayName("BiomeGroup validation: empty list, more than 8 biomes, bad percent, bad distance, null element")
    void biomeGroupValidation() {
        assertThrows(IllegalArgumentException.class, () -> new SearchCriterion.BiomeGroup(List.of(), 0, 0));
        var nine = List.of(JUNGLE, DESERT, PLAINS, JUNGLE, DESERT, PLAINS, JUNGLE, DESERT, PLAINS);
        assertThrows(IllegalArgumentException.class, () -> new SearchCriterion.BiomeGroup(nine, 0, 0));
        assertThrows(IllegalArgumentException.class,
                () -> new SearchCriterion.BiomeGroup(List.of(JUNGLE), -1, 0));
        assertThrows(IllegalArgumentException.class,
                () -> new SearchCriterion.BiomeGroup(List.of(JUNGLE), 101, 0));
        assertThrows(IllegalArgumentException.class,
                () -> new SearchCriterion.BiomeGroup(List.of(JUNGLE), 0, -1));
        assertThrows(IllegalArgumentException.class,
                () -> new SearchCriterion.BiomeGroup(java.util.Arrays.asList(JUNGLE, null), 0, 0));
        var ok = new SearchCriterion.BiomeGroup(List.of(JUNGLE, DESERT), 50, 128);
        assertEquals(List.of(JUNGLE, DESERT), ok.biomes());
        assertEquals(50, ok.minAreaPercent());
        assertEquals(128, ok.maxDistance());
        // The compact constructor must copy the list: later mutation of the
        // source list must not leak into the criterion.
        var mutable = new java.util.ArrayList<>(List.of(JUNGLE));
        var copied = new SearchCriterion.BiomeGroup(mutable, 0, 0);
        mutable.clear();
        assertEquals(List.of(JUNGLE), copied.biomes());
    }

    @Test
    @DisplayName("Request accessor biomeGroupCriteria() mirrors biomeCriteria()")
    void requestAccessor() {
        var request = new SeedSearchRequest(
                "minecraft:overworld", new BlockPos(0, 64, 0), 64,
                -100, 100, -100, 100, 4, "fp", 100,
                List.of(
                        new SearchCriterion.BiomeGroup(List.of(JUNGLE, DESERT), 10, 256),
                        new SearchCriterion.Structure(VILLAGE, 256)
                ),
                5
        );
        assertEquals(1, request.biomeGroupCriteria().size());
        assertEquals(List.of(JUNGLE, DESERT), request.biomeGroupCriteria().get(0).biomes());
        assertEquals(256, request.biomeGroupCriteria().get(0).maxDistance());
        assertEquals(1, request.structureCriteria().size());
        // Legacy single-biome accessor must not pick up group criteria
        assertNull(request.targetBiome());
        assertTrue(request.biomeCriteria().isEmpty());
    }

    @Test
    @DisplayName("ANY-of group (jungle+desert) hits every seed regardless of parity")
    void groupHitsEverySeed() throws Exception {
        var request = request(3, new SearchCriterion.BiomeGroup(List.of(JUNGLE, DESERT), 0, 0));

        var result = searchAndAwait(request);

        assertInstanceOf(SeedSearchResult.Multiple.class, result);
        var multiple = (SeedSearchResult.Multiple) result;
        assertEquals(3, multiple.hits().size());
    }

    @Test
    @DisplayName("Group of a never-matching biome misses all seeds")
    void groupWithNoMatchesMisses() throws Exception {
        var request = request(3, new SearchCriterion.BiomeGroup(List.of(PLAINS), 0, 0));

        var result = searchAndAwait(request);

        assertInstanceOf(SeedSearchResult.Miss.class, result);
    }

    @Test
    @DisplayName("Group with a high minAreaPercent misses: the sliver cannot reach full coverage")
    void groupWithHighMinAreaMisses() throws Exception {
        // The fake sampler matches only points at x == 0 (1 of 9 points, ~11%),
        // so minAreaPercent 100 fails for every seed.
        var request = request(3, new SearchCriterion.BiomeGroup(List.of(JUNGLE, DESERT), 100, 0));

        var result = searchAndAwait(request);

        assertInstanceOf(SeedSearchResult.Miss.class, result);
    }

    @Test
    @DisplayName("AND logic: group plus structure criterion fails when the sampler has no StructureProbe")
    void groupAndStructureWithoutProbeMisses() throws Exception {
        var request = request(2,
                new SearchCriterion.BiomeGroup(List.of(JUNGLE, DESERT), 0, 0),
                new SearchCriterion.Structure(VILLAGE, 256));

        var result = searchAndAwait(request);

        assertInstanceOf(SeedSearchResult.Miss.class, result);
    }

    @Test
    @DisplayName("Single-hit request with a group stops at the first hit with a positive score")
    void singleHitStopsAtFirstWithScore() throws Exception {
        var request = request(1, new SearchCriterion.BiomeGroup(List.of(JUNGLE, DESERT), 0, 0));

        var result = searchAndAwait(request);

        assertInstanceOf(SeedSearchResult.Hit.class, result);
        var hit = (SeedSearchResult.Hit) result;
        assertTrue(hit.score() > 0, "group hit must score above zero");
    }
}
