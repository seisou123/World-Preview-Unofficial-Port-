package caeruleusTait.world.preview.client.gui.widgets;

import caeruleusTait.world.preview.backend.storage.PreviewStorage;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.renderer.texture.TextureResources;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;

import static org.junit.jupiter.api.Assertions.*;

class PreviewDataVisualizerMinimapCloseTest {
    @Test
    void actualCloseDetachesResourcesClosesImageAndInvalidatesCacheEvenWhenTextureCloseThrows() throws Exception {
        PreviewDataVisualizer visualizer = new PreviewDataVisualizer(null, null, null);
        PreviewStorage storage = new PreviewStorage(-64, 320);
        NativeImage image = new NativeImage(8, 8, true);
        // Like the engine lifecycle test, no GPU view is installed: the real
        // TextureResources.close throws without needing a graphics device.
        set(visualizer, "minimapTexture", allocate(TextureResources.class));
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
            assertThrows(NullPointerException.class, visualizer::close);
            assertTrue(image.isClosed(), "texture failure must not prevent the independent NativeImage close");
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

    private static <T> T allocate(Class<T> type) throws Exception {
        Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return type.cast(((sun.misc.Unsafe) field.get(null)).allocateInstance(type));
    }
}
