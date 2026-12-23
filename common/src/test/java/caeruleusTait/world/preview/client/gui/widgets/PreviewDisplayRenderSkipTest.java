package caeruleusTait.world.preview.client.gui.widgets;

import caeruleusTait.world.preview.RenderSettings;
import caeruleusTait.world.preview.client.gui.screens.PreviewContainer;
import com.mojang.blaze3d.platform.Window;
import net.minecraft.SharedConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.input.MouseButtonInfo;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link PreviewRenderThrottle} — the render-skip and
 * initial-queue state machine that fixed the "black screen until drag" bug.
 */
class PreviewDisplayRenderSkipTest {

    private static final BlockPos CENTER = new BlockPos(100, 64, 100);

    // === Tests for textureNeedsUpload flag ===

    @Test
    void needRerender_true_whenTextureNeedsUpload_andStorageNotNull() {
        PreviewRenderThrottle t = new PreviewRenderThrottle();
        assertTrue(t.shouldRerender(false, true, 5, CENTER, true));
    }

    @Test
    void needRerender_false_whenTextureNeedsUpload_butStorageNull() {
        PreviewRenderThrottle t = new PreviewRenderThrottle();
        assertFalse(t.shouldRerender(false, false, 0, CENTER, true));
    }

    @Test
    void needRerender_false_whenTextureNeedsUpload_butDragThrottling() {
        PreviewRenderThrottle t = new PreviewRenderThrottle();
        assertFalse(t.shouldRerender(true, true, 5, CENTER, true));
    }

    // === Tests for writeCounterChanged bypassing adaptive throttle ===

    @Test
    void needRerender_true_whenWriteCounterChanged_evenWithAdaptiveThrottle() {
        // KEY FIX: writeCounter change is detected even when adaptive throttle
        // is active. This was the root cause of the "black screen until drag"
        // bug: the throttle could skip the frame that would have detected the
        // data change.
        PreviewRenderThrottle t = new PreviewRenderThrottle();
        t.markTextureUploaded();
        t.markRendered(CENTER, 5);

        assertTrue(t.shouldRerender(false, true, 6, CENTER, true));
    }

    @Test
    void needRerender_false_whenIdle_andDataUnchanged() {
        PreviewRenderThrottle t = new PreviewRenderThrottle();
        t.markTextureUploaded();
        t.markRendered(CENTER, 5);

        assertFalse(t.shouldRerender(false, true, 5, CENTER, true));
    }

    @Test
    void needRerender_true_whenCenterChanged() {
        PreviewRenderThrottle t = new PreviewRenderThrottle();
        t.markTextureUploaded();
        t.markRendered(CENTER, 5);

        assertTrue(t.shouldRerender(false, true, 5, CENTER.offset(16, 0, 0), true));
    }

    @Test
    void needRerender_true_whenCachedRenderDataNull() {
        PreviewRenderThrottle t = new PreviewRenderThrottle();
        t.markTextureUploaded();
        t.markRendered(CENTER, 5);

        assertTrue(t.shouldRerender(false, true, 5, CENTER, false));
    }

    @Test
    void needRerender_true_whenNoLastRenderedCenter() {
        PreviewRenderThrottle t = new PreviewRenderThrottle();
        t.markTextureUploaded();

        assertTrue(t.shouldRerender(false, true, 5, CENTER, true));
    }

    @Test
    void invisibleStorageWritesDoNotTriggerHeavyWork() {
        PreviewRenderThrottle t = new PreviewRenderThrottle();
        t.markTextureUploaded();
        t.markRendered(CENTER, 5);
        for (long counter = 6; counter < 100; counter++) {
            assertFalse(t.shouldRerender(false, true, counter, CENTER, true, false, false));
        }
        assertTrue(t.initialDataReceived());
    }

    @Test
    void visibleVersionChangesRemainPendingEvenWhenGlobalCounterIsUnchanged() {
        PreviewRenderThrottle t = new PreviewRenderThrottle();
        t.markTextureUploaded();
        t.markRendered(CENTER, 5);
        t.setWriteRenderCoalesceNanos(0);
        assertTrue(t.shouldRerender(false, true, 5, CENTER, true, true, false));
        t.markRendered(CENTER, 5);
        assertTrue(t.shouldRerender(false, true, 5, CENTER, true, true, false));
        assertFalse(t.shouldRerender(false, true, 5, CENTER, true, false, false));
    }

    @Test
    void settingsAndFinalCountRefreshBypassWriteCoalescing() {
        PreviewRenderThrottle t = new PreviewRenderThrottle();
        t.markTextureUploaded();
        t.markRendered(CENTER, 5);
        t.setWriteRenderCoalesceNanos(Long.MAX_VALUE);
        assertTrue(t.shouldRerender(false, true, 5, CENTER, true, false, true));
        assertTrue(t.shouldRerender(false, true, 5, CENTER.offset(16, 0, 0), true, false, false));
        assertTrue(t.shouldRerender(false, true, 5, CENTER, false, false, false));
    }

    @Test
    void deferredVisibleChangeIsNotConsumedByUnrelatedWrites() {
        PreviewRenderThrottle t = new PreviewRenderThrottle();
        t.markTextureUploaded();
        t.markRendered(CENTER, 5);
        t.setWriteRenderCoalesceNanos(0);
        assertTrue(t.shouldRerender(false, true, 5, CENTER, true, true, false));
        t.markRendered(CENTER, 5);
        t.setWriteRenderCoalesceNanos(Long.MAX_VALUE);
        assertFalse(t.shouldRerender(false, true, 6, CENTER, true, true, false));
        assertFalse(t.shouldRerender(false, true, 7, CENTER, true, true, false));
        t.setWriteRenderCoalesceNanos(0);
        assertTrue(t.shouldRerender(false, true, 7, CENTER, true, true, false));
    }

    // === Tests for needsInitialQueue flag ===

    @Test
    void needsInitialQueue_trueByDefault_andClearable() {
        PreviewRenderThrottle t = new PreviewRenderThrottle();
        assertTrue(t.needsInitialQueue());

        t.clearNeedsInitialQueue();
        assertFalse(t.needsInitialQueue());
    }

    @Test
    void invalidateAll_reArmsInitialQueue() {
        PreviewRenderThrottle t = new PreviewRenderThrottle();
        t.clearNeedsInitialQueue();

        t.invalidateAll();

        assertTrue(t.needsInitialQueue());
        assertTrue(t.textureNeedsUpload());
    }

    // === Edge case: drag throttle interaction ===

    @Test
    void needRerender_false_duringDragThrottle_evenIfDataChanged() {
        PreviewRenderThrottle t = new PreviewRenderThrottle();
        t.markTextureUploaded();
        t.markRendered(CENTER, 5);

        assertFalse(t.shouldRerender(true, true, 6, CENTER.offset(16, 0, 0), true));
    }

    // === Adaptive skip counting ===

    @Test
    void adaptiveSkipEveryN_defaultsToOne() {
        PreviewRenderThrottle t = new PreviewRenderThrottle();
        assertEquals(1, t.adaptiveSkipEveryN());
    }

    @Test
    void invalidateAfterResize_keepsQueueState_butForcesTextureUpload() {
        PreviewRenderThrottle t = new PreviewRenderThrottle();
        t.clearNeedsInitialQueue();
        t.markTextureUploaded();
        t.markRendered(CENTER, 5);

        t.invalidateAfterResize();

        assertFalse(t.needsInitialQueue());
        assertTrue(t.textureNeedsUpload());
        // Rendered-content cache is stale after resize
        assertTrue(t.shouldRerender(false, true, 5, CENTER, true));
    }

    // === Write-render coalescing (setWriteRenderCoalesceNanos hook) ===

    @Test
    void writeCoalesce_skipsInsideWindow_withoutConsumingThePendingChange() {
        PreviewRenderThrottle t = new PreviewRenderThrottle();
        t.markTextureUploaded();
        t.markRendered(CENTER, 1);
        // First change passes: lastWriteRenderNanos is still 0, so the very
        // first write-driven render is never delayed (same assumption as the
        // existing writeCounterChanged tests above).
        assertTrue(t.shouldRerender(false, true, 2, CENTER, true));
        t.markRendered(CENTER, 2);

        // Arm an effectively infinite window; uptime-independent.
        t.setWriteRenderCoalesceNanos(Long.MAX_VALUE);
        // A new write (2 -> 3) lands inside the window: heavy render deferred.
        assertFalse(t.shouldRerender(false, true, 3, CENTER, true));
        // Repeated call: still deferred, no state advanced inside the window.
        assertFalse(t.shouldRerender(false, true, 3, CENTER, true));

        // Disabling coalescing must surface the still-pending change. If the
        // two deferred calls above had advanced lastWriteCounter, this call
        // would fall through to the idle branch and return false - so this
        // assertion proves both "never consumed while deferred" and "never
        // dropped".
        t.setWriteRenderCoalesceNanos(0);
        assertTrue(t.shouldRerender(false, true, 3, CENTER, true));
    }

    // === Zoom-render coalescing (setZoomRenderCoalesceNanos hook) ===

    @Test
    void zoomCoalesce_defersRendersInsideWindow() {
        PreviewRenderThrottle t = new PreviewRenderThrottle();
        // textureNeedsUpload defaults to true, and the window must defer the
        // heavy render even when zoom arrives before the first texture upload.
        t.markRendered(CENTER, 5);

        // Arm an effectively infinite window; uptime-independent.
        t.setZoomRenderCoalesceNanos(Long.MAX_VALUE);
        t.invalidateForZoom();
        // Deferred inside the window, even though a re-render would normally
        // be forced (texture flag, changed center, changed write counter, or
        // missing cached render data).
        assertFalse(t.shouldRerender(false, true, 5, CENTER, true));
        assertFalse(t.shouldRerender(false, true, 5, CENTER.offset(16, 0, 0), true));
        assertFalse(t.shouldRerender(false, true, 6, CENTER.offset(16, 0, 0), false));
        // A step landing inside an open window does not extend it (fixed
        // window) and nothing is consumed while deferred.
        t.invalidateForZoom();
        assertFalse(t.shouldRerender(false, true, 6, CENTER.offset(16, 0, 0), false));
    }

    @Test
    void zoomCoalesce_releaseForcesOneHeavyRender_thenReturnsToIdle() {
        PreviewRenderThrottle t = new PreviewRenderThrottle();
        t.markTextureUploaded();
        t.markRendered(CENTER, 5);

        // Zero-length window: the deadline has already passed when
        // shouldRerender runs (nanoTime is monotonic, so the elapsed
        // computation can never go negative here).
        t.setZoomRenderCoalesceNanos(0);
        t.invalidateForZoom();
        // An otherwise idle state is still forced to re-render once, because
        // the zoom window demands a fresh pass of the latest state.
        assertTrue(t.shouldRerender(false, true, 5, CENTER, true));
        // The window is consumed: the next frame falls back to idle skip.
        assertFalse(t.shouldRerender(false, true, 5, CENTER, true));
    }

    @Test
    void zoomCoalesce_fullInvalidationOverridesWindow() {
        PreviewRenderThrottle t = new PreviewRenderThrottle();
        t.markTextureUploaded();
        t.markRendered(CENTER, 5);

        t.setZoomRenderCoalesceNanos(Long.MAX_VALUE);
        t.invalidateForZoom();
        assertFalse(t.shouldRerender(false, true, 5, CENTER, true));

        // A full invalidation (new world config / reused display) must not
        // be deferred by a pending zoom window.
        t.invalidateAll();
        assertTrue(t.shouldRerender(false, true, 5, CENTER, true));
    }

    // Real wheel/slider -> controller -> PreviewDisplay -> throttle chain.
    // No sleeps, Minecraft constructor, window, GLFW polling, GPU or workers.
    @Test
    void wheelBurstKeepsFirstDeadlineAndRendersLatestLevelOnce() throws Exception {
        ZoomFixture f = new ZoomFixture();
        f.host.throttle.setZoomRenderCoalesceNanos(Long.MAX_VALUE);
        f.wheel(1); // 4 -> 8, through the actual post-key-poll wheel handler
        assertEquals(8, f.settings.pixelsPerChunk());
        // Pin the real pending deadline, rather than sleeping through a 33ms window.
        long firstDeadline = System.nanoTime() - 1;
        set(f.host.throttle, "zoomCoalesceUntilNanos", firstDeadline);
        f.wheel(1); // 8 -> 16, must not restart the expired first window
        assertEquals(firstDeadline, field(f.host.throttle, "zoomCoalesceUntilNanos"));
        assertEquals(16, f.settings.pixelsPerChunk());
        assertEquals(2, f.host.queues);
        assertTrue(f.frameDue());
        f.commitFrame();
        assertFalse(f.frameDue(), "one latest-state render returns to idle");
        assertEquals(0, f.container.rebuilds);
    }

    @Test
    void renderOnlyZoomDropsCachedPixelsButPreservesSameWorldThrottleState() throws Exception {
        ZoomFixture f = new ZoomFixture();
        f.host.throttle.shouldRerender(false, true, 7, CENTER, true, false, false);
        f.host.throttle.clearNeedsInitialQueue();
        f.host.throttle.markTextureUploaded();
        f.host.throttle.recordHeavyRender(f.host.throttle.beginHeavyRender(), false);
        set(f.host, "cachedRenderData", List.of());
        set(f.host, "initialFillActive", true);
        set(f.host, "initialFillRequested", true);
        f.host.throttle.setZoomRenderCoalesceNanos(Long.MAX_VALUE);
        f.wheel(1);
        assertNull(field(f.host, "cachedRenderData"));
        assertTrue(f.engine.renderStateChanged());
        assertFalse((boolean) field(f.host, "initialFillActive"));
        assertFalse((boolean) field(f.host, "initialFillRequested"));
        assertTrue(f.host.throttle.initialDataReceived());
        assertFalse(f.host.throttle.needsInitialQueue());
        assertFalse(f.host.throttle.textureNeedsUpload());
        assertEquals(1, f.host.throttle.heavyRunCount());
        assertFalse(f.frameDue());
    }

    @Test
    void sliderPressAndSeveralDragsKeepOneGestureWithoutPanning() throws Exception {
        ZoomFixture f = new ZoomFixture();
        f.host.onClick(button(1), false); // 4 -> 8
        assertEquals(8, f.settings.pixelsPerChunk());
        long firstDeadline = System.nanoTime() - 1;
        set(f.host.throttle, "zoomCoalesceUntilNanos", firstDeadline);
        f.host.onDrag(button(0), -1, 0); // 8 -> 16
        assertEquals(16, f.settings.pixelsPerChunk());
        f.host.onDrag(button(2), 2, 0); // 16 -> 4
        assertEquals(4, f.settings.pixelsPerChunk());
        assertEquals(firstDeadline, field(f.host.throttle, "zoomCoalesceUntilNanos"));
        assertTrue(f.frameDue());
        f.commitFrame();
        assertFalse(f.frameDue());
        assertEquals(3, f.host.queues);
        assertEquals(0.0, f.controller.totalDragX());
        assertEquals(0.0, f.controller.totalDragZ());
        assertEquals(CENTER, f.host.center());
        assertTrue(f.host.mouseReleased(button(2)));
        assertFalse(f.controller.zoomSliderDragged(0), "release ends the gesture");
    }

    @Test
    void sliderSurvivesSynchronousStrideRebuildButOldWorldStateDoesNot() throws Exception {
        ZoomFixture f = new ZoomFixture();
        f.host.throttle.setZoomRenderCoalesceNanos(Long.MAX_VALUE);
        f.host.onClick(button(1), false); // render-only: open a window
        assertTrue((boolean) field(f.host.throttle, "zoomCoalescePending"));
        f.host.throttle.shouldRerender(false, true, 7, CENTER, true, false, false);
        f.host.throttle.clearNeedsInitialQueue();
        f.host.throttle.markTextureUploaded();
        f.host.throttle.markRendered(CENTER, 7);
        f.host.throttle.recordHeavyRender(f.host.throttle.beginHeavyRender(), false);
        f.host.onDrag(button(3), 2, 0); // 8 -> 2: actual container routing branch
        assertEquals(2, f.settings.pixelsPerChunk());
        assertEquals(1, f.container.rebuilds);
        assertFalse((boolean) field(f.host.throttle, "zoomCoalescePending"));
        assertTrue(f.host.throttle.needsInitialQueue());
        assertFalse(f.host.throttle.initialDataReceived());
        assertTrue(f.host.throttle.textureNeedsUpload());
        assertEquals(-1L, field(f.host.throttle, "lastWriteCounter"));
        assertEquals(0, f.host.throttle.heavyRunCount());
        assertTrue(f.frameDue(), "new storage must not inherit an old zoom delay");
        f.host.onDrag(button(4), 1, 0); // 2 -> 1, same physical gesture
        assertEquals(1, f.settings.pixelsPerChunk());
        assertEquals(2, f.container.rebuilds);
        assertEquals(0.0, f.controller.totalDragX());
        assertTrue(f.host.mouseReleased(button(4)));
    }

    @Test
    void fullDisplayInvalidationStillCancelsWindowGestureAndOldWorldSentinels() throws Exception {
        ZoomFixture f = new ZoomFixture();
        f.host.throttle.setZoomRenderCoalesceNanos(Long.MAX_VALUE);
        f.host.onClick(button(1), false);
        f.host.invalidateRenderCache();
        assertFalse((boolean) field(f.host.throttle, "zoomCoalescePending"));
        assertFalse(f.controller.zoomSliderDragged(0));
        assertFalse(f.controller.isClicked());
        assertNull(field(f.host, "cachedRenderData"));
        assertEquals(-1L, field(f.host.throttle, "lastWriteCounter"));
        assertTrue(f.host.throttle.needsInitialQueue());
        assertFalse(f.host.throttle.initialDataReceived());
        assertTrue(f.frameDue());
        // Full invalidation must still clear an interrupted pan as well as a slider.
        set(f.controller, "clicked", true);
        set(f.controller, "totalDragX", 12.0);
        set(f.controller, "totalDragZ", -8.0);
        f.host.invalidateRenderCache();
        assertFalse(f.controller.isClicked());
        assertEquals(0.0, f.controller.totalDragX());
        assertEquals(0.0, f.controller.totalDragZ());
        assertEquals(CENTER, f.host.center());
        // A later world's first zoom must open a fresh window, not restore the old one.
        f.wheel(1);
        assertTrue((boolean) field(f.host.throttle, "zoomCoalescePending"));
        assertFalse(f.frameDue());
    }

    @Test
    void wheelStrideCrossingResetsOldWindowAndReturnsToRenderOnlyZoom() throws Exception {
        ZoomFixture f = new ZoomFixture();
        f.wheel(1); // 4 -> 8
        assertTrue((boolean) field(f.host.throttle, "zoomCoalescePending"));
        f.wheel(-1); // 8 -> 4: same window
        f.wheel(-1); // 4 -> 2: rebuild, no inherited window
        assertEquals(2, f.settings.pixelsPerChunk());
        assertEquals(1, f.container.rebuilds);
        assertFalse((boolean) field(f.host.throttle, "zoomCoalescePending"));
        assertTrue(f.frameDue());
        f.wheel(1); // 2 -> 4: another rebuild
        assertEquals(2, f.container.rebuilds);
        assertFalse((boolean) field(f.host.throttle, "zoomCoalescePending"));
        f.wheel(1); // 4 -> 8: a new same-world window
        assertEquals(8, f.settings.pixelsPerChunk());
        assertTrue((boolean) field(f.host.throttle, "zoomCoalescePending"));
        assertFalse(f.frameDue());
    }



    @Test
    void locatingQueuesOnceAndMarkerOnlySurvivesWithinItsMap() throws Exception {
        ZoomFixture f = new ZoomFixture();
        BlockPos target = new BlockPos(-128, 64, 400);
        f.host.locateTo(target);
        assertEquals(target, f.host.center());
        assertEquals(1, f.host.queues);
        assertEquals(target, field(f.host, "locationMarker"));
        f.host.clearLocationMarker();
        assertNull(field(f.host, "locationMarker"));
    }

    @Test
    void resettingMapCenterClearsTheLocationMarker() throws Exception {
        ZoomFixture f = new ZoomFixture();
        f.host.locateTo(new BlockPos(-128, 64, 400));

        Class<?> previewType = Class.forName("caeruleusTait.world.preview.WorldPreview");
        Field instance = previewType.getDeclaredField("INSTANCE");
        instance.setAccessible(true);
        Object previousInstance = instance.get(null);
        Object preview = allocate(previewType);
        Field workManager = declaredField(preview, "workManager");
        workManager.set(preview, allocate(Class.forName(
                "caeruleusTait.world.preview.backend.WorkManager")));
        instance.set(null, preview);
        try {
            f.host.resetMapCenter();
            assertEquals(0, f.host.center().getX());
            assertEquals(0, f.host.center().getZ());
            assertNull(field(f.host, "locationMarker"));
        } finally {
            instance.set(null, previousInstance);
        }
    }

    @Test
    void wheelDuringPanCommitsTheOffsetExactlyOnceAndReleaseIsNotAClick() throws Exception {
        ZoomFixture f = new ZoomFixture();
        set(f.controller, "clicked", true);
        set(f.controller, "totalDragX", 13.5);
        set(f.controller, "totalDragZ", -24.5);
        BlockPos live = f.host.center();
        f.wheel(1); // The cursor is at the texture center.
        assertEquals(live, f.host.center());
        f.wheel(1);
        assertEquals(live, f.host.center());
        assertTrue(f.host.isDragging());
        assertTrue(f.host.mouseReleased(button(2)));
        assertEquals(live, f.host.center());
        assertEquals(live, f.settings.center());
        assertFalse(f.host.isDragging());
        assertEquals(3, f.host.queues, "two zoom steps and one final pan confirmation");
    }

    @Test
    void wheelDuringPanKeepsOffCenterAnchorAndUsesNewScaleForFurtherMotion() throws Exception {
        ZoomFixture f = new ZoomFixture();
        set(f.controller, "clicked", true);
        set(f.controller, "totalDragX", -120.75);
        set(f.controller, "totalDragZ", 12.25);
        BlockPos live = f.host.center();
        f.wheelAt(60, 35, 1); // 4 -> 8 px/chunk: 4 -> 2 blocks/pixel.
        BlockPos expected = live.offset(20, 0, -30);
        assertEquals(expected, f.host.center());
        f.host.onDrag(button(2), 3, -2);
        expected = expected.offset(-6, 0, 4);
        assertEquals(expected, f.host.center());
        assertTrue(f.host.mouseReleased(button(2)));
        assertEquals(expected, f.settings.center());
        assertFalse(f.host.isClicked());
    }

    @Test
    void missedReleasePreservesLiveCenterWithoutSynthesizingAClick() throws Exception {
        for (boolean zoom : new boolean[]{false, true}) {
            ZoomFixture f = new ZoomFixture();
            set(f.controller, "clicked", true);
            set(f.controller, "totalDragX", -15.25);
            set(f.controller, "totalDragZ", 19.75);
            if (zoom) {
                f.wheel(1);
                f.wheel(1);
                f.host.onDrag(button(2), -7, 11);
            }
            final BlockPos live = f.host.center();
            final int queues = f.host.queues;
            f.controller.endDragIfButtonsReleased(true, false);
            f.controller.endDragIfButtonsReleased(false, true);
            assertTrue(f.controller.isDragging());
            assertEquals(live, f.host.center());
            f.controller.endDragIfButtonsReleased(false, false);
            assertEquals(live, f.settings.center());
            assertEquals(live, f.host.center());
            assertFalse(f.controller.isClicked());
            assertFalse(f.controller.isDragging());
            assertEquals(0.0, f.controller.totalDragX());
            assertEquals(0.0, f.controller.totalDragZ());
            f.controller.endDragIfButtonsReleased(false, false);
            assertEquals(live, f.host.center());
            assertEquals(queues, f.host.queues, "the following render pass owns the requeue");
        }
    }

    @Test
    void missedSliderReleaseAndScreenResetDoNotCommitPanOffsets() throws Exception {
        ZoomFixture f = new ZoomFixture();
        f.host.onClick(button(1), false);
        f.controller.endDragIfButtonsReleased(false, false);
        assertFalse(f.controller.zoomSliderDragged(0));
        assertEquals(CENTER, f.host.center());
        set(f.controller, "clicked", true);
        set(f.controller, "totalDragX", 12.0);
        f.host.invalidateRenderCache();
        f.controller.endDragIfButtonsReleased(false, false);
        assertEquals(CENTER, f.host.center(), "screen teardown discards a gesture, unlike a missed release");
    }

    @Test
    void wheelDuringPanAcrossStrideCommitsBeforeFullInvalidation() throws Exception {
        ZoomFixture f = new ZoomFixture();
        set(f.controller, "clicked", true);
        set(f.controller, "totalDragX", 12.0);
        set(f.controller, "totalDragZ", -8.0);
        BlockPos live = f.host.center();
        f.wheel(-1);
        assertEquals(1, f.container.rebuilds);
        assertEquals(live, f.host.center());
        assertEquals(live, f.settings.center());
        assertFalse(f.host.isDragging());
    }

    @Test
    void wheelAtLadderEndDoesNotInvalidateOrQueue() throws Exception {
        ZoomFixture f = new ZoomFixture();
        f.settings.setPixelsPerChunk(16);
        f.host.applyZoomToVisualizer();
        f.commitFrame();
        f.wheel(1);
        assertEquals(0, f.host.queues);
        assertEquals(0, f.container.rebuilds);
        assertFalse((boolean) field(f.host.throttle, "zoomCoalescePending"));
        assertFalse(f.frameDue());
    }

    private static MouseButtonEvent button(double x) {
        return new MouseButtonEvent(x, 1, new MouseButtonInfo(com.mojang.blaze3d.platform.InputConstants.MOUSE_BUTTON_LEFT, 0));
    }

    private static Object field(Object target, String name) throws Exception {
        return declaredField(target, name).get(target);
    }

    private static void set(Object target, String name, Object value) throws Exception {
        declaredField(target, name).set(target, value);
    }

    private static Field declaredField(Object target, String name) throws Exception {
        for (Class<?> type = target.getClass(); type != null; type = type.getSuperclass()) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                return field;
            } catch (NoSuchFieldException ignored) {
                // The test host deliberately uses the production display's private state.
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static <T> T allocate(Class<T> type) throws Exception {
        Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return type.cast(((sun.misc.Unsafe) field.get(null)).allocateInstance(type));
    }

    private static final class ZoomFixture {
        final ZoomDisplay host;
        final RenderSettings settings = new RenderSettings();
        final MapInteractionController controller;
        final RebuildBoundary container;
        final PreviewRenderEngine engine;

        ZoomFixture() throws Exception {
            SharedConstants.tryDetectVersion();
            Bootstrap.bootStrap();
            host = allocate(ZoomDisplay.class);
            settings.setCenter(CENTER);
            settings.setPixelsPerChunk(4);
            set(host, "renderSettings", settings);
            set(host, "throttle", new PreviewRenderThrottle());
            controller = new MapInteractionController(host);
            set(host, "interaction", controller);
            set(host, "hoverInspector", new HoverInspector(host));
            set(host, "dataVisualizer", new PreviewDataVisualizer(null, null, null));
            // Only invalidateRasterCache is needed: no NativeImage constructor or GPU.
            engine = allocate(PreviewRenderEngine.class);
            set(engine, "rasterVersions", new java.util.IdentityHashMap<>());
            set(engine, "visibleDependencies", new PreviewRenderEngine.DependencyVersions());
            set(engine, "pendingDependencies", new PreviewRenderEngine.DependencyVersions());
            set(host, "engine", engine);
            container = allocate(RebuildBoundary.class);
            container.host = host;
            set(host, "dataProvider", container);
            Minecraft minecraft = allocate(Minecraft.class);
            Window window = allocate(Window.class);
            set(window, "guiScale", 1);
            set(minecraft, "window", window);
            set(minecraft, "gui", allocate(Gui.class));
            set(host, "minecraft", minecraft);
            set(host, "texWidth", 100);
            set(host, "texHeight", 100);
            set(host, "zoomSliderVisible", true);
            set(host, "zoomSliderX0", 0);
            set(host, "zoomSliderY0", 0);
            set(host, "zoomSliderX1", 4);
            set(host, "zoomSliderY1", 2);
            set(host, "zoomTrackX0", 0);
            set(host, "zoomTrackX1", 4);
            host.applyZoomToVisualizer();
            host.throttle.setZoomRenderCoalesceNanos(Long.MAX_VALUE);
        }

        void wheel(double delta) throws Exception {
            wheelAt(50, 50, delta);
        }

        void wheelAt(double x, double y, double delta) throws Exception {
            // Skip only physical modifier-key polling (requires GLFW/window).
            // Everything from the real wheel zoom handler onward is production code.
            Method wheel = MapInteractionController.class.getDeclaredMethod(
                    "scrollZoom", double.class, double.class, double.class);
            wheel.setAccessible(true);
            wheel.invoke(controller, x, y, delta);
        }

        boolean frameDue() {
            return host.throttle.shouldRerender(false, true, 7, host.center(),
                    true, false, false);
        }

        void commitFrame() {
            host.throttle.markTextureUploaded();
            host.throttle.markRendered(host.center(), 7);
        }
    }

    private static final class ZoomDisplay extends PreviewDisplay {
        int queues;
        private ZoomDisplay() { super(null, null, null); }
        @Override void queueGeneration() { queues++; } // sampling boundary only
        @Override boolean minimapHit(double x, double y) { return false; }
    }

    private static final class RebuildBoundary extends PreviewContainer {
        ZoomDisplay host;
        int rebuilds;
        private RebuildBoundary() { super(null, null); }
        @Override public void requestZoomRebuild() {
            rebuilds++;
            // The real container starts its synchronous rebuild with this exact
            // full display invalidation. Stop before worldgen/storage/GPU setup.
            host.invalidateRenderCache();
        }
    }
}
