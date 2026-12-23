package caeruleusTait.world.preview.backend.storage;

import java.util.Arrays;
import java.util.IdentityHashMap;

/** Exact, immutable dependency stamp captured before minimap rasterisation. */
public final class MinimapSnapshot {
    private final Object storage;
    private final Object layer;
    // Every stable section read, including empty sections, participates in race detection.
    private final IdentityHashMap<PreviewSection, Long> readVersions;
    // Only sections with an actual non-negative sample affect visible content.
    private final IdentityHashMap<PreviewSection, Long> visibleVersions;
    private final int[] bounds;
    private final boolean stable;

    // The cache transfers ownership of the fresh map and bounds array; neither is exposed.
    MinimapSnapshot(Object storage, Object layer, IdentityHashMap<PreviewSection, Long> versions,
                    int[] bounds, boolean stable) {
        this(storage, layer, versions, versions, bounds, stable);
    }

    MinimapSnapshot(Object storage, Object layer, IdentityHashMap<PreviewSection, Long> readVersions,
                    IdentityHashMap<PreviewSection, Long> visibleVersions, int[] bounds, boolean stable) {
        this.storage = storage;
        this.layer = layer;
        this.readVersions = readVersions;
        this.visibleVersions = visibleVersions;
        this.bounds = bounds;
        this.stable = stable;
    }

    public int[] bounds() {
        return bounds == null ? null : bounds.clone();
    }

    public boolean stable() {
        return stable;
    }

    /** Exact visible dependencies: stable empty preallocations do not change the image. */
    public boolean sameContent(MinimapSnapshot other) {
        if (other == null || !stable || !other.stable || storage != other.storage || layer != other.layer
                || visibleVersions.size() != other.visibleVersions.size() || !Arrays.equals(bounds, other.bounds)) return false;
        for (var entry : visibleVersions.entrySet()) {
            Long version = other.visibleVersions.get(entry.getKey());
            if (version == null || version.longValue() != entry.getValue().longValue()) return false;
        }
        return true;
    }

    /**
     * Checks versions of captured reads, including empty sections. Does not
     * recheck layer membership: notifyWrite triggers the next membership snapshot.
     */
    public boolean versionsStillCurrent() {
        if (!stable) return false;
        for (var entry : readVersions.entrySet()) {
            if (entry.getKey().writeVersion() != entry.getValue().longValue()) return false;
        }
        return true;
    }
}
