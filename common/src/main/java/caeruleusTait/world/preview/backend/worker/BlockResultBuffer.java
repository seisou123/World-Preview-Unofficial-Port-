// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker;

import caeruleusTait.world.preview.backend.storage.PreviewSection;

import java.util.AbstractList;
import java.util.Arrays;
import java.util.Objects;
import java.util.RandomAccess;

/** Append-only sample results; the worker and publisher use primitive accessors. */
public final class BlockResultBuffer extends AbstractList<WorkResult.BlockResult>
        implements RandomAccess, PreviewSection.Samples {
    private long[] positions;
    private short[] values;
    private int size;

    public BlockResultBuffer(int capacity) {
        if (capacity < 0) {
            throw new IllegalArgumentException("capacity must be non-negative");
        }
        positions = new long[capacity];
        values = new short[capacity];
    }

    public void add(int quartX, int quartZ, short value) {
        if (size == positions.length) {
            int capacity = Math.max(16, Math.addExact(size, Math.max(1, size >> 1)));
            long[] nextPositions = Arrays.copyOf(positions, capacity);
            short[] nextValues = Arrays.copyOf(values, capacity);
            positions = nextPositions;
            values = nextValues;
        }
        positions[size] = ((long) quartX << 32) | (quartZ & 0xffff_ffffL);
        values[size] = value;
        size++;
        modCount++;
    }

    @Override
    public boolean add(WorkResult.BlockResult result) {
        Objects.requireNonNull(result, "result");
        add(result.quartX(), result.quartZ(), result.value());
        return true;
    }

    public int quartX(int index) {
        Objects.checkIndex(index, size);
        return (int) (positions[index] >> 32);
    }

    public int quartZ(int index) {
        Objects.checkIndex(index, size);
        return (int) positions[index];
    }

    public short value(int index) {
        Objects.checkIndex(index, size);
        return values[index];
    }

    @Override
    public WorkResult.BlockResult get(int index) {
        return new WorkResult.BlockResult(quartX(index), quartZ(index), value(index));
    }

    @Override
    public int size() {
        return size;
    }
}
