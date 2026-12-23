// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.analysis;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderOwner;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.biome.Biome;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static caeruleusTait.world.preview.backend.analysis.SeedSearchFixtures.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Proves the seed search consumes the batched holder hook when a sampler
 * provides one, and falls back to the per-point hook when it does not.
 */
class SeedSearchBatchHolderTest {

    private SeedSearchService service;

    @AfterEach
    void tearDown() {
        if (service != null) {
            service.close();
        }
    }

    /** Holder-capable sampler whose only fast path is the batch hook. */
    private static final class BatchSampler implements SeedSearchService.BiomeSampler {
        private final Map<Identifier, Holder<Biome>> holders;
        private final boolean useBatch;
        final AtomicInteger batchCalls = new AtomicInteger();
        final AtomicInteger pointCalls = new AtomicInteger();

        BatchSampler(boolean useBatch) {
            this.useBatch = useBatch;
            this.holders = Map.of(PLAINS, newHolder(PLAINS), DESERT, newHolder(DESERT));
        }

        @Override
        public boolean supportsHolderSampling() {
            return true;
        }

        @Override
        public Holder<Biome> biomeHolderAt(int x, int y, int z) {
            pointCalls.incrementAndGet();
            return holders.get(PLAINS);
        }

        @Override
        public Holder<Biome>[] biomeHoldersAt(BlockPos[] points, java.util.function.BooleanSupplier cancelled) {
            batchCalls.incrementAndGet();
            if (!useBatch) {
                return null;
            }
            @SuppressWarnings("unchecked") final Holder<Biome>[] result = new Holder[points.length];
            for (int i = 0; i < points.length; i++) {
                result[i] = holders.get(PLAINS);
            }
            return result;
        }

        @Override
        public Collection<Holder<Biome>> possibleBiomes() {
            return holders.values();
        }

        @Override
        public boolean sampleContains(int x, int y, int z, Identifier targetBiome) {
            return PLAINS.equals(targetBiome);
        }
    }

    private static Holder<Biome> newHolder(Identifier id) {
        return Holder.Reference.createStandAlone(
                new HolderOwner<Biome>() {},
                ResourceKey.create(Registries.BIOME, id));
    }

    private static SeedSearchResult runSearch(SeedSearchService svc,
                                              SeedSearchService.SeedContextFactory factory) throws Exception {
        final Field random = SeedSearchService.class.getDeclaredField("random");
        random.setAccessible(true);
        random.set(svc, new SplittableRandom(42L));
        final AtomicReference<SeedSearchResult> result = new AtomicReference<>();
        svc.startSearch(biomeRequest(PLAINS, 1, 1), factory, seed -> {},
                result::set, attempts -> {});
        final long deadline = System.currentTimeMillis() + 10_000;
        while (result.get() == null && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertNotNull(result.get(), "search did not complete in time");
        return result.get();
    }

    @Test
    void batchHookIsUsedWhenAvailable() throws Exception {
        final BatchSampler sampler = new BatchSampler(true);
        try (var svc = new SeedSearchService(null, 1)) {
            final SeedSearchResult result = runSearch(svc, seed -> sampler);
            assertInstanceOf(SeedSearchResult.Hit.class, result);
        }
        assertEquals(1, sampler.batchCalls.get(), "one batch per candidate seed");
        assertEquals(0, sampler.pointCalls.get(), "no per-point lookup when the batch succeeds");
    }

    @Test
    void perPointHookIsTheFallbackWhenTheBatchDeclines() throws Exception {
        final BatchSampler sampler = new BatchSampler(false);
        try (var svc = new SeedSearchService(null, 1)) {
            final SeedSearchResult result = runSearch(svc, seed -> sampler);
            assertInstanceOf(SeedSearchResult.Hit.class, result);
        }
        assertEquals(1, sampler.batchCalls.get());
        final var request = biomeRequest(PLAINS, 1, 1);
        final int expectedPoints = ((request.viewMaxX() - request.viewMinX()) / request.sampleStep() + 1)
                * ((request.viewMaxZ() - request.viewMinZ()) / request.sampleStep() + 1);
        assertEquals(expectedPoints, sampler.pointCalls.get(), "one CPU lookup per actual inclusive grid point");
    }
}
