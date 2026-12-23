package caeruleusTait.world.preview.backend.storage;

import caeruleusTait.world.preview.WorldPreview;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

class MapTargetQueryTest {
    @org.junit.jupiter.api.BeforeAll
    static void bootstrapRegistries() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    @BeforeEach
    void bootstrap() throws Exception { TestBootstrap.installWorldPreview(); }

    @Test
    void biomeFindUsesStoredSamplesAtNonZeroYAndNegativeChunks() {
        PreviewStorage storage = new PreviewStorage(-64, 320);
        PreviewSection section = storage.section4(new ChunkPos(-1, 1), 64, PreviewStorage.FLAG_BIOME);
        // sample at block (-12, 20), quart (-3, 5), relative to section (-64, 0)
        // Both samples are in chunk (-1, 1). The first is nearest the chunk
        // center, while the second is nearest the query origin (0, 0).
        section.set(Math.floorMod(net.minecraft.core.QuartPos.fromBlock(-12), PreviewSection.SIZE),
                Math.floorMod(net.minecraft.core.QuartPos.fromBlock(20), PreviewSection.SIZE), (short)7); // (-12, 20)
        section.set(Math.floorMod(net.minecraft.core.QuartPos.fromBlock(-4), PreviewSection.SIZE),
                Math.floorMod(net.minecraft.core.QuartPos.fromBlock(16), PreviewSection.SIZE), (short)7); // (-4, 16)
        section.markCompleted(new ChunkPos(-1, 1)); // layer completion for block Y=64

        var result = MapTargetQuery.find(storage, MapTargetQuery.Kind.BIOME, (short)7,
                0, 64, 0, 256, 10, () -> false);
        assertEquals(1, result.hits().size());
        assertEquals(new MapTargetQuery.Hit(-4, 64, 16), result.hits().get(0));
        assertEquals(1, result.sampledChunks());
        assertTrue(result.totalChunks() > result.sampledChunks());
    }

    @Test
    void fullColumnFindUsesYZeroCompletionButReadsRequestedNonZeroY() {
        PreviewStorage storage = new PreviewStorage(-64, 320);
        PreviewSection data = storage.section4(new ChunkPos(0, 0), 64, PreviewStorage.FLAG_BIOME);
        data.set(Math.floorMod(net.minecraft.core.QuartPos.fromBlock(12), PreviewSection.SIZE),
                Math.floorMod(net.minecraft.core.QuartPos.fromBlock(4), PreviewSection.SIZE), (short)9);
        PreviewSection completion = storage.section4(new ChunkPos(0, 0), 0, PreviewStorage.FLAG_BIOME);
        completion.markCompleted(new ChunkPos(0, 0));

        var result = MapTargetQuery.find(storage, MapTargetQuery.Kind.BIOME, (short)9,
                0, 64, 0, 256, 10, true, () -> false);
        assertEquals(1, result.hits().size());
        assertEquals(new MapTargetQuery.Hit(12, 64, 4), result.hits().get(0));
        assertEquals(1, result.sampledChunks());

        // The legacy signature is the single-layer mode and therefore does not treat
        // the Y=0 column completion as completion of a different Y layer.
        var singleLayer = MapTargetQuery.find(storage, MapTargetQuery.Kind.BIOME, (short)9,
                0, 64, 0, 256, 10, () -> false);
        assertEquals(0, singleLayer.sampledChunks());
    }

    @Test
    void biomeFindRequiresFineCompletionAndRejectsCoarseQuarterOrMixedMarks() {
        PreviewStorage storage = new PreviewStorage(-64, 320);
        PreviewSection coarse = writeBiomeSample(storage, 8, 64, 8, (short) 5);
        coarse.markCompletedCoarse(new ChunkPos(0, 0));
        PreviewSection quarter = writeBiomeSample(storage, 24, 64, 8, (short) 5);
        quarter.markCompletedQuarter(new ChunkPos(1, 0));
        PreviewSection mixed = writeBiomeSample(storage, 40, 64, 8, (short) 5);
        mixed.markCompleted(new ChunkPos(2, 0));
        mixed.markCompletedCoarse(new ChunkPos(2, 0));

        var result = MapTargetQuery.find(storage, MapTargetQuery.Kind.BIOME, (short) 5,
                8, 64, 8, 256, 10, () -> false);
        assertTrue(result.hits().isEmpty());
        assertEquals(0, result.sampledChunks());
    }

    @Test
    void fullColumnBiomeFindRejectsCoarseCompletionAtYZero() {
        PreviewStorage storage = new PreviewStorage(-64, 320);
        writeBiomeSample(storage, 12, 64, 4, (short) 9);
        storage.section4(new ChunkPos(0, 0), 0, PreviewStorage.FLAG_BIOME)
                .markCompletedCoarse(new ChunkPos(0, 0));

        var result = MapTargetQuery.find(storage, MapTargetQuery.Kind.BIOME, (short) 9,
                0, 64, 0, 256, 10, true, () -> false);
        assertTrue(result.hits().isEmpty());
        assertEquals(0, result.sampledChunks());
    }

    @Test
    void cancellationAfterFindingBiomeDiscardsPartialHits() {
        PreviewStorage storage = new PreviewStorage(-64, 320);
        writeBiomeSample(storage, -248, 64, -248, (short) 1).markCompleted(new ChunkPos(-16, -16));
        AtomicInteger calls = new AtomicInteger();

        var result = MapTargetQuery.find(storage, MapTargetQuery.Kind.BIOME, (short) 1,
                0, 64, 0, 256, 10, () -> calls.incrementAndGet() > 2);
        assertTrue(result.hits().isEmpty());
        assertEquals(1, result.sampledChunks());
    }

    @Test
    void structureSearchUsesBoundingBoxCenterAndDeduplicatesStoredCopies() {
        PreviewStorage storage = new PreviewStorage(-64, 320);
        var structure = new PreviewSection.PreviewStruct(new BlockPos(-8, 40, 4), (short)11,
                new BoundingBox(-11, 30, 1, -6, 50, 7));
        PreviewSectionStructure source = (PreviewSectionStructure) storage.section4(
                new ChunkPos(-1, 0), 0, PreviewStorage.FLAG_STRUCT_START);
        source.addStructure(structure);
        source.addStructure(structure);
        source.markCompletedCoarse(new ChunkPos(-1, 0));

        var result = MapTargetQuery.find(storage, MapTargetQuery.Kind.STRUCTURE, (short)11,
                0, 64, 0, 256, 5, () -> false);
        assertEquals(1, result.hits().size());
        // The inclusive BB midpoint truncates toward zero in StructureAnchor; the
        // negative odd sum (-17) therefore maps to -8, not floorDiv's -9.
        assertEquals(new MapTargetQuery.Hit(-8, 40, 4), result.hits().get(0));
        assertEquals(1, result.sampledChunks()); // structure completion is always stored at Y=0
    }

    @Test
    void structureSearchFindsAnchorWhenStartSectionIsAcrossBoundary() {
        PreviewStorage storage = new PreviewStorage(-64, 320);
        PreviewSectionStructure source = (PreviewSectionStructure) storage.section4(
                new ChunkPos(32, 0), 0, PreviewStorage.FLAG_STRUCT_START);
        source.addStructure(new PreviewSection.PreviewStruct(new BlockPos(256, 40, 8), (short) 11,
                new BoundingBox(-8, 30, 1, 520, 50, 10)));

        var result = MapTargetQuery.find(storage, MapTargetQuery.Kind.STRUCTURE, (short) 11,
                0, 64, 0, 256, 5, () -> false);
        assertEquals(1, result.hits().size());
        assertEquals(new MapTargetQuery.Hit(256, 40, 8), result.hits().get(0));
    }

    @Test
    void cancellationReturnsEmptyAndDoesNotAllocateStorage() {
        PreviewStorage storage = new PreviewStorage(-64, 320);
        AtomicInteger calls = new AtomicInteger();
        var result = MapTargetQuery.find(storage, MapTargetQuery.Kind.BIOME, (short)1,
                0, 64, 0, 256, 10, () -> calls.incrementAndGet() > 2);
        assertTrue(result.hits().isEmpty());
        assertEquals(0, storage.sampledCount(64, PreviewStorage.FLAG_BIOME));
        assertNull(storage.sampledBounds(64, PreviewStorage.FLAG_BIOME));
    }

    @Test
    void randomizedBiomeTopKMatchesIndependentFullSortIncludingCoverageAndCancellation() {
        int[] limits = {0, 1, 256, 4096, Integer.MAX_VALUE};
        for (int seed = 0; seed < 4; seed++) {
            Random random = new Random(0x4d41504c + seed);
            int x = seed % 2 == 0 ? 0 : -19, z = seed % 2 == 0 ? 0 : -37;
            for (boolean fullColumn : new boolean[]{false, true}) {
                PreviewStorage storage = new PreviewStorage(-64, 320);
                List<BiomeChunk> chunks = randomBiomeChunks(storage, random, x, z, fullColumn);
                for (int limit : limits) {
                    var expected = fullSortBiome(chunks, x, z, limit, () -> false);
                    var actual = MapTargetQuery.find(storage, MapTargetQuery.Kind.BIOME, (short) 7,
                            x, 64, z, 256, limit, fullColumn, () -> false);
                    assertEquals(expected, actual, "seed=" + seed + ", fullColumn=" + fullColumn + ", K=" + limit);
                    if (limit > 0) assertTrue(expected.hits().size() > 0);
                }
                assertTrue(fullSortBiome(chunks, x, z, 4096, () -> false).hits().size() > 256);
                // Entry, first chunk, after retained hits, late scan, and one poll after completion.
                for (int stop : new int[]{0, 1, 30, 700, chunks.size() + 1}) {
                    for (int limit : new int[]{0, 1, 256, 4096}) {
                        AtomicInteger expectedCalls = new AtomicInteger(), actualCalls = new AtomicInteger();
                        var expected = fullSortBiome(chunks, x, z, limit, () -> expectedCalls.incrementAndGet() > stop);
                        var actual = MapTargetQuery.find(storage, MapTargetQuery.Kind.BIOME, (short) 7,
                                x, 64, z, 256, limit, fullColumn, () -> actualCalls.incrementAndGet() > stop);
                        assertEquals(expected, actual, "cancel=" + stop + ", K=" + limit);
                        assertEquals(expectedCalls.get(), actualCalls.get(), "cancellation polling changed");
                    }
                }
            }
        }
    }

    @Test
    void biomeTopKUsesDistanceThenXThenZEvenWithinAChunkTie() {
        PreviewStorage storage = new PreviewStorage(-64, 320);
        for (int[] point : new int[][]{{-4, -4}, {-4, 4}, {4, -4}, {4, 4}}) {
            writeBiomeSample(storage, point[0], 64, point[1], (short) 7)
                    .markCompleted(new ChunkPos(Math.floorDiv(point[0], 16), Math.floorDiv(point[1], 16)));
        }
        assertEquals(List.of(new MapTargetQuery.Hit(-4, 64, -4), new MapTargetQuery.Hit(-4, 64, 4)),
                MapTargetQuery.find(storage, MapTargetQuery.Kind.BIOME, (short) 7,
                        0, 64, 0, 256, 2, () -> false).hits());
        // The per-chunk winner keeps the original ox-then-oz tie order too.
        PreviewStorage tied = new PreviewStorage(-64, 320);
        writeBiomeSample(tied, 0, 64, 4, (short) 7).markCompleted(new ChunkPos(0, 0));
        writeBiomeSample(tied, 4, 64, 0, (short) 7);
        assertEquals(List.of(new MapTargetQuery.Hit(0, 64, 4)),
                MapTargetQuery.find(tied, MapTargetQuery.Kind.BIOME, (short) 7,
                        0, 64, 0, 256, 1, () -> false).hits());
    }

    @Test
    void nativeSectionReadsMatchScalarReadsAtNegativeBoundariesAcrossLattices() {
        var preview = WorldPreview.get();
        var settings = preview.renderSettings();
        var config = preview.cfg();
        int originalResolution = settings.pixelsPerChunk();
        boolean originalCompression = config.enableCompression;
        try {
            for (boolean compressed : new boolean[]{false, true}) {
                config.enableCompression = compressed;
                for (int stride : new int[]{1, 2, 4}) {
                    settings.setPixelsPerChunk(4 / stride);
                    for (boolean fullColumn : new boolean[]{false, true}) {
                        PreviewStorage storage = new PreviewStorage(-64, 320);
                        int dataY = 64, completionY = fullColumn ? 0 : dataY;
                        int nearEdge = (4 - stride) * QuartPos.SIZE;
                        PreviewSection west = writeBiomeSample(storage, -272 + nearEdge, dataY, -272 + nearEdge, (short) 7);
                        PreviewSection east = writeBiomeSample(storage, -256 + nearEdge, dataY, -256 + nearEdge, (short) 7);
                        assertNotSame(west, east);
                        assertEquals(PreviewSection.SIZE / stride, west.size());
                        assertEquals(compressed, west instanceof PreviewSectionCompressed);
                        biomeCompletion(storage, -17, -17, completionY).markCompleted(new ChunkPos(-17, -17));
                        biomeCompletion(storage, -16, -16, completionY).markCompleted(new ChunkPos(-16, -16));

                        writeBiomeSample(storage, -240, dataY, -256, (short) 7);
                        biomeCompletion(storage, -15, -16, completionY).markCompletedCoarse(new ChunkPos(-15, -16));
                        writeBiomeSample(storage, -256, dataY, -240, (short) 7);
                        biomeCompletion(storage, -16, -15, completionY).markCompletedQuarter(new ChunkPos(-16, -15));
                        writeBiomeSample(storage, -240, dataY, -240, (short) 7);
                        PreviewSection mixed = biomeCompletion(storage, -15, -15, completionY);
                        mixed.markCompleted(new ChunkPos(-15, -15));
                        mixed.markCompletedCoarse(new ChunkPos(-15, -15));
                        PreviewSection wrongLayer = writeBiomeSample(storage, -272, dataY, -256, (short) 7);
                        if (fullColumn) wrongLayer.markCompleted(new ChunkPos(-17, -16));

                        var result = assertNativeMatchesScalar(storage, (short) 7, -256, dataY, -256, fullColumn);
                        assertEquals(2, result.sampledChunks());
                        var westHit = new MapTargetQuery.Hit(-260, dataY, -260);
                        var eastHit = new MapTargetQuery.Hit(-256 + nearEdge, dataY, -256 + nearEdge);
                        assertEquals(stride == 4 ? List.of(eastHit, westHit) : List.of(westHit, eastHit), result.hits());
                    }
                }
            }
        } finally {
            settings.setPixelsPerChunk(originalResolution);
            config.enableCompression = originalCompression;
        }
    }

    @Test
    void nativeSectionReadsMatchScalarReadsAtIntExtremesAndClipToClosedBounds() {
        for (int x : new int[]{Integer.MIN_VALUE, Integer.MAX_VALUE}) {
            PreviewStorage storage = new PreviewStorage(-64, 320);
            int z = x == Integer.MIN_VALUE ? Integer.MAX_VALUE : Integer.MIN_VALUE;
            int qAlignedX = x & ~3, qAlignedZ = z & ~3;
            markFineBiome(storage, qAlignedX, 64, qAlignedZ);
            // With opposite int extremes, the inward radius endpoint on the negative axis is quart-aligned.
            if (x == Integer.MIN_VALUE) {
                markFineBiome(storage, x + 256, 64, qAlignedZ);
                markFineBiome(storage, x + 260, 64, qAlignedZ - 16);
            } else {
                markFineBiome(storage, qAlignedX, 64, z + 256);
                markFineBiome(storage, qAlignedX - 16, 64, z + 260);
            }
            var result = assertNativeMatchesScalar(storage, (short) 7, x, 64, z, false);
            var edge = x == Integer.MIN_VALUE ? new MapTargetQuery.Hit(x + 256, 64, qAlignedZ)
                    : new MapTargetQuery.Hit(qAlignedX, 64, z + 256);
            assertEquals(3, result.sampledChunks(), "a boundary chunk counts even if its matching sample is clipped");
            assertEquals(33 * 33, result.totalChunks(), "coverage denominator includes the original search square");
            assertEquals(List.of(new MapTargetQuery.Hit(qAlignedX, 64, qAlignedZ), edge), result.hits());
        }
    }

    @Test
    void missingDataSectionRetainsSentinelMatchingAndDoesNotAllocate() {
        PreviewStorage storage = new PreviewStorage(-64, 320);
        biomeCompletion(storage, 0, 0, 0).markCompleted(new ChunkPos(0, 0));
        for (int y : new int[]{64, 328}) { // missing data section, then out-of-range data layer
            for (short id : new short[]{0, Short.MIN_VALUE}) {
                var result = assertNativeMatchesScalar(storage, id, 5, y, 6, true);
                assertEquals(1, result.sampledChunks());
                assertEquals(id == Short.MIN_VALUE ? List.of(new MapTargetQuery.Hit(4, y, 4)) : List.of(), result.hits());
                assertNull(storage.getSectionIfExists(0, QuartPos.fromBlock(y), 0, PreviewStorage.FLAG_BIOME));
            }
        }
    }

    private static PreviewSection biomeCompletion(PreviewStorage storage, int cx, int cz, int y) {
        return storage.section4(new ChunkPos(cx, cz), y, PreviewStorage.FLAG_BIOME);
    }

    private static void markFineBiome(PreviewStorage storage, int x, int y, int z) {
        writeBiomeSample(storage, x, y, z, (short) 7)
                .markCompleted(new ChunkPos(Math.floorDiv(x, 16), Math.floorDiv(z, 16)));
    }

    private static MapTargetQuery.Result assertNativeMatchesScalar(PreviewStorage storage, short id,
                                                                   int x, int y, int z, boolean fullColumn) {
        ScalarStorage scalar = new ScalarStorage(storage);
        var expected = MapTargetQuery.find(scalar, MapTargetQuery.Kind.BIOME, id, x, y, z, 256, 10, fullColumn, () -> false);
        var actual = MapTargetQuery.find(storage, MapTargetQuery.Kind.BIOME, id, x, y, z, 256, 10, fullColumn, () -> false);
        assertEquals(16 * expected.sampledChunks(), scalar.reads, "fallback must dispatch all sixteen virtual scalar reads");
        assertEquals(expected, actual);
        return actual;
    }

    /** Exercise the legacy virtual read path against the very same production storage. */
    private static final class ScalarStorage extends PreviewStorage {
        private final PreviewStorage storage;
        private int reads;

        ScalarStorage(PreviewStorage storage) {
            super(0, 0);
            this.storage = storage;
        }

        @Override public boolean isChunkSampledFine(int qx, int qy, int qz, long flags) {
            return storage.isChunkSampledFine(qx, qy, qz, flags);
        }

        @Override public short getRawData4(int qx, int qy, int qz, long flags) {
            reads++;
            return storage.getRawData4(qx, qy, qz, flags);
        }

        @Override public PreviewSection getSectionIfExists(int qx, int qy, int qz, long flags) {
            throw new AssertionError("BIOME query bypassed a subclass's scalar override");
        }
    }

    private record BiomeChunk(int x, int z, boolean fine, short[] cells) {}

    private static List<BiomeChunk> randomBiomeChunks(PreviewStorage storage, Random random, int x, int z, boolean fullColumn) {
        List<BiomeChunk> chunks = new ArrayList<>();
        for (int cx = Math.floorDiv(x - 256, 16); cx <= Math.floorDiv(x + 256, 16); cx++) {
            for (int cz = Math.floorDiv(z - 256, 16); cz <= Math.floorDiv(z + 256, 16); cz++) {
                short[] cells = new short[16];
                for (int i = 0; i < cells.length; i++) cells[i] = random.nextInt(4) == 0 ? (short) 3 : (short) 7;
                ChunkPos chunk = new ChunkPos(cx, cz);
                PreviewSection data = storage.section4(chunk, 64, PreviewStorage.FLAG_BIOME);
                for (int ox = 0; ox < 4; ox++) for (int oz = 0; oz < 4; oz++) {
                    data.set(cx * 4 + ox - data.quartX(), cz * 4 + oz - data.quartZ(), cells[ox * 4 + oz]);
                }
                int mark = random.nextInt(6);
                PreviewSection completion = storage.section4(chunk, fullColumn ? 0 : 64, PreviewStorage.FLAG_BIOME);
                if (fullColumn) data.markCompleted(chunk); // must not substitute for the Y=0 mark
                if (mark <= 1) completion.markCompleted(chunk);
                if (mark == 2) completion.markCompletedCoarse(chunk);
                if (mark == 3) completion.markCompletedQuarter(chunk);
                if (mark == 4) { completion.markCompleted(chunk); completion.markCompletedCoarse(chunk); }
                chunks.add(new BiomeChunk(cx, cz, mark <= 1, cells));
            }
        }
        return chunks;
    }

    /** Model only the documented chunk/sample rules; never call the production selector/comparator. */
    private static MapTargetQuery.Result fullSortBiome(List<BiomeChunk> chunks, int x, int z, int limit,
                                                       BooleanSupplier cancelled) {
        if (limit == 0 || cancelled.getAsBoolean()) return new MapTargetQuery.Result(List.of(), 0, chunks.size());
        List<MapTargetQuery.Hit> hits = new ArrayList<>();
        int sampled = 0;
        for (BiomeChunk chunk : chunks) {
            if (cancelled.getAsBoolean()) return new MapTargetQuery.Result(List.of(), sampled, chunks.size());
            if (!chunk.fine) continue;
            sampled++;
            MapTargetQuery.Hit best = null;
            long distance = Long.MAX_VALUE;
            for (int ox = 0; ox < 4; ox++) for (int oz = 0; oz < 4; oz++) {
                int sx = chunk.x * 16 + ox * 4, sz = chunk.z * 16 + oz * 4;
                if (chunk.cells[ox * 4 + oz] != 7 || Math.abs((long) sx - x) > 256 || Math.abs((long) sz - z) > 256) continue;
                long dx = (long) sx - x, dz = (long) sz - z, d = dx * dx + dz * dz;
                if (d < distance) { distance = d; best = new MapTargetQuery.Hit(sx, 64, sz); }
            }
            if (best != null) hits.add(best);
        }
        hits.sort(Comparator.comparingLong((MapTargetQuery.Hit hit) -> {
            long dx = (long) hit.x() - x, dz = (long) hit.z() - z;
            return dx * dx + dz * dz;
        }).thenComparingInt(MapTargetQuery.Hit::x).thenComparingInt(MapTargetQuery.Hit::z));
        return new MapTargetQuery.Result(hits.subList(0, Math.min(limit, hits.size())), sampled, chunks.size());
    }

    private static PreviewSection writeBiomeSample(PreviewStorage storage, int x, int y, int z, short biome) {
        ChunkPos chunk = new ChunkPos(Math.floorDiv(x, 16), Math.floorDiv(z, 16));
        PreviewSection section = storage.section4(chunk, y, PreviewStorage.FLAG_BIOME);
        int qx = net.minecraft.core.QuartPos.fromBlock(x);
        int qz = net.minecraft.core.QuartPos.fromBlock(z);
        section.set(qx - section.quartX(), qz - section.quartZ(), biome);
        return section;
    }

    @Test
    void validatesRadiusAndIgnoresUnwrittenValues() {
        PreviewStorage storage = new PreviewStorage(-64, 320);
        assertThrows(IllegalArgumentException.class, () -> MapTargetQuery.find(storage,
                MapTargetQuery.Kind.BIOME, (short)1, 0, 64, 0, 300, 10, () -> false));
        var result = MapTargetQuery.find(storage, MapTargetQuery.Kind.BIOME, (short)0,
                0, 64, 0, 256, 10, () -> false);
        assertTrue(result.hits().isEmpty());
        assertEquals(0, result.sampledChunks());
    }
}
