package caeruleusTait.world.preview.backend.analysis;

import caeruleusTait.world.preview.testing.MinecraftBootstrapExtension;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.SectionPos;
import net.minecraft.core.Vec3i;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.FixedBiomeSource;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.structure.BuiltinStructureSets;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadType;
import net.minecraft.world.level.levelgen.structure.placement.StructurePlacement;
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
    private static HolderLookup.Provider lookup;
    private static NoiseGeneratorSettings settings;

    @BeforeAll
    static void bootstrap() {
        new MinecraftBootstrapExtension().beforeAll(null);
        lookup = VanillaRegistries.createLookup();
        settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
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
                        StructurePlacement.FrequencyReductionMethod.DEFAULT, 1.0F, random.nextInt(100_000),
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
                new Vec3i(8, 0, 8), StructurePlacement.FrequencyReductionMethod.DEFAULT, 1.0F, 19,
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
    void oppositeIntegerEdgesCannotOverflowTheSquaredRadiusGate() {
        for (boolean alongX : new boolean[]{false, true}) {
            for (boolean negativeAnchor : new boolean[]{false, true}) {
                int anchorEdge = negativeAnchor ? Integer.MIN_VALUE : Integer.MAX_VALUE;
                int candidateChunk = negativeAnchor ? (Integer.MAX_VALUE >> 4) : (Integer.MIN_VALUE >> 4);
                BlockPos anchor = alongX ? new BlockPos(anchorEdge, 64, 0) : new BlockPos(0, 64, anchorEdge);
                var placement = new RandomSpreadStructurePlacement(1, 0, RandomSpreadType.LINEAR, 7) {
                    @Override public ChunkPos getPotentialStructureChunk(long seed, int x, int z) {
                        return alongX ? new ChunkPos(candidateChunk, 0) : new ChunkPos(0, candidateChunk);
                    }
                };
                BlockPos candidate = placement.getLocatePos(placement.getPotentialStructureChunk(0L, 0, 0));
                long delta = alongX ? (long) candidate.getX() - anchor.getX() : (long) candidate.getZ() - anchor.getZ();
                assertTrue(Math.abs(delta) > 4_000_000_000L);
                assertNull(LightweightSeedSampler.scanPlacements(Map.of(placement, Set.of(1)), 0L, anchor, 8192,
                        () -> false, (holder, pos) -> fail("opposite-edge candidate cannot reach worldgen")));
            }
        }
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

    @Test
    void vanillaFrequencyZeroRejectsBeforeAnyGenerationValidation() {
        final ChunkGeneratorStructureState state = placementState(42L);
        for (var method : StructurePlacement.FrequencyReductionMethod.values()) {
            final var placement = new RandomSpreadStructurePlacement(Vec3i.ZERO, method, 0.0f, 19,
                    Optional.empty(), 1, 0, RandomSpreadType.LINEAR);
            assertNull(LightweightSeedSampler.scanPlacementsWithState(Map.of(placement, Set.of(1, 2, 3)),
                    42L, BlockPos.ZERO, 32, () -> false, state,
                    (holder, pos) -> fail("frequency-zero candidate must never reach worldgen: " + method)));
        }
    }

    @Test
    void placementGateRunsOncePerInRangeCellBeforeAllHolders() {
        final AtomicInteger gates = new AtomicInteger();
        final int radius = 32;
        final var placement = new RandomSpreadStructurePlacement(1, 0, RandomSpreadType.LINEAR, 7) {
            @Override
            public boolean isStructureChunk(ChunkGeneratorStructureState state, int x, int z) {
                assertTrue((long) x * x * 256 + (long) z * z * 256 <= (long) radius * radius,
                        "distance rejection must precede placement work");
                gates.incrementAndGet();
                return ((x + z) & 1) == 0;
            }
        };
        final Set<Integer> holders = new LinkedHashSet<>(List.of(1, 2, 3));
        final Map<RandomSpreadStructurePlacement, Set<Integer>> placements = Map.of(placement, holders);
        final List<String> expected = new ArrayList<>(), actual = new ArrayList<>();
        final AtomicInteger inRangeCells = new AtomicInteger();
        originalScan(placements, 42L, BlockPos.ZERO, radius, (holder, pos) -> {
            if (inRange(BlockPos.ZERO, placement.getLocatePos(pos), radius)) {
                if (holder == 1) inRangeCells.incrementAndGet();
                if (((pos.x + pos.z) & 1) == 0) expected.add(visit(holder, pos));
            }
            return false;
        });
        assertNull(LightweightSeedSampler.scanPlacementsWithState(placements, 42L,
                BlockPos.ZERO, radius, () -> false, placementState(42L), (holder, pos) -> {
                    assertEquals(0, (pos.x + pos.z) & 1, "rejected placement cannot validate holders");
                    actual.add(visit(holder, pos));
                    return false;
                }));
        assertEquals(expected, actual, "surviving cells and holder order must not change");
        assertEquals(inRangeCells.get(), gates.get(), "one gate for a cell, not one for each holder");
        assertTrue(actual.size() < inRangeCells.get() * holders.size());
    }

    @Test
    void cancellationDuringPlacementGateNeverCallsGenerationOrReturnsAMiss() {
        for (boolean allowed : new boolean[]{false, true}) {
            final AtomicBoolean cancelled = new AtomicBoolean();
            final AtomicInteger calls = new AtomicInteger();
            final var placement = new RandomSpreadStructurePlacement(1, 0, RandomSpreadType.LINEAR, 7) {
                @Override
                public boolean isStructureChunk(ChunkGeneratorStructureState state, int x, int z) {
                    calls.incrementAndGet();
                    cancelled.set(true);
                    return allowed;
                }
            };
            assertThrows(CancellationException.class, () -> LightweightSeedSampler.scanPlacementsWithState(
                    Map.of(placement, Set.of(1)), 0L, BlockPos.ZERO, 128, cancelled::get,
                    placementState(0L), (holder, pos) -> fail("cancelled gate cannot start worldgen")));
            assertEquals(1, calls.get());
        }
    }

    @Test
    void nearestStructureProductionPathUsesGateAndPreservesMissingInfrastructure() throws Exception {
        for (boolean allowed : new boolean[]{false, true}) {
            final AtomicInteger gates = new AtomicInteger(), generation = new AtomicInteger();
            final var placement = new RandomSpreadStructurePlacement(1, 0, RandomSpreadType.LINEAR, 7) {
                @Override
                public boolean isStructureChunk(ChunkGeneratorStructureState state, int x, int z) {
                    gates.incrementAndGet();
                    assertEquals(42L, state.getLevelSeed());
                    return allowed;
                }
            };
            try (var sampler = wiredSampler(placement, generation, true)) {
                final var id = new net.minecraft.resources.ResourceLocation("test:probe");
                final BlockPos hit = sampler.nearestStructure(Set.of(id), new BlockPos(0, 64, 0), 1, () -> false);
                assertEquals(allowed ? BlockPos.ZERO : null, hit);
                assertEquals(1, gates.get(), "production path must execute the shared candidate gate");
                assertEquals(allowed ? 1 : 0, generation.get(), "rejected placement must not reach findValidGenerationPoint");
                assertNull(sampler.nearestStructure(Set.of(new net.minecraft.resources.ResourceLocation("test:missing")),
                        BlockPos.ZERO, 1, () -> false));
                assertEquals(1, gates.get(), "unresolved identifiers keep their no-probe behavior");
                assertThrows(CancellationException.class,
                        () -> sampler.nearestStructure(Set.of(id), BlockPos.ZERO, 1, () -> true));
                assertEquals(1, gates.get());
            }
            gates.set(0);
            generation.set(0);
            try (var sampler = wiredSampler(placement, generation, false)) {
                assertNull(sampler.nearestStructure(Set.of(new net.minecraft.resources.ResourceLocation("test:probe")),
                        BlockPos.ZERO, 1, () -> false));
                assertEquals(0, gates.get(), "absent templates still disable structure probing");
                assertEquals(0, generation.get());
            }
        }
    }

    @Test
    void unsupportedPlacementsRemainUnprobed() throws Exception {
        final AtomicInteger generation = new AtomicInteger();
        final var placement = new StructurePlacement(Vec3i.ZERO, StructurePlacement.FrequencyReductionMethod.DEFAULT,
                1.0f, 0, Optional.empty()) {
            @Override protected boolean isPlacementChunk(ChunkGeneratorStructureState state, int x, int z) {
                throw new AssertionError("unsupported placement must never be probed");
            }
            @Override public net.minecraft.world.level.levelgen.structure.placement.StructurePlacementType<?> type() {
                throw new UnsupportedOperationException("test placement is not serialized");
            }
        };
        final var rings = new net.minecraft.world.level.levelgen.structure.placement.ConcentricRingsStructurePlacement(
                1, 1, 0, net.minecraft.core.HolderSet.direct(lookup.lookupOrThrow(Registries.BIOME)
                        .getOrThrow(net.minecraft.world.level.biome.Biomes.PLAINS))) {
            @Override public boolean isStructureChunk(ChunkGeneratorStructureState state, int x, int z) {
                throw new AssertionError("concentric rings remain unsupported");
            }
        };
        for (var unsupported : List.of(placement, rings)) {
            try (var sampler = wiredSampler(unsupported, generation, true)) {
                assertNull(sampler.nearestStructure(Set.of(new net.minecraft.resources.ResourceLocation("test:probe")),
                        BlockPos.ZERO, 128, () -> false));
                assertEquals(0, generation.get());
            }
        }
    }

    /** Real nearestStructure wiring with a direct-biome structure/state and an
     * unused template-manager marker; no server, resource manager or world files. */
    private static LightweightSeedSampler wiredSampler(
            net.minecraft.world.level.levelgen.structure.placement.StructurePlacement placement,
            AtomicInteger generation, boolean templatesAvailable) throws Exception {
        final var plains = lookup.lookupOrThrow(Registries.BIOME)
                .getOrThrow(net.minecraft.world.level.biome.Biomes.PLAINS);
        final var source = new FixedBiomeSource(plains);
        final var random = RandomState.create(settings, lookup.lookupOrThrow(Registries.NOISE), 42L);
        final var structure = new net.minecraft.world.level.levelgen.structure.Structure(
                new net.minecraft.world.level.levelgen.structure.Structure.StructureSettings(
                        net.minecraft.core.HolderSet.direct(plains), Map.of(),
                        net.minecraft.world.level.levelgen.GenerationStep.Decoration.SURFACE_STRUCTURES,
                        net.minecraft.world.level.levelgen.structure.TerrainAdjustment.NONE)) {
            @Override public Optional<GenerationStub> findValidGenerationPoint(GenerationContext context) {
                generation.incrementAndGet();
                return Optional.of(new GenerationStub(BlockPos.ZERO, pieces -> {}));
            }
            @Override protected Optional<GenerationStub> findGenerationPoint(GenerationContext context) {
                throw new AssertionError("overridden valid-point seam must be used");
            }
            @Override public net.minecraft.world.level.levelgen.structure.StructureType<?> type() {
                return net.minecraft.world.level.levelgen.structure.StructureType.BURIED_TREASURE;
            }
        };
        final Holder<net.minecraft.world.level.levelgen.structure.Structure> holder = Holder.direct(structure);
        final var state = ChunkGeneratorStructureState.createForFlat(random, 42L, source,
                java.util.stream.Stream.of(Holder.direct(new net.minecraft.world.level.levelgen.structure.StructureSet(holder, placement))));
        final var generator = new net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator(source, Holder.direct(settings));
        final var templates = templatesAvailable
                ? allocate(net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager.class) : null;
        final var sampler = new LightweightSeedSampler(source, generator,
                new LightweightSeedSampler.RegistryAccessBundle(net.minecraft.core.RegistryAccess.EMPTY,
                        lookup.lookupOrThrow(Registries.STRUCTURE), lookup.lookupOrThrow(Registries.STRUCTURE_SET)),
                random, 42L, net.minecraft.world.level.LevelHeightAccessor.create(-64, 384), templates);
        final var stateField = LightweightSeedSampler.class.getDeclaredField("structureState");
        stateField.setAccessible(true);
        stateField.set(sampler, state);
        final var holdersField = LightweightSeedSampler.class.getDeclaredField("holderCache");
        holdersField.setAccessible(true);
        @SuppressWarnings("unchecked") final Map<net.minecraft.resources.ResourceLocation, Holder<net.minecraft.world.level.levelgen.structure.Structure>> holders =
                (Map<net.minecraft.resources.ResourceLocation, Holder<net.minecraft.world.level.levelgen.structure.Structure>>) holdersField.get(sampler);
        holders.put(new net.minecraft.resources.ResourceLocation("test:probe"), holder);
        return sampler;
    }

    private static <T> T allocate(Class<T> type) throws Exception {
        final Class<?> unsafe = Class.forName("sun.misc.Unsafe");
        final var singleton = unsafe.getDeclaredField("theUnsafe");
        singleton.setAccessible(true);
        return type.cast(unsafe.getMethod("allocateInstance", Class.class).invoke(singleton.get(null), type));
    }

    @Test
    void realOutpostCandidatesMatchVanillaFrequencyAndVillageExclusionAcrossSeeds() {
        final var outpostSet = lookup.lookupOrThrow(Registries.STRUCTURE_SET)
                .getOrThrow(BuiltinStructureSets.PILLAGER_OUTPOSTS);
        final var villageSet = lookup.lookupOrThrow(Registries.STRUCTURE_SET)
                .getOrThrow(BuiltinStructureSets.VILLAGES);
        final var placement = assertInstanceOf(RandomSpreadStructurePlacement.class, outpostSet.value().placement());
        final Set<Integer> holders = new LinkedHashSet<>(List.of(1, 2));
        final Map<RandomSpreadStructurePlacement, Set<Integer>> placements = Map.of(placement, holders);
        final BlockPos anchor = new BlockPos(-17, 64, 23);
        final int radius = 4096;
        int rejectedByFrequency = 0, rejectedByVillage = 0, accepted = 0;
        for (long seed : new long[]{0L, -1L, 42L, 10292992L, 20261220L}) {
            final ChunkGeneratorStructureState state = placementState(seed);
            final List<String> expected = new ArrayList<>(), actual = new ArrayList<>();
            final int[] reasons = new int[3];
            // Independent square/ring oracle retained from the pre-optimisation
            // walker; the official vanilla predicate supplies all placement math.
            originalScan(placements, seed, anchor, radius, (holder, pos) -> {
                if (!inRange(anchor, placement.getLocatePos(pos), radius)) return false;
                final boolean allowed = placement.isStructureChunk(state, pos.x, pos.z);
                if (holder == 1) {
                    // 1.20.1 does not expose a separate frequency predicate.
                    // Outside the village zone, frequency is the remaining gate.
                    if (state.hasStructureChunkInRange(villageSet, pos.x, pos.z, 10)) {
                        reasons[1]++;
                        assertFalse(allowed, "outpost cannot be allowed near a village candidate");
                    } else if (!allowed) {
                        reasons[0]++;
                    } else {
                        reasons[2]++;
                    }
                }
                if (allowed) expected.add(visit(holder, pos));
                return false;
            });
            assertNull(LightweightSeedSampler.scanPlacementsWithState(placements, seed, anchor, radius,
                    () -> false, state, (holder, pos) -> {
                        assertTrue(placement.isStructureChunk(state, pos.x, pos.z));
                        actual.add(visit(holder, pos));
                        return false;
                    }));
            assertEquals(expected, actual, "outpost candidate/holder traversal seed=" + seed);
            final BlockPos expectedFirst = originalScan(placements, seed, anchor, radius,
                    (holder, pos) -> placement.isStructureChunk(state, pos.x, pos.z));
            final BlockPos actualFirst = LightweightSeedSampler.scanPlacementsWithState(placements, seed,
                    anchor, radius, () -> false, state, (holder, pos) -> true);
            assertEquals(expectedFirst, actualFirst, "first allowed candidate seed=" + seed);
            rejectedByFrequency += reasons[0];
            rejectedByVillage += reasons[1];
            accepted += reasons[2];
        }
        assertTrue(rejectedByFrequency > 0, "fixture must exercise the real outpost frequency gate");
        assertTrue(rejectedByVillage > 0, "fixture must exercise the real village exclusion zone");
        assertTrue(accepted > 0, "fixture must retain allowed outpost candidates");
    }

    /** No level, server, templates or ring positions are needed by the official
     * random-spread predicate. Exclusion zones consult the referenced set's
     * placement directly, not generated structure starts or loaded chunks. */
    private static ChunkGeneratorStructureState placementState(long seed) {
        final RandomState random = RandomState.create(settings, lookup.lookupOrThrow(Registries.NOISE), seed);
        final var source = new FixedBiomeSource(lookup.lookupOrThrow(Registries.BIOME)
                .getOrThrow(net.minecraft.world.level.biome.Biomes.PLAINS));
        // Only levelSeed/origin are read for random-spread gates; village
        // exclusions follow their real registry holder directly. An empty
        // possible-set stream avoids binding unrelated biome tags or computing
        // stronghold rings in this headless predicate-only fixture.
        return ChunkGeneratorStructureState.createForFlat(random, seed, source,
                java.util.stream.Stream.empty());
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
