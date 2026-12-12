package caeruleusTait.world.preview.client.gui.widgets;

import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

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
        // textureNeedsUpload defaults to true (the real zoom path also runs
        // invalidateAll() via invalidateRenderCache first), and the window
        // must defer the heavy render even in that state.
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
}
