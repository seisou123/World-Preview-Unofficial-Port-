package caeruleusTait.world.preview.client.gui.screens.settings;

import caeruleusTait.world.preview.RenderSettings;
import caeruleusTait.world.preview.WorldPreviewConfig;
import caeruleusTait.world.preview.client.gui.screens.PreviewContainer;
import caeruleusTait.world.preview.client.gui.widgets.PreviewDisplay;
import caeruleusTait.world.preview.testing.MinecraftBootstrapExtension;
import net.minecraft.client.gui.components.CycleButton;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Real vanilla cycle-button callbacks, without Minecraft, files or worker pools. */
@ExtendWith(MinecraftBootstrapExtension.class)
class ResolutionSettingsTransactionTest {
    @Test
    void cyclingAcrossStridesThenCancelNeverTouchesTheLivePreview() throws Exception {
        var live = RenderSettings.defaults();
        var draft = live.copy();
        var page = new ResolutionSettingsPage(WorldPreviewConfig.defaults(), draft);
        CycleButton<Integer> button = page.createPixelButton(0, 0, 180);
        var preview = preview(live);

        // From 4: 2 -> 1 -> 16 -> 8 -> 4 -> 2. Exercise the actual callback,
        // not setValue(), which vanilla deliberately does not notify from.
        for (int expected : new int[]{2, 1, 16, 8, 4, 2}) {
            button.mouseScrolled(0, 0, -1);
            assertEquals(expected, button.getValue());
            assertEquals(expected, draft.pixelsPerChunk());
            assertEquals(4, live.pixelsPerChunk());
            assertTrue(preview.calls.isEmpty());
        }
        // Cancel discards the draft and only resumes the retained live state.
        SettingsScreen.resumePreview(preview, false, false);
        assertEquals(List.of("close:4:false"), preview.calls);
        assertEquals(4, live.pixelsPerChunk());
        assertEquals(0, preview.display.zoomApplications);
    }

    @Test
    void doneAppliesOnlyTheFinalStrideBeforeOneCloseNotification() throws Exception {
        var live = RenderSettings.defaults();
        var draft = live.copy();
        var page = new ResolutionSettingsPage(WorldPreviewConfig.defaults(), draft);
        var button = page.createPixelButton(0, 0, 180);
        var preview = preview(live);
        button.mouseScrolled(0, 0, -1); // 2
        button.mouseScrolled(0, 0, -1); // 1
        assertEquals(4, live.pixelsPerChunk());
        assertTrue(preview.calls.isEmpty());

        // Same ordering as Done: apply validated candidates, then resume.
        boolean zoomChanged = live.pixelsPerChunk() != draft.pixelsPerChunk();
        live.apply(draft);
        SettingsScreen.resumePreview(preview, zoomChanged, true);
        assertEquals(List.of("zoom:1", "close:1:true"), preview.calls,
                "one final notification owns the structural rebuild decision");
        assertEquals(1, preview.display.zoomApplications);
    }

    @Test
    void doneWithRenderOnlyZoomStillAppliesTheLiveScaleExactlyOnce() throws Exception {
        var live = RenderSettings.defaults();
        var draft = live.copy();
        var button = new ResolutionSettingsPage(WorldPreviewConfig.defaults(), draft)
                .createPixelButton(0, 0, 180);
        var preview = preview(live);
        button.mouseScrolled(0, 0, 1); // 4 -> 8, same sampling stride
        assertEquals(live.quartStride(), draft.quartStride());
        assertTrue(preview.calls.isEmpty());
        live.apply(draft);
        SettingsScreen.resumePreview(preview, true, false);
        assertEquals(List.of("zoom:8", "close:8:false"), preview.calls);
    }

    @Test
    void returningToTheOriginalValueDoesNotApplyAnUnchangedZoomOnDone() throws Exception {
        var live = RenderSettings.defaults();
        var draft = live.copy();
        var button = new ResolutionSettingsPage(WorldPreviewConfig.defaults(), draft)
                .createPixelButton(0, 0, 180);
        var preview = preview(live);
        for (int i = 0; i < 5; i++) button.mouseScrolled(0, 0, -1);
        boolean zoomChanged = live.pixelsPerChunk() != draft.pixelsPerChunk();
        assertFalse(zoomChanged);
        live.apply(draft);
        SettingsScreen.resumePreview(preview, zoomChanged, false);
        assertEquals(List.of("close:4:false"), preview.calls);
        assertEquals(0, preview.display.zoomApplications);
    }

    private static TestPreview preview(RenderSettings live) throws Exception {
        TestPreview preview = allocate(TestPreview.class);
        preview.live = live;
        preview.calls = new ArrayList<>();
        preview.display = allocate(TestDisplay.class);
        preview.display.preview = preview;
        return preview;
    }

    private static <T> T allocate(Class<T> type) throws Exception {
        Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return type.cast(((sun.misc.Unsafe) field.get(null)).allocateInstance(type));
    }

    private static final class TestPreview extends PreviewContainer {
        RenderSettings live;
        List<String> calls;
        TestDisplay display;

        private TestPreview() { super(null, null); }
        @Override public PreviewDisplay previewDisplay() { return display; }
        @Override public synchronized void onSettingsClosed(boolean colorsChanged) {
            calls.add("close:" + live.pixelsPerChunk() + ":" + colorsChanged);
        }
        @Override public synchronized void start() { fail("Draft edits must not start worldgen"); }
        @Override public synchronized void markStructuralRebuildApplied() {
            fail("Draft edits must not acknowledge a structural rebuild");
        }
    }

    private static final class TestDisplay extends PreviewDisplay {
        TestPreview preview;
        int zoomApplications;

        private TestDisplay() { super(null, null, null); }
        @Override public void applyIncrementalZoom() {
            zoomApplications++;
            preview.calls.add("zoom:" + preview.live.pixelsPerChunk());
        }
    }
}
