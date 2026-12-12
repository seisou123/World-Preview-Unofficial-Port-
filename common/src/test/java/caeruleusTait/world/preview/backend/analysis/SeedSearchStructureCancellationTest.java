package caeruleusTait.world.preview.backend.analysis;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadType;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

class SeedSearchStructureCancellationTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void cancelledPlacementScanReportsCancelledAndClosesSampler() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch completed = new CountDownLatch(1);
        AtomicInteger created = new AtomicInteger();
        AtomicInteger closed = new AtomicInteger();
        AtomicInteger hits = new AtomicInteger();
        AtomicReference<SeedSearchResult> result = new AtomicReference<>();
        Map<RandomSpreadStructurePlacement, Set<Integer>> placements = Map.of(
                new RandomSpreadStructurePlacement(1, 0, RandomSpreadType.LINEAR, 7), Set.of(1));
        class Probe implements SeedSearchService.BiomeSampler, SeedSearchService.StructureProbe {
            @Override
            public boolean sampleContains(int x, int y, int z, ResourceLocation biome) {
                return false;
            }

            @Override
            public BlockPos nearestStructure(Set<ResourceLocation> types, BlockPos anchor, int radius) {
                throw new AssertionError("search must use the cancellable overload");
            }

            @Override
            public BlockPos nearestStructure(Set<ResourceLocation> types, BlockPos anchor, int radius,
                                             BooleanSupplier cancelled) {
                return LightweightSeedSampler.scanPlacements(placements, 0L, anchor, radius, cancelled,
                        (holder, pos) -> {
                            entered.countDown();
                            try {
                                assertTrue(release.await(5, TimeUnit.SECONDS));
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                throw new CancellationException();
                            }
                            return true; // would be a hit if cancellation were ignored
                        });
            }

            @Override
            public void close() {
                closed.incrementAndGet();
            }
        }
        try (SeedSearchService service = new SeedSearchService(null, 1)) {
            assertTrue(service.startSearch(structureRequest(), seed -> {
                created.incrementAndGet();
                return new Probe();
            }, seed -> hits.incrementAndGet(), value -> {
                result.set(value);
                completed.countDown();
            }, attempts -> {}));
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                service.cancel();
                release.countDown();
                assertTrue(completed.await(5, TimeUnit.SECONDS));
                assertInstanceOf(SeedSearchResult.Cancelled.class, result.get());
                assertEquals(0, hits.get());
                assertEquals(1, created.get(), "cancel must not spend the remaining attempt budget");
                assertEquals(1, closed.get(), "cancel must close the active sampler");
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void defaultOverloadDiscardsLegacyHitWhenCancelledDuringProbe() {
        AtomicBoolean cancelled = new AtomicBoolean();
        SeedSearchService.StructureProbe legacy = (types, anchor, radius) -> {
            cancelled.set(true);
            return anchor;
        };
        assertThrows(CancellationException.class, () -> legacy.nearestStructure(Set.of(), BlockPos.ZERO,
                128, cancelled::get));
    }

    @Test
    void explicitScanCancellationIsNotReportedAsMissOrRetried() throws Exception {
        CountDownLatch completed = new CountDownLatch(1);
        AtomicInteger created = new AtomicInteger();
        AtomicReference<SeedSearchResult> result = new AtomicReference<>();
        class Probe implements SeedSearchService.BiomeSampler, SeedSearchService.StructureProbe {
            @Override
            public boolean sampleContains(int x, int y, int z, ResourceLocation biome) { return false; }

            @Override
            public BlockPos nearestStructure(Set<ResourceLocation> types, BlockPos anchor, int radius) {
                throw new CancellationException("scan interrupted");
            }
        }
        try (SeedSearchService service = new SeedSearchService(null, 1)) {
            assertTrue(service.startSearch(structureRequest(), seed -> {
                created.incrementAndGet();
                return new Probe();
            }, seed -> fail("cancelled scan must not report a hit"), value -> {
                result.set(value);
                completed.countDown();
            }, attempts -> {}));
            assertTrue(completed.await(5, TimeUnit.SECONDS));
            assertInstanceOf(SeedSearchResult.Cancelled.class, result.get());
            assertEquals(1, created.get());
        }
    }

    private static SeedSearchRequest structureRequest() {
        return new SeedSearchRequest("minecraft:overworld", new BlockPos(0, 64, 0), 64,
                0, 16, 0, 16, 16, "test", 10,
                List.of(new SearchCriterion.Structure(ResourceLocation.parse("minecraft:village_plains"), 128)), 1);
    }
}
