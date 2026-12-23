package caeruleusTait.world.preview.client.gui.widgets;

import caeruleusTait.world.preview.backend.storage.PreviewStorage;
import caeruleusTait.world.preview.backend.storage.MinimapSnapshot;
import caeruleusTait.world.preview.backend.storage.PreviewSectionFull;
import caeruleusTait.world.preview.backend.storage.PreviewBlock;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PreviewDataVisualizerMinimapBoundsTest {
    @Test
    void storageIdentityAndYRefreshEvenWhenWriteCountersAreEqual() {
        PreviewDataVisualizer visualizer = new PreviewDataVisualizer(null, null, null);
        BoundsStorage first = new BoundsStorage(4), second = new BoundsStorage(100);
        assertEquals(first.writeCounter(), second.writeCounter());
        assertArrayEquals(new int[]{4, 0, 8, 4}, visualizer.refreshMinimapBounds(first, 0, true));
        assertArrayEquals(new int[]{100, 0, 104, 4}, visualizer.refreshMinimapBounds(second, 0, true));
        assertEquals(1, first.calls);
        assertEquals(1, second.calls);
        assertArrayEquals(new int[]{100, 64, 104, 68}, visualizer.refreshMinimapBounds(second, 64, true));
        assertEquals(2, second.calls);
        visualizer.refreshMinimapBounds(second, 64, true);
        assertEquals(2, second.calls, "unchanged keys do not call storage again");
    }

    @Test
    void suppressedRefreshDoesNotConsumeStorageYOrWriteCounterChanges() {
        PreviewDataVisualizer visualizer = new PreviewDataVisualizer(null, null, null);
        BoundsStorage first = new BoundsStorage(4), second = new BoundsStorage(100);
        int[] original = visualizer.refreshMinimapBounds(first, 0, true);
        first.offset = 20;
        first.notifyWrite();
        assertSame(original, visualizer.refreshMinimapBounds(first, 0, false));
        assertEquals(1, first.calls);
        assertArrayEquals(new int[]{20, 0, 24, 4}, visualizer.refreshMinimapBounds(first, 0, true));
        assertEquals(2, first.calls);
        assertArrayEquals(new int[]{20, 0, 24, 4}, visualizer.refreshMinimapBounds(second, 64, false));
        assertEquals(0, second.calls);
        assertArrayEquals(new int[]{100, 64, 104, 68}, visualizer.refreshMinimapBounds(second, 64, true));
        assertEquals(1, second.calls);
    }

    @Test
    void invalidationAndEmptyBoundsKeepTheExistingRefreshContract() {
        PreviewDataVisualizer visualizer = new PreviewDataVisualizer(null, null, null);
        BoundsStorage storage = new BoundsStorage(4);
        storage.empty = true;
        assertNull(visualizer.refreshMinimapBounds(storage, 0, true));
        assertNull(visualizer.refreshMinimapBounds(storage, 0, true));
        assertEquals(1, storage.calls);
        storage.empty = false;
        storage.notifyWrite();
        assertNull(visualizer.refreshMinimapBounds(storage, 0, false));
        assertArrayEquals(new int[]{4, 0, 8, 4}, visualizer.refreshMinimapBounds(storage, 0, true));
        visualizer.invalidateCache();
        assertNull(visualizer.refreshMinimapBounds(storage, 0, false));
        assertArrayEquals(new int[]{4, 0, 8, 4}, visualizer.refreshMinimapBounds(storage, 0, true));
        assertEquals(3, storage.calls);
    }

    private static final class BoundsStorage extends PreviewStorage {
        int offset, calls;
        boolean empty;

        BoundsStorage(int offset) {
            super(-64, 320);
            this.offset = offset;
        }

        @Override
        @SuppressWarnings("unchecked")
        public MinimapSnapshot minimapSnapshot(int y) {
            calls++;
            PreviewStorage fixture = new PreviewStorage(-64, 320);
            if (!empty) {
                PreviewSectionFull section = new PreviewSectionFull(offset / 4, y / 4);
                section.set(offset / 4 - section.quartX(), y / 4 - section.quartZ(), (short) 0);
                try {
                    var field = PreviewStorage.class.getDeclaredField("blocks");
                    field.setAccessible(true);
                    var layers = (Long2ObjectMap<PreviewBlock>[]) field.get(fixture);
                    PreviewBlock block = new PreviewBlock(FLAG_BIOME);
                    int slot = ((section.quartX() >> 6) & 31) * 32 + ((section.quartZ() >> 6) & 31);
                    block.sectionsRaw()[slot] = section;
                    layers[8].put(quartPosToSectionLong(section.quartX(), section.quartZ(), FLAG_BIOME), block);
                } catch (ReflectiveOperationException error) {
                    throw new AssertionError(error);
                }
            }
            return fixture.minimapSnapshot(0);
        }
    }
}
