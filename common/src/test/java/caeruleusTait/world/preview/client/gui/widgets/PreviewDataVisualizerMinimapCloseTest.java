package caeruleusTait.world.preview.client.gui.widgets;

import caeruleusTait.world.preview.backend.storage.PreviewStorage;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.renderer.texture.DynamicTexture;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;

import static org.junit.jupiter.api.Assertions.*;

class PreviewDataVisualizerMinimapCloseTest {
    @Test
    void actualCloseDetachesResourcesClosesImageAndInvalidatesCacheEvenWhenTextureCloseThrows() throws Exception {
        PreviewDataVisualizer visualizer = new PreviewDataVisualizer(null, null, null);
        PreviewStorage storage = new PreviewStorage(-64, 320);
        NativeImage image = new NativeImage(8, 8, true);
        // Inject a close failure without constructing a GPU texture.
        set(visualizer, "minimapTexture", allocate(ThrowingTexture.class));
        set(visualizer, "minimapImg", image);
        set(visualizer, "minimapTexW", 8);
        set(visualizer, "minimapTexH", 8);
        set(visualizer, "minimapCacheStorage", storage);
        set(visualizer, "minimapCacheBounds", new int[]{0, 0, 4, 4});
        set(visualizer, "minimapSnapshot", storage.minimapSnapshot(0));
        set(visualizer, "uploadedMinimapSnapshot", storage.minimapSnapshot(0));
        set(visualizer, "minimapChecked", true);
        set(visualizer, "minimapNeedsRegenerate", false);
        set(visualizer, "progressCacheCount", 12);
        try {
            assertThrows(IllegalStateException.class, visualizer::close);
            assertThrows(IllegalStateException.class, () -> image.getPixel(0, 0), "texture failure must not prevent the independent NativeImage close");
            assertNull(get(visualizer, "minimapTexture"));
            assertNull(get(visualizer, "minimapImg"));
            assertEquals(0, get(visualizer, "minimapTexW"));
            assertEquals(0, get(visualizer, "minimapTexH"));
            assertNull(get(visualizer, "minimapCacheStorage"));
            assertNull(get(visualizer, "minimapCacheBounds"));
            assertNull(get(visualizer, "minimapSnapshot"));
            assertNull(get(visualizer, "uploadedMinimapSnapshot"));
            assertEquals(false, get(visualizer, "minimapChecked"));
            assertEquals(true, get(visualizer, "minimapNeedsRegenerate"));
            assertEquals(-1, get(visualizer, "progressCacheCount"));
            assertDoesNotThrow(visualizer::close, "detaching before close makes the second call a no-op");
        } finally {
            image.close();
        }
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field field = PreviewDataVisualizer.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static Object get(Object target, String name) throws Exception {
        Field field = PreviewDataVisualizer.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    /** A real DynamicTexture with an injected failure; skip GPU allocation in its constructor. */
    private static final class ThrowingTexture extends DynamicTexture {
        private ThrowingTexture() { super(() -> "throwing test texture", null); }

        @Override public void close() { throw new IllegalStateException("texture close failed"); }
    }

    private static <T> T allocate(Class<T> type) throws Exception {
        Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return type.cast(((sun.misc.Unsafe) field.get(null)).allocateInstance(type));
    }
}
