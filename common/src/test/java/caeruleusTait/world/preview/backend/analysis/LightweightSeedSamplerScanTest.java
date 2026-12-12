package caeruleusTait.world.preview.backend.analysis;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.core.Vec3i;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadType;
import net.minecraft.world.level.levelgen.structure.placement.AbstractSpreadingStructurePlacement;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiPredicate;

import static org.junit.jupiter.api.Assertions.*;

/** Verifies placement traversal without a dummy server, terrain generation or a game. */
class LightweightSeedSamplerScanTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void matchesOriginalResultsAndInRangeVisitOrder() {
        Random random = new Random(529801L);
        for (int fixture = 0; fixture < 100; fixture++) {
            Map<RandomSpreadStructurePlacement, Set<Integer>> placements = new LinkedHashMap<>();
            for (int p = 0; p < 1 + fixture % 3; p++) {
                int spacing = 2 + random.nextInt(30);
                RandomSpreadStructurePlacement placement = new RandomSpreadStructurePlacement(
                        new Vec3i(random.nextInt(33) - 16, 0, random.nextInt(33) - 16),
                        AbstractSpreadingStructurePlacement.FrequencyReductionMethod.DEFAULT, 1.0F, random.nextInt(100_000),
                        Optional.empty(), spacing, random.nextInt(spacing),
                        p % 2 == 0 ? RandomSpreadType.LINEAR : RandomSpreadType.TRIANGULAR);
                placements.put(placement, new LinkedHashSet<>(List.of(p * 3, p * 3 + 1, p * 3 + 2)));
            }
            BlockPos anchor = new BlockPos(random.nextInt(4001) - 2000, 64, random.nextInt(4001) - 2000);
            int radius = 1 + random.nextInt(1536);
            long seed = random.nextLong();
            boolean noHit = fixture % 4 == 0;
            List<String> expectedVisits = new ArrayList<>();
            List<String> actualVisits = new ArrayList<>();
            BiPredicate<Integer, ChunkPos> valid = (holder, pos) -> !noHit
                    && Math.floorMod((pos.getMinBlockX() * 31L ^ pos.getMinBlockZ() * 17L ^ seed) + holder, 23) == 0;
            BlockPos expected = originalScan(placements, seed, anchor, radius, (holder, pos) -> {
                if (inRange(anchor, locateFor(placements, holder, pos), radius)) {
                    expectedVisits.add(visit(holder, pos));
                }
                return valid.test(holder, pos);
            });
            BlockPos actual = LightweightSeedSampler.scanPlacements(placements, seed, anchor, radius, () -> false,
                    (holder, pos) -> {
                        actualVisits.add(visit(holder, pos));
                        return valid.test(holder, pos);
                    });
            assertEquals(expected, actual, "result fixture " + fixture);
            assertEquals(expectedVisits, actualVisits, "in-range traversal fixture " + fixture);
        }
    }

    @Test
    void skipsEveryOutOfRangeValidation() {
        // All locate positions are 8 mod 16 on both axes; none is within one block of the origin.
        RandomSpreadStructurePlacement placement = new RandomSpreadStructurePlacement(
                new Vec3i(8, 0, 8), AbstractSpreadingStructurePlacement.FrequencyReductionMethod.DEFAULT, 1.0F, 19,
                Optional.empty(), 32, 8, RandomSpreadType.LINEAR);
        Map<RandomSpreadStructurePlacement, Set<Integer>> placements = Map.of(placement, Set.of(1, 2, 3));
        AtomicInteger originalValidations = new AtomicInteger();
        AtomicInteger validations = new AtomicInteger();
        assertNull(originalScan(placements, 31L, BlockPos.ZERO, 1, (holder, pos) -> {
            originalValidations.incrementAndGet();
            return true;
        }));
        assertNull(LightweightSeedSampler.scanPlacements(placements, 31L, BlockPos.ZERO, 1, () -> false,
                (holder, pos) -> {
                    validations.incrementAndGet();
                    return true;
                }));
        assertEquals(27, originalValidations.get());
        assertEquals(0, validations.get());
    }

    @Test
    void perimeterMatchesOriginalCellOrderAtRingCap() {
        List<String> expected = new ArrayList<>();
        List<String> actual = new ArrayList<>();
        RandomSpreadStructurePlacement placement = new RandomSpreadStructurePlacement(1, 0, RandomSpreadType.LINEAR, 1) {
            @Override
            public ChunkPos getPotentialStructureChunk(long seed, int x, int z) {
                actual.add(x + ":" + z);
                return new ChunkPos(x, z);
            }
        };
        for (int ring = 0; ring <= 64; ring++) {
            for (int x = -ring; x <= ring; x++) {
                for (int z = -ring; z <= ring; z++) {
                    if (x == -ring || x == ring || z == -ring || z == ring) expected.add(x + ":" + z);
                }
            }
        }
        assertNull(LightweightSeedSampler.scanPlacements(Map.of(placement, Set.of(0)), 0L,
                BlockPos.ZERO, 8192, () -> false, (holder, pos) -> false));
        assertEquals(129 * 129, actual.size());
        assertEquals(expected, actual);
    }

    @Test
    void includesDistanceBoundaryAndPreservesFirstHolderTie() {
        RandomSpreadStructurePlacement placement = new RandomSpreadStructurePlacement(32, 8, RandomSpreadType.LINEAR, 7) {
            @Override
            public ChunkPos getPotentialStructureChunk(long seed, int x, int z) {
                return new ChunkPos(1, 0);
            }
        };
        Map<RandomSpreadStructurePlacement, Set<Integer>> placements = Map.of(placement,
                new LinkedHashSet<>(List.of(1, 2, 3)));
        List<Integer> holders = new ArrayList<>();
        BlockPos found = LightweightSeedSampler.scanPlacements(placements, 0L, BlockPos.ZERO, 16, () -> false,
                (holder, pos) -> {
                    holders.add(holder);
                    return holder >= 2;
                });
        assertEquals(new BlockPos(16, 0, 0), found);
        assertEquals(List.of(1, 2), holders);
        assertNull(LightweightSeedSampler.scanPlacements(placements, 0L, BlockPos.ZERO, 15, () -> false,
                (holder, pos) -> fail("out-of-range candidate must not be validated")));
    }

    @Test
    void cancellationBeforeOrDuringValidationNeverReturnsPartialResult() {
        Map<RandomSpreadStructurePlacement, Set<Integer>> placements = Map.of(
                new RandomSpreadStructurePlacement(1, 0, RandomSpreadType.LINEAR, 7), Set.of(1, 2));
        assertThrows(CancellationException.class, () -> LightweightSeedSampler.scanPlacements(placements,
                0L, BlockPos.ZERO, 8192, () -> true, (holder, pos) -> fail("already cancelled")));
        AtomicBoolean cancelled = new AtomicBoolean();
        AtomicInteger calls = new AtomicInteger();
        assertThrows(CancellationException.class, () -> LightweightSeedSampler.scanPlacements(placements,
                0L, BlockPos.ZERO, 8192, cancelled::get, (holder, pos) -> {
                    calls.incrementAndGet();
                    cancelled.set(true);
                    return true;
                }));
        assertEquals(1, calls.get());
        assertThrows(CancellationException.class, () -> LightweightSeedSampler.scanPlacements(Map.of(),
                0L, BlockPos.ZERO, 8192, cancelled::get, (holder, pos) -> false));
    }

    @Test
    void threadInterruptionCancelsScanAndKeepsInterruptFlag() {
        Thread.currentThread().interrupt();
        try {
            assertThrows(CancellationException.class, () -> LightweightSeedSampler.scanPlacements(Map.of(),
                    0L, BlockPos.ZERO, 8192, () -> false, (holder, pos) -> false));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    private static String visit(int holder, ChunkPos pos) {
        return holder + ":" + pos.getMinBlockX() + ":" + pos.getMinBlockZ();
    }

    private static BlockPos locateFor(Map<RandomSpreadStructurePlacement, Set<Integer>> placements,
                                      int holder, ChunkPos pos) {
        return placements.entrySet().stream().filter(entry -> entry.getValue().contains(holder))
                .findFirst().orElseThrow().getKey().getLocatePos(pos);
    }

    private static boolean inRange(BlockPos anchor, BlockPos locatePos, int radius) {
        long dx = (long) locatePos.getX() - anchor.getX();
        long dz = (long) locatePos.getZ() - anchor.getZ();
        return dx * dx + dz * dz <= (long) radius * radius;
    }

    /** Old production loop retained as the equivalence oracle. */
    static <T> BlockPos originalScan(Map<RandomSpreadStructurePlacement, Set<T>> placements,
                                     long seed, BlockPos anchor, int radius, BiPredicate<T, ChunkPos> validAt) {
        int maxRings = 0;
        for (RandomSpreadStructurePlacement placement : placements.keySet()) {
            maxRings = Math.max(maxRings, (int) Math.ceil(radius / (16.0 * Math.max(1, placement.spacing()))));
        }
        maxRings = Math.min(maxRings, 64);
        int anchorX = SectionPos.blockToSectionCoord(anchor.getX());
        int anchorZ = SectionPos.blockToSectionCoord(anchor.getZ());
        for (int ring = 0; ring <= maxRings; ring++) {
            for (Map.Entry<RandomSpreadStructurePlacement, Set<T>> entry : placements.entrySet()) {
                RandomSpreadStructurePlacement placement = entry.getKey();
                int spacing = Math.max(1, placement.spacing());
                for (int n = -ring; n <= ring; n++) {
                    for (int o = -ring; o <= ring; o++) {
                        if (n != -ring && n != ring && o != -ring && o != ring) continue;
                        ChunkPos pos = placement.getPotentialStructureChunk(seed, anchorX + spacing * n, anchorZ + spacing * o);
                        for (T holder : entry.getValue()) {
                            if (validAt.test(holder, pos)) {
                                BlockPos locatePos = placement.getLocatePos(pos);
                                if (inRange(anchor, locatePos, radius)) return locatePos;
                            }
                        }
                    }
                }
            }
        }
        return null;
    }
}
