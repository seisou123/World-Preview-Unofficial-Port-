package caeruleusTait.world.preview.backend.analysis;

import net.minecraft.core.BlockPos;

import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/** Immutable X-major/Z-minor viewport lattice; legacy batch points are allocated only on demand. */
public final class SeedSearchGrid {
    private final int minX;
    private final int minZ;
    private final int y;
    private final int step;
    private final int xCount;
    private final int zCount;
    private final int size;
    private volatile BlockPos[] legacyPoints;

    SeedSearchGrid(SeedSearchRequest request) {
        minX = request.viewMinX();
        minZ = request.viewMinZ();
        y = request.yLevel();
        step = request.sampleStep();
        if (request.criteria().stream().allMatch(criterion -> criterion instanceof SearchCriterion.Structure)) {
            size = xCount = zCount = 0;
            return;
        }
        long nx = ((long) request.viewMaxX() - minX) / step + 1;
        long nz = ((long) request.viewMaxZ() - minZ) / step + 1;
        size = checkedSize(nx, nz);
        xCount = (int) nx;
        zCount = (int) nz;
    }

    static int checkedSize(long xCount, long zCount) {
        // The existing whole-grid batch API and match counters are int-indexed.
        // This is a representation bound, not a viewport sampling budget.
        if (xCount < 1 || zCount < 1 || xCount > Integer.MAX_VALUE / zCount) {
            throw new IllegalArgumentException("sample grid exceeds the int-indexed batch format");
        }
        return (int) (xCount * zCount);
    }

    public int size() { return size; }
    public int xCount() { return xCount; }
    public int zCount() { return zCount; }
    public int y() { return y; }

    public int xAt(int index) {
        checkIndex(index);
        return (int) (minX + (long) (index / zCount) * step);
    }

    public int zAt(int index) {
        checkIndex(index);
        return (int) (minZ + (long) (index % zCount) * step);
    }

    private void checkIndex(int index) {
        if (index < 0 || index >= size) throw new IndexOutOfBoundsException(index);
    }

    /** Compatibility bridge: one complete immutable-position array shared by all candidate workers. */
    public BlockPos[] materialize(BooleanSupplier cancelled) {
        checkCancelled(cancelled);
        BlockPos[] result = legacyPoints;
        if (result != null) return result;
        synchronized (this) {
            checkCancelled(cancelled);
            result = legacyPoints;
            if (result == null) {
                result = new BlockPos[size];
                for (int i = 0; i < size; i++) {
                    checkCancelled(cancelled);
                    result[i] = new BlockPos(xAt(i), y, zAt(i));
                }
                checkCancelled(cancelled);
                legacyPoints = result;
            }
            return result;
        }
    }

    private static void checkCancelled(BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) {
            throw new CancellationException("seed search grid cancelled");
        }
    }
}
