// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.storage;

import org.apache.commons.lang3.NotImplementedException;

import java.util.Arrays;
import java.util.List;

public class PreviewSectionHalf extends PreviewSection {

    private final short[] data = new short[HALF_SIZE * HALF_SIZE];

    public PreviewSectionHalf(int quartX, int quartZ) {
        super(quartX, quartZ);
        Arrays.fill(data, Short.MIN_VALUE);
    }

    /**
     * Lock-free read: short array writes are atomic per JLS 17.7 and readers tolerate eventual
     * consistency; render-thread visibility is established via the acquire read of
     * {@link PreviewStorage#writeCounter()}, matching the lock-free contract of
     * {@link PreviewSectionCompressed#get(int, int)} and the lock-free reads of
     * {@link PreviewSectionStructure}.
     */
    @Override
    public short get(int x, int z) {
        return data[(x >> HALF_SHIFT) * HALF_SIZE + (z >> HALF_SHIFT)];
    }

    @Override
    public synchronized void set(int x, int z, short biome) {
        setUnlocked(x, z, biome);
    }

    @Override
    protected void setUnlocked(int x, int z, short biome) {
        data[(x >> HALF_SHIFT) * HALF_SIZE + (z >> HALF_SHIFT)] = biome;
    }

    @Override
    public int size() {
        return HALF_SIZE;
    }

    @Override
    public List<PreviewStruct> structures() {
        throw new NotImplementedException();
    }

    @Override
    public void addStructure(PreviewStruct structureData) {
        throw new NotImplementedException();
    }
}
