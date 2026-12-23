package caeruleusTait.world.preview.backend.storage;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.function.BooleanSupplier;

/** Read-only, conjunctive checks at chunk centres. All distances are horizontal. */
public final class SiteQuery {
    private SiteQuery() {}

    public record Criteria(int relief, int water, int village, short biome, boolean nearest,
                           Set<Short> landIds, Set<Short> waterIds, Set<Short> villageIds) {
        public Criteria {
            if (relief < 0 || water < 0 || water > 256 || village < 0 || village > 1024 || biome < -1)
                throw new IllegalArgumentException("Invalid site criteria");
            landIds = Set.copyOf(landIds);
            waterIds = Set.copyOf(waterIds);
            villageIds = Set.copyOf(villageIds);
        }

        public boolean needsHeight() { return relief > 0 || !nearest; }
    }

    /** Inactive metrics are -1. Y is the preview layer unless a height check was requested. */
    public record Hit(int x, int y, int z, short biome, int relief, int waterSquared, int villageSquared) {}
    public record Result(List<Hit> hits, int sampled, int total, int missingHeight,
                         boolean noWaterSamples, boolean noVillageMarkers) {
        public Result { hits = List.copyOf(hits); }
    }

    private static final Result CANCELLED = new Result(List.of(), 0, 0, 0, false, false);

    public static Result find(PreviewStorage storage, int x, int y, int z, int radius, int limit,
                              boolean fullColumn, Criteria criteria, BooleanSupplier cancelled) {
        if ((radius != 256 && radius != 512 && radius != 1024 && radius != 2048) || limit < 0)
            throw new IllegalArgumentException("Invalid search extent");
        if (limit == 0 || cancelled.getAsBoolean()) return CANCELLED;
        // Work in quart coordinates throughout the grid, including across zero.
        Axis xs = Axis.around(x, radius);
        Axis zs = Axis.around(z, radius);
        int total = xs.count() * zs.count();
        int dataY = y >> 2;
        int completionY = fullColumn ? 0 : dataY;
        var villages = new ArrayList<PreviewSection.PreviewStruct>();
        if (criteria.village > 0) {
            collectVillages(storage, xs, zs, criteria, villages, cancelled);
            if (cancelled.getAsBoolean()) return CANCELLED;
            if (villages.isEmpty()) return new Result(List.of(), 0, total, 0, false, true);
        }

        SiteWaterDistances water = null;
        if (criteria.water > 0) {
            int margin = criteria.water / 4;
            int left = xs.first - margin, top = zs.first - margin;
            int width = xs.last - left + margin + 1, depth = zs.last - top + margin + 1;
            water = new SiteWaterDistances(left, top, width, depth);
            boolean found = false;
            short[] band = new short[width];
            for (int qz = top; qz < top + depth; qz++) {
                if (cancelled.getAsBoolean()) return CANCELLED;
                Arrays.fill(band, Short.MIN_VALUE);
                storage.getRawData4Band(left, qz, 1, width, 1, dataY, completionY, PreviewStorage.FLAG_BIOME, band);
                for (int i = 0; i < width; i++) {
                    if (band[i] >= 0 && criteria.waterIds.contains(band[i])) {
                        water.add(left + i, qz);
                        found = true;
                    }
                }
            }
            if (!found) return new Result(List.of(), 0, total, 0, true, false);
            if (!water.compute(cancelled)) return CANCELLED;
        }

        int sampled = 0, missingHeight = 0;
        Comparator<Hit> order = Comparator.comparingInt(hit -> squaredDistance(hit, x, z));
        if (!criteria.nearest) order = Comparator.comparingInt(Hit::relief).thenComparing(order);
        order = order.thenComparingInt(Hit::x).thenComparingInt(Hit::z);
        // Retain only the best K, but still inspect every candidate for coverage and missing heights.
        var best = new PriorityQueue<Hit>(order.reversed());
        short[] biomes = new short[xs.count()];
        int stride = xs.last - xs.first + 5;
        short[] heights = criteria.needsHeight() ? new short[5 * stride] : null;
        for (int qz = zs.first; qz <= zs.last; qz += 4) {
            if (cancelled.getAsBoolean()) return CANCELLED;
            Arrays.fill(biomes, Short.MIN_VALUE);
            storage.getRawData4Band(xs.first, qz, 4, biomes.length, 1, dataY, completionY, PreviewStorage.FLAG_BIOME, biomes);
            if (heights != null) {
                Arrays.fill(heights, Short.MIN_VALUE);
                storage.getRawData4Band(xs.first - 2, qz - 2, 1, stride, 5, 0, 0, PreviewStorage.FLAG_HEIGHT, heights);
            }
            for (int i = 0; i < biomes.length; i++) {
                short id = biomes[i];
                if (id < 0) continue;
                sampled++;
                if (!criteria.landIds.contains(id) || (criteria.biome >= 0 && id != criteria.biome)) continue;
                int qx = xs.first + 4 * i;
                int level = y, relief = -1;
                if (heights != null) {
                    relief = relief(heights, stride, 4 * i);
                    if (relief < 0) { missingHeight++; continue; }
                    if (criteria.relief > 0 && relief > criteria.relief) continue;
                    level = heights[2 * stride + 4 * i + 2];
                }
                int waterSquared = water == null ? -1 : water.squaredBlocks(qx, qz);
                if (waterSquared > criteria.water * criteria.water) continue;
                int villageSquared = -1;
                if (criteria.village > 0) {
                    villageSquared = Integer.MAX_VALUE;
                    for (var marker : villages) {
                        int dx = marker.center().getX() - qx * 4, dz = marker.center().getZ() - qz * 4;
                        villageSquared = Math.min(villageSquared, dx * dx + dz * dz);
                    }
                    if (villageSquared > criteria.village * criteria.village) continue;
                }
                if (best.size() < limit || betterSite(qx * 4, qz * 4, relief, best.peek(), x, z, criteria.nearest)) {
                    if (best.size() == limit) best.poll();
                    best.add(new Hit(qx * 4, level, qz * 4, id, relief, waterSquared, villageSquared));
                }
            }
        }
        if (cancelled.getAsBoolean()) return CANCELLED;
        var hits = new ArrayList<>(best);
        hits.sort(order);
        return new Result(hits, sampled, total, missingHeight, false, false);
    }

    private static boolean betterSite(int x, int z, int relief, Hit worst, int originX, int originZ, boolean nearest) {
        int comparison = nearest ? 0 : Integer.compare(relief, worst.relief());
        if (comparison == 0) comparison = Integer.compare(
                squaredDistance(x, z, originX, originZ), squaredDistance(worst, originX, originZ));
        if (comparison == 0) comparison = Integer.compare(x, worst.x());
        if (comparison == 0) comparison = Integer.compare(z, worst.z());
        return comparison < 0;
    }

    private static int squaredDistance(Hit hit, int x, int z) {
        return squaredDistance(hit.x, hit.z, x, z);
    }

    private static int squaredDistance(int x, int z, int originX, int originZ) {
        int dx = x - originX, dz = z - originZ;
        return dx * dx + dz * dz;
    }

    private static int relief(short[] heights, int stride, int start) {
        int low = Short.MAX_VALUE, high = Short.MIN_VALUE;
        for (int row = 0; row < 5; row++) {
            for (int col = 0; col < 5; col++) {
                short height = heights[start + row * stride + col];
                if (height == Short.MIN_VALUE) return -1;
                low = Math.min(low, height);
                high = Math.max(high, height);
            }
        }
        return high - low;
    }

    private record Axis(int first, int last) {
        static Axis around(int center, int radius) {
            long min = Math.max(Integer.MIN_VALUE + 8L, (long) center - radius);
            long max = Math.min(Integer.MAX_VALUE - 8L, (long) center + radius);
            return new Axis((int) (Math.floorDiv(min + 7, 16) * 4 + 2),
                    (int) (Math.floorDiv(max - 8, 16) * 4 + 2));
        }
        int count() { return (last - first) / 4 + 1; }
    }

    private static void collectVillages(PreviewStorage storage, Axis xs, Axis zs, Criteria criteria,
                                        List<PreviewSection.PreviewStruct> villages, BooleanSupplier cancelled) {
        // A marker may be stored one section away from its bounding-box centre.
        int size = PreviewSection.SIZE, margin = (criteria.village + 3) / 4 + size;
        for (int sx = Math.floorDiv(xs.first - margin, size) * size; sx <= xs.last + margin; sx += size) {
            for (int sz = Math.floorDiv(zs.first - margin, size) * size; sz <= zs.last + margin; sz += size) {
                if (cancelled.getAsBoolean()) return;
                var section = storage.getSectionIfExists(sx, 0, sz, PreviewStorage.FLAG_STRUCT_START);
                if (!(section instanceof PreviewSectionStructure markers)) continue;
                for (var marker : markers.structures()) {
                    if (!criteria.villageIds.contains(marker.structureId())) continue;
                    var center = marker.center();
                    if (center.getX() >= xs.first * 4L - criteria.village && center.getX() <= xs.last * 4L + criteria.village
                            && center.getZ() >= zs.first * 4L - criteria.village && center.getZ() <= zs.last * 4L + criteria.village)
                        villages.add(marker);
                }
            }
        }
    }
}
