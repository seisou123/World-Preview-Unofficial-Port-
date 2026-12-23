package caeruleusTait.world.preview.backend.storage;

import java.util.IdentityHashMap;
import java.util.List;

/** Session-local bounds of actual samples, keyed by section identity and published value version. */
final class MinimapBoundsCache {
    private record Entry(long version, int[] bounds) {}

    private Object layerIdentity;
    private final IdentityHashMap<PreviewSection, Entry> entries = new IdentityHashMap<>();

    /** The caller snapshots membership first; this method must run outside the storage layer lock. */
    synchronized MinimapSnapshot snapshot(Object storage, Object layer, List<PreviewSection> sections) {
        if (layerIdentity != layer) {
            entries.clear();
            layerIdentity = layer;
        }
        int minX = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
        final IdentityHashMap<PreviewSection, Long> readVersions = new IdentityHashMap<>();
        final IdentityHashMap<PreviewSection, Long> visibleVersions = new IdentityHashMap<>();
        boolean stable = true;
        for (PreviewSection section : sections) {
            final long version = section.writeVersion();
            Entry published = entries.get(section);
            int[] sampled;
            if (published != null && published.version == version) {
                sampled = published.bounds;
            } else {
                published = null;
                sampled = null;
                // A completed publication during the scan must not be cached
                // under its newer version. Retry once now; if writers keep
                // moving, leave it uncached for the next cooldown-limited call.
                for (int attempt = 0; attempt < 2; attempt++) {
                    final long before = section.writeVersion();
                    sampled = scan(section);
                    if (section.writeVersion() == before) {
                        published = new Entry(before, sampled);
                        entries.put(section, published);
                        break;
                    }
                    entries.remove(section);
                }
            }
            if (published == null) stable = false;
            else {
                readVersions.put(section, published.version);
                // Empty preallocated sections cannot paint pixels. Keep them
                // above for publication races, but not in sameContent's image key.
                if (sampled != null) visibleVersions.put(section, published.version);
            }
            if (sampled == null) continue;
            minX = Math.min(minX, sampled[0]);
            minZ = Math.min(minZ, sampled[1]);
            maxX = Math.max(maxX, sampled[2]);
            maxZ = Math.max(maxZ, sampled[3]);
        }
        // Every stable read (including empty sections) already has an entry;
        // failed scans evicted theirs. Use the read set to prune absent sections.
        if (entries.size() != readVersions.size()) {
            entries.keySet().removeIf(section -> !readVersions.containsKey(section));
        }
        final int[] bounds = minX == Integer.MAX_VALUE ? null : new int[]{minX, minZ, maxX, maxZ};
        return new MinimapSnapshot(storage, layer, readVersions, visibleVersions, bounds, stable);
    }

    private static int[] scan(PreviewSection section) {
        final int size = PreviewSection.SIZE;
        final int originX = section.quartX() << 2;
        final int originZ = section.quartZ() << 2;
        final int stride = size / section.size();
        // In the last representable block section the exclusive +4 edge can
        // wrap. Local quart order then differs from signed block-edge order.
        if ((long) Math.max(originX, originZ) + ((size - stride) << 2) + 4 > Integer.MAX_VALUE) {
            return scanWrapping(section, originX, originZ, stride);
        }

        final int lastZ = size - stride;
        int minX = size, minZ = size;
        int maxX = -1, maxZ = -1;
        for (int x = 0; x < size; x += stride) {
            int firstZ = 0;
            while (firstZ < size && section.get(x, firstZ) < 0) firstZ += stride;
            if (firstZ >= size) continue;

            if (minX == size) minX = x;
            maxX = x;
            minZ = Math.min(minZ, firstZ);
            maxZ = Math.max(maxZ, firstZ);
            // The first hit establishes X and the row's min Z. Only cells
            // beyond the current max Z can still expand the bounds, so these
            // two searches cannot overlap; an empty row is still read in full.
            for (int z = lastZ; z > maxZ; z -= stride) {
                if (section.get(x, z) >= 0) {
                    maxZ = z;
                    break;
                }
            }
        }
        // A sample extends by 4 blocks, not by the compressed stride * 4.
        return minX == size ? null : new int[]{originX + (minX << 2), originZ + (minZ << 2),
                originX + (maxX << 2) + 4, originZ + (maxZ << 2) + 4};
    }

    private static int[] scanWrapping(PreviewSection section, int originX, int originZ, int stride) {
        int minX = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
        for (int x = 0; x < PreviewSection.SIZE; x += stride) {
            for (int z = 0; z < PreviewSection.SIZE; z += stride) {
                if (section.get(x, z) < 0) continue;
                final int blockX = originX + (x << 2);
                final int blockZ = originZ + (z << 2);
                minX = Math.min(minX, blockX);
                minZ = Math.min(minZ, blockZ);
                maxX = Math.max(maxX, blockX + 4);
                maxZ = Math.max(maxZ, blockZ + 4);
            }
        }
        return minX == Integer.MAX_VALUE ? null : new int[]{minX, minZ, maxX, maxZ};
    }
}
