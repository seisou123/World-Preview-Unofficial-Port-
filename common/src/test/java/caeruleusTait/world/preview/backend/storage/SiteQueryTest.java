package caeruleusTait.world.preview.backend.storage;

import caeruleusTait.world.preview.testing.TestBootstrap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.QuartPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

class SiteQueryTest {
    @org.junit.jupiter.api.BeforeAll
    static void bootstrapRegistries() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    private static final int Y = 64;
    private static final short LAND = 1;
    private static final short WATER = 2;
    private static final short OTHER = 3;

    @BeforeEach
    void bootstrap() throws Exception { TestBootstrap.installWorldPreview(); }

    @Test
    void combinesBiomeReliefWaterAndVillageAtChunkCenter() {
        PreviewStorage storage = new PreviewStorage(-64, 320);
        writeFine(storage, 8, 8, Y, PreviewStorage.FLAG_BIOME, LAND);
        writeHeightNeighborhood(storage, 8, 8, 70);
        writeFine(storage, 16, 8, Y, PreviewStorage.FLAG_BIOME, WATER);
        PreviewSectionStructure structures = (PreviewSectionStructure) storage.section4(
                new ChunkPos(0, 0), 0, PreviewStorage.FLAG_STRUCT_START);
        structures.addStructure(new PreviewSection.PreviewStruct(new BlockPos(20, 30, 8), (short) 7,
                new BoundingBox(18, 20, 6, 22, 40, 10)));
        structures.markCompleted(new ChunkPos(1, 0));

        SiteQuery.Criteria criteria = new SiteQuery.Criteria(0, 256, 256, LAND, false,
                Set.of(LAND), Set.of(WATER), Set.of((short) 7));
        var result = SiteQuery.find(storage, 8, Y, 8, 256, 10, false, criteria, () -> false);

        assertEquals(1, result.hits().size());
        assertEquals(new SiteQuery.Hit(8, 70, 8, LAND, 0, 64, 144), result.hits().get(0));
    }

    @Test
    void eachEnabledCriterionRejectsItsOwnNonmatchingCandidate() {
        PreviewStorage storage = new PreviewStorage(-64, 320);
        writeFine(storage, 8, 8, Y, PreviewStorage.FLAG_BIOME, OTHER);
        assertTrue(SiteQuery.find(storage, 8, Y, 8, 256, 20, false,
                criteria(0, 0, 0, LAND, Set.of(LAND, OTHER), Set.of(), Set.of()), () -> false).hits().isEmpty());
        writeFine(storage, 24, 8, Y, PreviewStorage.FLAG_BIOME, LAND);
        writeHeightNeighborhood(storage, 24, 8, 90);
        writeFine(storage, 16, 0, 0, PreviewStorage.FLAG_HEIGHT, (short) 92);
        assertTrue(SiteQuery.find(storage, 24, Y, 8, 256, 20, false,
                criteria(1, 0, 0, LAND, Set.of(LAND), Set.of(), Set.of()), () -> false).hits().isEmpty());
        assertTrue(SiteQuery.find(storage, 40, Y, 8, 256, 20, false,
                criteria(0, 16, 0, LAND, Set.of(LAND), Set.of(WATER), Set.of()), () -> false).hits().isEmpty());
        assertTrue(SiteQuery.find(storage, 56, Y, 8, 256, 20, false,
                criteria(0, 0, 16, LAND, Set.of(LAND), Set.of(), Set.of((short) 7)), () -> false).hits().isEmpty());
    }

    @Test
    void negativeCoordinatesAndRadiusSquareBoundaryAreIncluded() {
        PreviewStorage storage = new PreviewStorage(-64, 320);
        writeFine(storage, -8, 8, Y, PreviewStorage.FLAG_BIOME, LAND);
        var result = SiteQuery.find(storage, -264, Y, 8, 256, 10, false,
                criteria(0, 0, 0, -1, Set.of(LAND), Set.of(), Set.of()), () -> false);
        assertEquals(1, result.hits().size());
        assertEquals(-8, result.hits().get(0).x());
        assertEquals(8, result.hits().get(0).z());
    }

    @Test
    void requiresFineCompletedBiomeAndDoesNotTreatMissingSamplesAsMatches() {
        PreviewStorage storage = new PreviewStorage(-64, 320);
        PreviewSection coarse = storage.section4(new ChunkPos(0, 0), Y, PreviewStorage.FLAG_BIOME);
        coarse.set(2, 2, LAND);
        coarse.markCompletedCoarse(new ChunkPos(0, 0));
        PreviewSection unwritten = storage.section4(new ChunkPos(1, 0), Y, PreviewStorage.FLAG_BIOME);
        unwritten.markCompleted(new ChunkPos(1, 0));
        var result = SiteQuery.find(storage, 8, Y, 8, 256, 10, false,
                criteria(0, 0, 0, -1, Set.of(LAND), Set.of(), Set.of()), () -> false);
        assertTrue(result.hits().isEmpty());
        assertEquals(0, storage.sampledCount(Y, PreviewStorage.FLAG_HEIGHT));
    }

    @Test
    void fullColumnUsesYZeroFineCompletionButReadsRequestedBiomeLayer() {
        PreviewStorage storage = new PreviewStorage(-64, 320);
        writeFine(storage, 8, 8, Y, PreviewStorage.FLAG_BIOME, LAND);
        storage.section4(new ChunkPos(0, 0), 0, PreviewStorage.FLAG_BIOME).markCompleted(new ChunkPos(0, 0));
        var result = SiteQuery.find(storage, 8, Y, 8, 256, 10, true,
                criteria(0, 0, 0, -1, Set.of(LAND), Set.of(), Set.of()), () -> false);
        assertEquals(1, result.hits().size());
        assertEquals(Y, result.hits().get(0).y());

        PreviewStorage incomplete = new PreviewStorage(-64, 320);
        writeFine(incomplete, 8, 8, Y, PreviewStorage.FLAG_BIOME, LAND);
        incomplete.section4(new ChunkPos(0, 0), 0, PreviewStorage.FLAG_BIOME)
                .markCompletedCoarse(new ChunkPos(0, 0));
        assertTrue(SiteQuery.find(incomplete, 8, Y, 8, 256, 10, true,
                criteria(0, 0, 0, -1, Set.of(LAND), Set.of(), Set.of()), () -> false).hits().isEmpty());
    }

    @Test
    void distanceLimitsAreCircularAndAbsentWaterOrVillageNeverRelaxesCriteria() {
        PreviewStorage storage = new PreviewStorage(-64, 320);
        writeFine(storage, 8, 8, Y, PreviewStorage.FLAG_BIOME, LAND);
        writeFine(storage, 24, 8, Y, PreviewStorage.FLAG_BIOME, WATER); // squared distance 256
        var structure = (PreviewSectionStructure) storage.section4(new ChunkPos(0, 0), 0,
                PreviewStorage.FLAG_STRUCT_START);
        structure.addStructure(new PreviewSection.PreviewStruct(new BlockPos(24, 40, 8), (short) 7,
                new BoundingBox(24, 40, 8, 24, 40, 8)));
        structure.markCompleted(new ChunkPos(1, 0));

        var exact = SiteQuery.find(storage, 8, Y, 8, 256, 10, false,
                criteria(0, 16, 16, LAND, Set.of(LAND), Set.of(WATER), Set.of((short) 7)), () -> false);
        assertEquals(1, exact.hits().size());
        var shortDistance = SiteQuery.find(storage, 8, Y, 8, 256, 10, false,
                criteria(0, 15, 15, LAND, Set.of(LAND), Set.of(WATER), Set.of((short) 7)), () -> false);
        assertTrue(shortDistance.hits().isEmpty());
        assertTrue(SiteQuery.find(storage, 8, Y, 8, 256, 10, false,
                criteria(0, 256, 0, LAND, Set.of(LAND), Set.of(), Set.of()), () -> false).hits().isEmpty());
        assertTrue(SiteQuery.find(storage, 8, Y, 8, 256, 10, false,
                criteria(0, 0, 256, LAND, Set.of(LAND), Set.of(), Set.of((short) 9)), () -> false).hits().isEmpty());
    }

    @Test
    void villageDistanceIsInclusiveAndIndependentOfWaterAndRelief() {
        PreviewStorage storage = new PreviewStorage(-64, 320);
        writeFine(storage, 8, 8, Y, PreviewStorage.FLAG_BIOME, LAND);
        addVillage(storage, 24, 40, 8, (short) 7);

        var exact = SiteQuery.find(storage, 8, Y, 8, 256, 10, false,
                criteria(0, 0, 16, -1, Set.of(LAND), Set.of(), Set.of((short) 7)), () -> false);
        assertEquals(1, exact.hits().size());
        assertEquals(256, exact.hits().get(0).villageSquared());
        assertEquals(-1, exact.hits().get(0).waterSquared());
        assertEquals(-1, exact.hits().get(0).relief());

        var outside = SiteQuery.find(storage, 8, Y, 8, 256, 10, false,
                criteria(0, 0, 15, -1, Set.of(LAND), Set.of(), Set.of((short) 7)), () -> false);
        assertTrue(outside.hits().isEmpty());
    }

    @Test
    void villageDistanceRejectsDiagonalAndOutOfRangeMarkers() {
        PreviewStorage diagonal = new PreviewStorage(-64, 320);
        writeFine(diagonal, 8, 8, Y, PreviewStorage.FLAG_BIOME, LAND);
        addVillage(diagonal, 20, 40, 20, (short) 7);
        assertTrue(SiteQuery.find(diagonal, 8, Y, 8, 256, 10, false,
                criteria(0, 0, 16, -1, Set.of(LAND), Set.of(), Set.of((short) 7)), () -> false).hits().isEmpty());

        PreviewStorage outsideRange = new PreviewStorage(-64, 320);
        writeFine(outsideRange, 8, 8, Y, PreviewStorage.FLAG_BIOME, LAND);
        addVillage(outsideRange, 40, 40, 8, (short) 7);
        assertTrue(SiteQuery.find(outsideRange, 8, Y, 8, 256, 10, false,
                criteria(0, 0, 16, -1, Set.of(LAND), Set.of(), Set.of((short) 7)), () -> false).hits().isEmpty());
    }

    @Test
    void nearestVillageIsSelectedRegardlessOfMarkerIterationOrder() {
        PreviewStorage storage = new PreviewStorage(-64, 320);
        writeFine(storage, 8, 8, Y, PreviewStorage.FLAG_BIOME, LAND);
        addVillage(storage, 24, 40, 8, (short) 7);
        addVillage(storage, 12, 40, 8, (short) 7);

        var result = SiteQuery.find(storage, 8, Y, 8, 256, 10, false,
                criteria(0, 0, 16, -1, Set.of(LAND), Set.of(), Set.of((short) 7)), () -> false);
        assertEquals(1, result.hits().size());
        assertEquals(16, result.hits().get(0).villageSquared());
    }

    @Test
    void reliefRequiresAllFineHeightSamplesAndReturnsCenterHeight() {
        PreviewStorage storage = new PreviewStorage(-64, 320);
        writeFine(storage, 8, 8, Y, PreviewStorage.FLAG_BIOME, LAND);
        writeHeightNeighborhood(storage, 8, 8, 70);
        var found = SiteQuery.find(storage, 8, Y, 8, 256, 10, false,
                criteria(1, 0, 0, -1, Set.of(LAND), Set.of(), Set.of()), () -> false);
        assertEquals(70, found.hits().get(0).y());
        assertEquals(0, found.hits().get(0).relief());

        PreviewStorage missing = new PreviewStorage(-64, 320);
        writeFine(missing, 8, 8, Y, PreviewStorage.FLAG_BIOME, LAND);
        writeHeightNeighborhood(missing, 8, 8, 70);
        PreviewSection partial = missing.section4(new ChunkPos(1, 1), 0, PreviewStorage.FLAG_HEIGHT);
        partial.markCompletedCoarse(new ChunkPos(1, 1)); // data without fine completion
        assertTrue(SiteQuery.find(missing, 8, Y, 8, 256, 10, false,
                criteria(1, 0, 0, -1, Set.of(LAND), Set.of(), Set.of()), () -> false).hits().isEmpty());
    }

    @Test
    void sortsByRequestedPolicyThenCoordinatesAndTruncates() {
        PreviewStorage storage = new PreviewStorage(-64, 320);
        writeFine(storage, 8, 8, Y, PreviewStorage.FLAG_BIOME, LAND);
        writeFine(storage, 24, 8, Y, PreviewStorage.FLAG_BIOME, LAND);
        writeFine(storage, 8, 24, Y, PreviewStorage.FLAG_BIOME, LAND);
        var nearest = SiteQuery.find(storage, 8, Y, 8, 256, 2, false,
                criteria(0, 0, 0, -1, Set.of(LAND), Set.of(), Set.of()), () -> false);
        assertEquals(2, nearest.hits().size());
        assertEquals(8, nearest.hits().get(0).x());
        assertEquals(8, nearest.hits().get(0).z());
        assertEquals(8, nearest.hits().get(1).x());
        assertEquals(24, nearest.hits().get(1).z());

        var cancelledCalls = new AtomicInteger();
        var cancelled = SiteQuery.find(storage, 8, Y, 8, 256, 10, false,
                criteria(0, 0, 0, -1, Set.of(LAND), Set.of(), Set.of()),
                () -> cancelledCalls.incrementAndGet() > 1);
        assertTrue(cancelled.hits().isEmpty());
    }

    @Test
    void flattestFirstUsesNegativeHeightsAndRanksBeforeLimiting() {
        PreviewStorage storage = new PreviewStorage(-64, 320);
        for (int x : new int[]{8, 40}) {
            writeFine(storage, x, 8, Y, PreviewStorage.FLAG_BIOME, LAND);
            writeHeightNeighborhood(storage, x, 8, -12);
        }
        writeFine(storage, 8, 8, 0, PreviewStorage.FLAG_HEIGHT, (short) 0);
        var options = new SiteQuery.Criteria(0, 0, 0, LAND, false, Set.of(LAND), Set.of(), Set.of());
        var result = SiteQuery.find(storage, 8, Y, 8, 256, 1, false, options, () -> false);
        assertEquals(new SiteQuery.Hit(40, -12, 8, LAND, 0, -1, -1), result.hits().get(0));
        assertEquals(2, result.sampled());
    }

    @Test
    void cancellationAfterFindingSiteDiscardsPartialHits() {
        PreviewStorage storage = new PreviewStorage(-64, 320);
        writeFine(storage, -248, -248, Y, PreviewStorage.FLAG_BIOME, LAND);
        AtomicInteger calls = new AtomicInteger();

        var result = SiteQuery.find(storage, 8, Y, 8, 256, 10, false,
                criteria(0, 0, 0, -1, Set.of(LAND), Set.of(), Set.of()),
                () -> calls.incrementAndGet() > 2);
        assertTrue(result.hits().isEmpty());
    }

    @Test
    void checksWaterBeyondSearchBoundaryAndRejectsDiagonalOutsideCircle() {
        PreviewStorage storage = new PreviewStorage(-64, 320);
        writeFine(storage, 264, 8, Y, PreviewStorage.FLAG_BIOME, LAND);
        writeFine(storage, 296, 12, Y, PreviewStorage.FLAG_BIOME, WATER);
        var options = criteria(0, 32, 0, -1, Set.of(LAND), Set.of(WATER), Set.of());
        assertTrue(SiteQuery.find(storage, 8, Y, 8, 256, 1, false, options, () -> false).hits().isEmpty());
        writeFine(storage, 296, 8, Y, PreviewStorage.FLAG_BIOME, WATER);
        var result = SiteQuery.find(storage, 8, Y, 8, 256, 1, false, options, () -> false);
        assertEquals(1024, result.hits().get(0).waterSquared());
    }

    @Test
    void randomizedSiteTopKMatchesIndependentScalarFullSort() {
        for (int seed = 0; seed < 3; seed++) {
            int x = seed == 0 ? 0 : -19, z = seed == 0 ? 0 : -37;
            for (boolean fullColumn : new boolean[]{false, true}) {
                SiteFixture fixture = randomSiteFixture(new Random(0x53495445L + seed), x, z, fullColumn);
                for (boolean nearest : new boolean[]{true, false}) {
                    for (boolean filters : new boolean[]{false, true}) {
                        var options = new SiteQuery.Criteria(filters ? 3 : 0, filters ? 64 : 0,
                                filters ? 160 : 0, filters ? LAND : (short) -1, nearest,
                                Set.of(LAND, OTHER), Set.of(WATER), Set.of((short) 7));
                        for (int limit : new int[]{0, 1, 256, 4096, Integer.MAX_VALUE}) {
                            var expected = fullSortSites(fixture, x, z, limit, options, () -> false);
                            var actual = SiteQuery.find(fixture.storage, x, Y, z, 256, limit, fullColumn, options, () -> false);
                            assertEquals(expected, actual, "seed=" + seed + ", nearest=" + nearest
                                    + ", filters=" + filters + ", fullColumn=" + fullColumn + ", K=" + limit);
                            if (limit > 0 && options.needsHeight()) assertTrue(expected.missingHeight() > 0);
                        }
                        if (!filters) assertTrue(fullSortSites(fixture, x, z, 4096, options, () -> false).hits().size() > 256);
                    }
                }
            }
        }
    }

    @Test
    void siteCancellationMatchesOldPollingAndDiscardsAllMetricsEvenAfterHeapFills() {
        SiteFixture fixture = randomSiteFixture(new Random(721), -19, -37, false);
        for (boolean nearest : new boolean[]{true, false}) {
            var options = new SiteQuery.Criteria(0, 0, 0, (short) -1, nearest,
                    Set.of(LAND, OTHER), Set.of(), Set.of());
            for (int limit : new int[]{0, 1, 256, 4096}) {
                // 32 rows, plus entry and final checks: include cancellation at the final check.
                for (int stop : new int[]{0, 1, 2, 12, 33, 34}) {
                    AtomicInteger expectedCalls = new AtomicInteger(), actualCalls = new AtomicInteger();
                    var expected = fullSortSites(fixture, -19, -37, limit, options, () -> expectedCalls.incrementAndGet() > stop);
                    var actual = SiteQuery.find(fixture.storage, -19, Y, -37, 256, limit, false, options,
                            () -> actualCalls.incrementAndGet() > stop);
                    assertEquals(expected, actual, "cancel=" + stop + ", K=" + limit + ", nearest=" + nearest);
                    assertEquals(expectedCalls.get(), actualCalls.get(), "cancellation polling changed");
                }
            }
        }
    }

    @Test
    void equalReliefAndDistanceUseXThenZAtTheTopKBoundary() {
        PreviewStorage storage = new PreviewStorage(-64, 320);
        List<SiteQuery.Hit> expected = new ArrayList<>();
        for (int[] point : new int[][]{{-8, -8}, {-8, 8}, {8, -8}, {8, 8}}) {
            writeFine(storage, point[0], point[1], Y, PreviewStorage.FLAG_BIOME, LAND);
            writeHeightNeighborhood(storage, point[0], point[1], -12);
            expected.add(new SiteQuery.Hit(point[0], -12, point[1], LAND, 0, -1, -1));
        }
        var options = new SiteQuery.Criteria(0, 0, 0, LAND, false, Set.of(LAND), Set.of(), Set.of());
        for (int limit = 1; limit <= expected.size(); limit++) {
            assertEquals(expected.subList(0, limit),
                    SiteQuery.find(storage, 0, Y, 0, 256, limit, false, options, () -> false).hits());
        }
    }

    private record SiteFixture(PreviewStorage storage, int firstX, int firstZ, int width, int depth,
                               boolean fullColumn, List<WaterSample> water, List<SiteVillage> villages) {}
    private record WaterSample(int x, int z) {}
    private record SiteVillage(int x, int z, short id) {}

    private static SiteFixture randomSiteFixture(Random random, int x, int z, boolean fullColumn) {
        PreviewStorage storage = new PreviewStorage(-64, 320);
        int firstX = Math.floorDiv(x - 256 + 7, 16) * 16 + 8;
        int lastX = Math.floorDiv(x + 256 - 8, 16) * 16 + 8;
        int firstZ = Math.floorDiv(z - 256 + 7, 16) * 16 + 8;
        int lastZ = Math.floorDiv(z + 256 - 8, 16) * 16 + 8;
        int width = (lastX - firstX) / 16 + 1, depth = (lastZ - firstZ) / 16 + 1;
        List<WaterSample> water = new ArrayList<>();
        // Heights cover the complete 5x5 quart stencil, with flat regions, relief ties,
        // negative levels and deliberately unwritten cells. Mark chunks fine independently.
        for (int qx = firstX / 4 - 2; qx <= lastX / 4 + 2; qx++) {
            for (int qz = firstZ / 4 - 2; qz <= lastZ / 4 + 2; qz++) {
                short level = (short) (-20 + Math.floorMod(qx / 16, 3) * 2 + Math.floorMod(qz / 16, 3));
                if (random.nextInt(350) == 0) level = Short.MIN_VALUE;
                writeFine(storage, qx * 4, qz * 4, 0, PreviewStorage.FLAG_HEIGHT, level);
            }
        }
        for (int row = 0; row < depth; row++) for (int col = 0; col < width; col++) {
            int bx = firstX + 16 * col, bz = firstZ + 16 * row;
            short id = random.nextInt(8) == 0 ? WATER : random.nextInt(5) == 0 ? OTHER : LAND;
            if (row == 0 && col == 0) id = LAND;
            ChunkPos chunk = new ChunkPos(Math.floorDiv(bx, 16), Math.floorDiv(bz, 16));
            PreviewSection data = storage.section4(chunk, Y, PreviewStorage.FLAG_BIOME);
            data.set(bx / 4 - data.quartX(), bz / 4 - data.quartZ(), id);
            if (fullColumn) data.markCompleted(chunk);
            PreviewSection completion = storage.section4(chunk, fullColumn ? 0 : Y, PreviewStorage.FLAG_BIOME);
            int mark = row == 0 && col == 0 ? 0 : random.nextInt(12);
            if (mark < 8) completion.markCompleted(chunk);
            if (mark == 8) completion.markCompletedCoarse(chunk);
            if (mark == 9) completion.markCompletedQuarter(chunk);
            if (mark == 10) { completion.markCompleted(chunk); completion.markCompletedCoarse(chunk); }
            if (id == WATER && mark < 8) water.add(new WaterSample(bx, bz));
        }
        // Ensure a missing-height candidate is encountered before/after a small heap fills.
        writeFine(storage, firstX, firstZ, 0, PreviewStorage.FLAG_HEIGHT, Short.MIN_VALUE);
        List<SiteVillage> villages = List.of(new SiteVillage(x - 128, z - 128, (short) 7),
                new SiteVillage(x + 128, z + 128, (short) 7), new SiteVillage(x, z, (short) 9));
        for (SiteVillage village : villages) addVillage(storage, village.x, 40, village.z, village.id);
        return new SiteFixture(storage, firstX, firstZ, width, depth, fullColumn, water, villages);
    }

    /** Independent old-style gather/sort/truncate path using scalar storage reads and brute-force metrics. */
    private static SiteQuery.Result fullSortSites(SiteFixture fixture, int x, int z, int limit,
                                                  SiteQuery.Criteria options, BooleanSupplier cancelled) {
        SiteQuery.Result cancelledResult = new SiteQuery.Result(List.of(), 0, 0, 0, false, false);
        if (limit == 0 || cancelled.getAsBoolean()) return cancelledResult;
        List<SiteQuery.Hit> hits = new ArrayList<>();
        int sampled = 0, missingHeight = 0;
        for (int row = 0; row < fixture.depth; row++) {
            if (cancelled.getAsBoolean()) return cancelledResult;
            int bz = fixture.firstZ + row * 16;
            for (int col = 0; col < fixture.width; col++) {
                int bx = fixture.firstX + col * 16;
                int completionY = fixture.fullColumn ? 0 : Y / 4;
                short id = scalarFine(fixture.storage, bx / 4, bz / 4, Y / 4, completionY, PreviewStorage.FLAG_BIOME);
                if (id < 0) continue;
                sampled++;
                if (!options.landIds().contains(id) || (options.biome() >= 0 && options.biome() != id)) continue;
                int level = Y, relief = -1;
                if (options.needsHeight()) {
                    int low = Short.MAX_VALUE, high = Short.MIN_VALUE;
                    boolean missing = false;
                    for (int oz = -2; oz <= 2; oz++) for (int ox = -2; ox <= 2; ox++) {
                        short value = scalarFine(fixture.storage, bx / 4 + ox, bz / 4 + oz, 0, 0, PreviewStorage.FLAG_HEIGHT);
                        if (value == Short.MIN_VALUE) missing = true;
                        low = Math.min(low, value);
                        high = Math.max(high, value);
                    }
                    if (missing) { missingHeight++; continue; }
                    relief = high - low;
                    if (options.relief() > 0 && relief > options.relief()) continue;
                    level = fixture.storage.getRawData4(bx / 4, 0, bz / 4, PreviewStorage.FLAG_HEIGHT);
                }
                int waterSquared = -1;
                if (options.water() > 0) {
                    waterSquared = Integer.MAX_VALUE;
                    for (WaterSample sample : fixture.water) {
                        int dx = sample.x - bx, dz = sample.z - bz;
                        waterSquared = Math.min(waterSquared, dx * dx + dz * dz);
                    }
                    if (waterSquared > options.water() * options.water()) continue;
                }
                int villageSquared = -1;
                if (options.village() > 0) {
                    villageSquared = Integer.MAX_VALUE;
                    for (SiteVillage village : fixture.villages) {
                        if (!options.villageIds().contains(village.id)) continue;
                        int dx = village.x - bx, dz = village.z - bz;
                        villageSquared = Math.min(villageSquared, dx * dx + dz * dz);
                    }
                    if (villageSquared > options.village() * options.village()) continue;
                }
                hits.add(new SiteQuery.Hit(bx, level, bz, id, relief, waterSquared, villageSquared));
            }
        }
        if (cancelled.getAsBoolean()) return cancelledResult;
        Comparator<SiteQuery.Hit> order = (a, b) -> {
            int comparison = options.nearest() ? 0 : Integer.compare(a.relief(), b.relief());
            long adx = (long) a.x() - x, adz = (long) a.z() - z;
            long bdx = (long) b.x() - x, bdz = (long) b.z() - z;
            if (comparison == 0) comparison = Long.compare(adx * adx + adz * adz, bdx * bdx + bdz * bdz);
            if (comparison == 0) comparison = Integer.compare(a.x(), b.x());
            if (comparison == 0) comparison = Integer.compare(a.z(), b.z());
            return comparison;
        };
        hits.sort(order);
        return new SiteQuery.Result(hits.subList(0, Math.min(limit, hits.size())), sampled,
                fixture.width * fixture.depth, missingHeight, false, false);
    }

    private static short scalarFine(PreviewStorage storage, int qx, int qz, int dataY, int completionY, long flags) {
        return storage.isChunkSampledFine(qx, completionY, qz, flags)
                ? storage.getRawData4(qx, dataY, qz, flags) : Short.MIN_VALUE;
    }

    private static void addVillage(PreviewStorage storage, int x, int y, int z, short id) {
        ChunkPos chunk = new ChunkPos(Math.floorDiv(x, 16), Math.floorDiv(z, 16));
        PreviewSectionStructure section = (PreviewSectionStructure) storage.section4(
                chunk, 0, PreviewStorage.FLAG_STRUCT_START);
        section.addStructure(new PreviewSection.PreviewStruct(new BlockPos(x, y, z), id,
                new BoundingBox(x, y, z, x, y, z)));
    }

    private static SiteQuery.Criteria criteria(int relief, int water, int village, int biome,
                                                Set<Short> land, Set<Short> waterIds, Set<Short> villageIds) {
        return new SiteQuery.Criteria(relief, water, village, (short) biome, true, land, waterIds, villageIds);
    }

    private static void writeFine(PreviewStorage storage, int x, int z, int y, long flag, short value) {
        ChunkPos chunk = new ChunkPos(Math.floorDiv(x, 16), Math.floorDiv(z, 16));
        PreviewSection section = storage.section4(chunk, y, flag);
        int qx = QuartPos.fromBlock(x), qz = QuartPos.fromBlock(z);
        section.set(qx - section.quartX(), qz - section.quartZ(), value);
        section.markCompleted(chunk);
    }

    private static void writeHeightNeighborhood(PreviewStorage storage, int cx, int cz, int height) {
        for (int x = cx - 8; x <= cx + 8; x += 4) {
            for (int z = cz - 8; z <= cz + 8; z += 4) {
                writeFine(storage, x, z, 0, PreviewStorage.FLAG_HEIGHT, (short) height);
            }
        }
    }
}
