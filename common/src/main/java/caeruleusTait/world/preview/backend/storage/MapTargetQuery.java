package caeruleusTait.world.preview.backend.storage;

import net.minecraft.core.QuartPos;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.function.BooleanSupplier;

/** Read-only search over data already present in preview storage. */
public final class MapTargetQuery {
    private static final int STRUCTURE_SECTION_MARGIN = PreviewSection.SIZE << 2;
    private static final int MAX_RADIUS = 2048;

    public enum Kind { STRUCTURE, BIOME }
    public record Hit(int x, int y, int z) {}
    public record Result(List<Hit> hits, int sampledChunks, int totalChunks) {
        public Result { hits = List.copyOf(hits); }
    }

    private MapTargetQuery() {}

    public static Result find(PreviewStorage storage, Kind kind, short id, int x, int y, int z,
                              int radius, int limit, BooleanSupplier cancelled) {
        return find(storage, kind, id, x, y, z, radius, limit, false, cancelled);
    }

    public static Result find(PreviewStorage storage, Kind kind, short id, int x, int y, int z,
                              int radius, int limit, boolean fullColumn, BooleanSupplier cancelled) {
        if (storage == null || kind == null || cancelled == null) throw new NullPointerException();
        if (radius != 256 && radius != 512 && radius != 1024 && radius != MAX_RADIUS)
            throw new IllegalArgumentException("Unsupported radius: " + radius);
        if (limit < 0) throw new IllegalArgumentException("limit must be >= 0");
        if (limit == 0 || cancelled.getAsBoolean()) return new Result(List.of(), 0, totalChunks(x, z, radius));

        final long minX = (long)x - radius, maxX = (long)x + radius;
        final long minZ = (long)z - radius, maxZ = (long)z + radius;
        final long minChunkX = Math.floorDiv(minX, 16), maxChunkX = Math.floorDiv(maxX, 16);
        final long minChunkZ = Math.floorDiv(minZ, 16), maxChunkZ = Math.floorDiv(maxZ, 16);
        int sampled = 0;
        final Comparator<Hit> order = Comparator.comparingLong((Hit h) -> squaredDistance(h, x, z))
                .thenComparingInt(Hit::x).thenComparingInt(Hit::z);
        final List<Hit> hits = new ArrayList<>();
        // Keep the worst retained biome hit at the root. Do not size from an untrusted limit.
        final PriorityQueue<Hit> biomeHits = kind == Kind.BIOME ? new PriorityQueue<>(order.reversed()) : null;
        final Set<Hit> seen = new HashSet<>();
        // Subclasses may override scalar reads independently of section lookup.
        final boolean useBiomeSection = kind == Kind.BIOME && storage.getClass() == PreviewStorage.class;
        for (long cx = minChunkX; cx <= maxChunkX; cx++) {
            for (long cz = minChunkZ; cz <= maxChunkZ; cz++) {
                if (cancelled.getAsBoolean()) return new Result(List.of(), sampled, totalChunks(x, z, radius));
                final long bx = cx * 16L + 8, bz = cz * 16L + 8;
                if (bx < Integer.MIN_VALUE || bx > Integer.MAX_VALUE || bz < Integer.MIN_VALUE || bz > Integer.MAX_VALUE) continue;
                final int qx = QuartPos.fromBlock((int)bx), qz = QuartPos.fromBlock((int)bz);
                final int completionY = kind == Kind.STRUCTURE || fullColumn
                        ? QuartPos.fromBlock(0) : QuartPos.fromBlock(y);
                final long flags = kind == Kind.BIOME ? PreviewStorage.FLAG_BIOME : PreviewStorage.FLAG_STRUCT_START;
                boolean chunkSampled = kind == Kind.BIOME
                        ? storage.isChunkSampledFine(qx, completionY, qz, flags)
                        : storage.isChunkSampled(qx, completionY, qz, flags);
                if (chunkSampled) sampled++;
                if (kind == Kind.BIOME && chunkSampled) {
                    int bestX = 0, bestZ = 0;
                    long bestDistance = Long.MAX_VALUE;
                    // Fine samples may occur anywhere within the chunk, not just at its center.
                    // Inspect the chunk's 4x4 quart cells and return the actual matching sample.
                    int chunkQuartX = Math.floorDiv((int)bx, 16) * 4;
                    int chunkQuartZ = Math.floorDiv((int)bz, 16) * 4;
                    int dataQuartY = QuartPos.fromBlock(y);
                    // A 4-quart-aligned chunk cannot straddle a 64-quart section.
                    // Reuse the data-layer lookup, not the completion layer. Reads remain best-effort under writes.
                    PreviewSection section = useBiomeSection
                            ? storage.getSectionIfExists(chunkQuartX, dataQuartY, chunkQuartZ, PreviewStorage.FLAG_BIOME)
                            : null;
                    for (int ox = 0; ox < 4; ox++) for (int oz = 0; oz < 4; oz++) {
                        int sampleQx = chunkQuartX + ox, sampleQz = chunkQuartZ + oz;
                        short found;
                        if (section != null) {
                            found = section.get(sampleQx - section.quartX(), sampleQz - section.quartZ());
                        } else if (useBiomeSection) {
                            found = Short.MIN_VALUE;
                        } else {
                            found = storage.getRawData4(sampleQx, dataQuartY, sampleQz, PreviewStorage.FLAG_BIOME);
                        }
                        int sampleX = QuartPos.toBlock(sampleQx), sampleZ = QuartPos.toBlock(sampleQz);
                        if (found != id || sampleX < minX || sampleX > maxX || sampleZ < minZ || sampleZ > maxZ) continue;
                        long dx = (long)sampleX - x, dz = (long)sampleZ - z;
                        long d = dx * dx + dz * dz;
                        if (d < bestDistance) { bestDistance = d; bestX = sampleX; bestZ = sampleZ; }
                    }
                    if (bestDistance != Long.MAX_VALUE) {
                        Hit worst = biomeHits.peek();
                        // Each chunk contributes at most one hit; (distance, x, z) is a total order.
                        // Compare primitives before allocating so rejected hits create no records.
                        if (biomeHits.size() < limit || betterBiomeHit(bestDistance, bestX, bestZ, worst, x, z)) {
                            if (biomeHits.size() == limit) biomeHits.poll();
                            biomeHits.add(new Hit(bestX, y, bestZ));
                        }
                    }
                }
            }
        }
        if (kind == Kind.STRUCTURE) {
            // A structure is stored only in its start work-unit section, while its bounding
            // box may cross section boundaries. Expand the storage-section scan by one
            // section (256 blocks), then clip by the bounding-box center to the requested square.
            long scanMinX = Math.floorDiv(minX - STRUCTURE_SECTION_MARGIN, STRUCTURE_SECTION_MARGIN) * STRUCTURE_SECTION_MARGIN;
            long scanMaxX = Math.floorDiv(maxX + STRUCTURE_SECTION_MARGIN, STRUCTURE_SECTION_MARGIN) * STRUCTURE_SECTION_MARGIN;
            long scanMinZ = Math.floorDiv(minZ - STRUCTURE_SECTION_MARGIN, STRUCTURE_SECTION_MARGIN) * STRUCTURE_SECTION_MARGIN;
            long scanMaxZ = Math.floorDiv(maxZ + STRUCTURE_SECTION_MARGIN, STRUCTURE_SECTION_MARGIN) * STRUCTURE_SECTION_MARGIN;
            for (long sx = scanMinX; sx <= scanMaxX; sx += STRUCTURE_SECTION_MARGIN) {
                for (long sz = scanMinZ; sz <= scanMaxZ; sz += STRUCTURE_SECTION_MARGIN) {
                    if (cancelled.getAsBoolean()) return new Result(List.of(), sampled, totalChunks(x, z, radius));
                    if (sx < Integer.MIN_VALUE || sx > Integer.MAX_VALUE || sz < Integer.MIN_VALUE || sz > Integer.MAX_VALUE) continue;
                    PreviewSection section = storage.getSectionIfExists(QuartPos.fromBlock((int)sx), QuartPos.fromBlock(0), QuartPos.fromBlock((int)sz), PreviewStorage.FLAG_STRUCT_START);
                    if (!(section instanceof PreviewSectionStructure structureSection)) continue;
                    for (PreviewSection.PreviewStruct structure : structureSection.structures()) {
                        if (structure.structureId() != id) continue;
                        var center = structure.center();
                        int hx = center.getX();
                        int hy = center.getY();
                        int hz = center.getZ();
                        if (hx < minX || hx > maxX || hz < minZ || hz > maxZ) continue;
                        Hit hit = new Hit(hx, hy, hz);
                        if (seen.add(hit)) hits.add(hit);
                    }
                }
            }
        }
        if (biomeHits != null) hits.addAll(biomeHits);
        hits.sort(order);
        if (hits.size() > limit) hits.subList(limit, hits.size()).clear();
        return new Result(hits, sampled, totalChunks(x, z, radius));
    }

    private static boolean betterBiomeHit(long distance, int x, int z, Hit worst, int originX, int originZ) {
        int comparison = Long.compare(distance, squaredDistance(worst, originX, originZ));
        if (comparison == 0) comparison = Integer.compare(x, worst.x());
        if (comparison == 0) comparison = Integer.compare(z, worst.z());
        return comparison < 0;
    }

    private static long squaredDistance(Hit hit, int x, int z) {
        long dx = (long) hit.x() - x, dz = (long) hit.z() - z;
        return dx * dx + dz * dz;
    }

    private static int totalChunks(int x, int z, int radius) {
        long minX = Math.floorDiv((long)x - radius, 16), maxX = Math.floorDiv((long)x + radius, 16);
        long minZ = Math.floorDiv((long)z - radius, 16), maxZ = Math.floorDiv((long)z + radius, 16);
        return Math.toIntExact((maxX - minX + 1) * (maxZ - minZ + 1));
    }
}
