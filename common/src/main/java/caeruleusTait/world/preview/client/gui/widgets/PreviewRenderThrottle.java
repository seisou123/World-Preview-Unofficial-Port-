package caeruleusTait.world.preview.client.gui.widgets;

import net.minecraft.core.BlockPos;

/**
 * Frame-timing, adaptive-throttling and render-skip state for {@link PreviewDisplay}.
 *
 * <p>This is the extracted state machine behind two historical bugs:
 * <ul>
 *   <li><b>"Black screen until drag"</b> — a resized texture that was never
 *       re-rendered looked black; {@code textureNeedsUpload} forces a full
 *       render cycle until real data has been drawn into the texture.</li>
 *   <li><b>Missed data updates under throttling</b> — the write-counter check
 *       must run on every frame (see {@link #shouldRerender}), otherwise worker
 *       writes that land inside a throttle window are never picked up.</li>
 * </ul>
 */
final class PreviewRenderThrottle {

    private static final double ADAPTIVE_THRESHOLD_MS = 35.0;  // ~28 fps
    private static final double ADAPTIVE_CRITICAL_MS = 60.0;   // ~16 fps
    private static final long DRAG_RENDER_INTERVAL_NANOS = 50_000_000L;
    /** While dragging, re-queue sampling at most every 50ms (same cadence as drag re-render). */
    private static final long DRAG_QUEUE_INTERVAL_NANOS = 50_000_000L;
    /**
     * Minimum spacing between data-driven heavy renders. Worker batches
     * complete many times per second; without coalescing each completion
     * triggered a full re-rasterize + full-texture GPU upload even though a
     * later batch would overwrite it within the same frame period.
     */
    private static final long WRITE_RENDER_COALESCE_NANOS = 33_333_333L; // ~30 fps ceiling
    /**
     * Minimum spacing between heavy renders triggered by zoom steps (wheel
     * ticks / slider drags).  Each step applies its new zoom level
     * immediately, but the full re-rasterize + GPU upload is coalesced to at
     * most one per window, so a burst of steps does not pay N full renders.
     * The window is fixed (first step arms it, later steps do not extend
     * it): the latest state is re-rendered at most one window after the
     * first step, so the visible map is never stale for longer than that.
     */
    private static final long ZOOM_RENDER_COALESCE_NANOS = 33_333_333L; // ~30 fps ceiling

    /** Minimum spacing between heavy-render summary log lines (10s). */
    private static final long HEAVY_LOG_INTERVAL_NANOS = 10_000_000_000L;

    // --- Lightweight frame-time tracking (no boxing, no allocation) ---
    private long lastFrameNanos = 0;
    private double frameTimeEmaMs = 0; // EMA of frame time in milliseconds

    // --- Adaptive render throttling ---
    private int adaptiveSkipCounter = 0;
    private int adaptiveSkipEveryN = 1; // dynamically adjusted

    private long lastDragRenderNanos = 0;
    private long lastDragQueueNanos = 0;

    // --- Render-skip optimization ---
    private BlockPos lastRenderedCenter = null;
    private long lastWriteCounter = -1;
    private long lastWriteRenderNanos = 0;
    /** Test hook: 0 disables write-render coalescing entirely. */
    private long writeRenderCoalesceNanos = WRITE_RENDER_COALESCE_NANOS;

    // --- Zoom re-render coalescing ---
    // Opened by invalidateForZoom(); while the window is open, shouldRerender
    // defers the heavy render and the previous frame stays on screen.  The
    // window closes with exactly one forced heavy render of the latest
    // state, so a zoom step is delayed by at most one window — never dropped.
    private long zoomRenderCoalesceNanos = ZOOM_RENDER_COALESCE_NANOS;
    private long zoomCoalesceUntilNanos = 0;
    private boolean zoomCoalescePending = false;

    // --- Texture upload tracking ---
    // Set whenever a new GPU texture has been created but not yet had biome
    // data rendered into it. The render-skip path must NOT treat such a
    // texture as up-to-date.
    private boolean textureNeedsUpload = true;

    // --- Initial queue tracking ---
    // Guarantees at least one real queueRange() call after setup, even if the
    // computed range matches a stale dedup guard from a previous configuration.
    private boolean needsInitialQueue = true;

    // --- Preload oscillation guard ---
    private boolean initialDataReceived = false;

    /**
     * Updates the frame-time EMA and the adaptive skip rate.
     * Must be called once per rendered frame.
     */
    void onFrameStart() {
        final long frameStartNanos = System.nanoTime();
        if (lastFrameNanos != 0) {
            final double deltaMs = (frameStartNanos - lastFrameNanos) / 1_000_000.0;
            // EMA with alpha=0.1 (smooth over ~10 frames)
            frameTimeEmaMs = frameTimeEmaMs == 0 ? deltaMs : (frameTimeEmaMs * 0.9 + deltaMs * 0.1);
        }
        lastFrameNanos = frameStartNanos;

        if (frameTimeEmaMs > ADAPTIVE_CRITICAL_MS) {
            adaptiveSkipEveryN = 3;
        } else if (frameTimeEmaMs > ADAPTIVE_THRESHOLD_MS) {
            adaptiveSkipEveryN = 2;
        } else {
            adaptiveSkipEveryN = 1;
        }
    }

    /** Current adaptive skip rate: 1 (none), 2 or 3. */
    int adaptiveSkipEveryN() {
        return adaptiveSkipEveryN;
    }

    /**
     * Drag re-render throttle. Returns {@code true} when this frame falls
     * inside the throttle window (skip the heavy path); otherwise records
     * {@code now} and returns {@code false}.
     */
    boolean dragRenderThrottled(long now) {
        if (now - lastDragRenderNanos < DRAG_RENDER_INTERVAL_NANOS) {
            return true;
        }
        lastDragRenderNanos = now;
        return false;
    }

    /** Same cadence as {@link #dragRenderThrottled(long)} for sampling re-queues. */
    boolean dragQueueThrottled(long now) {
        if (now - lastDragQueueNanos < DRAG_QUEUE_INTERVAL_NANOS) {
            return true;
        }
        lastDragQueueNanos = now;
        return false;
    }

    /** Called when a click starts so the first drag frame renders immediately. */
    void touchDragRenderTimer() {
        lastDragRenderNanos = System.nanoTime();
    }

    // --- Heavy-render instrumentation (L1) ---
    // The heavy path (generateRenderData + updateTexture + uploadMainTexture) is
    // the dominant render cost, but nothing recorded how often it ran or how
    // long it took, so every performance question about it was unanswerable.
    // Counters are plain longs and the per-frame work is a nanoTime pair: no
    // boxing, no allocation, so leaving them always-on costs nothing measurable.
    private long heavyCount = 0;
    private long heavyTotalNanos = 0;
    private long heavyMaxNanos = 0;
    private long heavyDragCount = 0;
    private long heavyDragTotalNanos = 0;
    private long heavyLastNanos = 0;
    /** Wall-clock of the last emitted summary, for throttled logging. */
    private long heavyLogLastNanos = 0;

    /**
     * Marks the start of a heavy render pass.  Returns the start timestamp to
     * hand back to {@link #recordHeavyRender}, so the caller does not take a
     * second nanoTime reading.
     */
    long beginHeavyRender() {
        final long now = System.nanoTime();
        heavyLastNanos = now;
        return now;
    }

    /**
     * Records a completed heavy render pass.  {@code dragging} splits the
     * buckets: drag-time renders are the ones users actually feel, and mixing
     * them with idle renders hides which is which.
     *
     * @return true when a throttled log line is due, so the caller can flush it
     */
    boolean recordHeavyRender(long startNanos, boolean dragging) {
        final long elapsed = System.nanoTime() - startNanos;
        heavyCount++;
        heavyTotalNanos += elapsed;
        if (elapsed > heavyMaxNanos) {
            heavyMaxNanos = elapsed;
        }
        if (dragging) {
            heavyDragCount++;
            heavyDragTotalNanos += elapsed;
        }
        heavyLastNanos = 0;
        return heavyLogDue(System.nanoTime());
    }

    /**
     * Throttled-log gate.  Logging on every heavy render would flood the log
     * (renders run up to ~30/s), so a line is due at most every 10s and only
     * while renders are actually happening.
     */
    private boolean heavyLogDue(long now) {
        if (heavyLogLastNanos == 0) {
            heavyLogLastNanos = now;
            return false;
        }
        if (now - heavyLogLastNanos < HEAVY_LOG_INTERVAL_NANOS) {
            return false;
        }
        heavyLogLastNanos = now;
        return true;
    }

    /**
     * One-line heavy-render summary for the log, or {@code null} when nothing
     * has been recorded yet.  Deliberately built only when a log line is
     * actually due, never per frame.
     */
    String heavyRenderSummary() {
        if (heavyCount == 0) {
            return null;
        }
        final double avgMs = heavyTotalNanos / (double) heavyCount / 1_000_000.0;
        final double maxMs = heavyMaxNanos / 1_000_000.0;
        final StringBuilder sb = new StringBuilder(96);
        sb.append("heavy render: ").append(heavyCount).append(" runs, avg ")
                .append(String.format(java.util.Locale.ROOT, "%.2f", avgMs)).append("ms, max ")
                .append(String.format(java.util.Locale.ROOT, "%.2f", maxMs)).append("ms");
        if (heavyDragCount > 0) {
            sb.append(" (drag: ").append(heavyDragCount).append(" runs, avg ")
                    .append(String.format(java.util.Locale.ROOT, "%.2f",
                            heavyDragTotalNanos / (double) heavyDragCount / 1_000_000.0))
                    .append("ms)");
        }
        return sb.toString();
    }

    /** Frames per second derived from the frame-time EMA, for the HUD readout. */
    double frameRate() {
        return frameTimeEmaMs <= 0 ? 0 : 1000.0 / frameTimeEmaMs;
    }

    /** Mean heavy-render cost in milliseconds, or 0 when none recorded. */
    double heavyAverageMs() {
        return heavyCount == 0 ? 0 : heavyTotalNanos / (double) heavyCount / 1_000_000.0;
    }

    /** Slowest heavy render seen since the last {@link #invalidateAll()}, in ms. */
    double heavyMaxMs() {
        return heavyMaxNanos / 1_000_000.0;
    }

    /** Heavy renders recorded since the last {@link #invalidateAll()}. */
    long heavyRunCount() {
        return heavyCount;
    }

    /** True while a heavy pass is in flight (start recorded, end not yet). */
    boolean heavyRenderInFlight() {
        return heavyLastNanos != 0;
    }

    void resetDragTimers() {
        lastDragRenderNanos = 0;
        lastDragQueueNanos = 0;
    }

    /**
     * Decides whether the heavy render path (generate + texture update +
     * upload) must run this frame.
     *
     * @param dragThrottleSkipHeavy true while inside the drag render window
     * @param hasStorage            false when no preview storage is attached yet
     * @param currentWriteCounter   storage write counter (0 when no storage)
     * @param currentCenter         current viewport center block position
     * @param hasCachedRenderData   false when no cached render helper list exists
     */
    boolean shouldRerender(boolean dragThrottleSkipHeavy, boolean hasStorage,
                           long currentWriteCounter, BlockPos currentCenter,
                           boolean hasCachedRenderData) {
        return shouldRerender(dragThrottleSkipHeavy, hasStorage, currentWriteCounter,
                currentCenter, hasCachedRenderData, currentWriteCounter != lastWriteCounter, false);
    }

    /** Visible versions, rather than unrelated storage writes, drive raster work. */
    boolean shouldRerender(boolean dragThrottleSkipHeavy, boolean hasStorage,
                           long currentWriteCounter, BlockPos currentCenter,
                           boolean hasCachedRenderData, boolean visibleDependenciesChanged,
                           boolean renderStateChanged) {
        if (currentWriteCounter > 0) {
            initialDataReceived = true;
        }
        // Visible dependency versions are checked on every frame, including
        // throttled ones. Do not acknowledge them here: a worker can publish
        // while a render is in progress, even before the global counter moves.
        if (zoomCoalescePending) {
            // A zoom step landed recently: keep the current texture for the
            // rest of the window (the caller has already applied the new
            // level), then force exactly one heavy render of the latest state
            // when the window elapses.  Deferred, never dropped — the same
            // contract as the write-counter coalescing below.
            if (System.nanoTime() - zoomCoalesceUntilNanos < 0) {
                return false;
            }
            zoomCoalescePending = false;
            if (dragThrottleSkipHeavy || !hasStorage) {
                // Drag throttle or a torn-down storage wins; the normal paths
                // below re-detect the pending render on a later frame.
                return false;
            }
            return true;
        }

        if (textureNeedsUpload) {
            // A new texture was created (e.g. by resize) but has not yet had
            // biome data rendered into it. Force a full render cycle.
            return hasStorage && !dragThrottleSkipHeavy;
        }
        if (dragThrottleSkipHeavy) {
            // Keep previous GPU texture this frame; overlays still draw.
            return false;
        }
        if (!hasStorage) {
            return false;
        }
        if (renderStateChanged || lastRenderedCenter == null
                || !currentCenter.equals(lastRenderedCenter) || !hasCachedRenderData) {
            return true;
        }
        if (visibleDependenciesChanged) {
            // Visible values changed: bypass adaptive throttling, coalesced
            // in time. Their recorded versions remain stale until the actual
            // pass commits, so deferred writes cannot be consumed here.
            final long now = System.nanoTime();
            if (now - lastWriteRenderNanos >= writeRenderCoalesceNanos) {
                lastWriteRenderNanos = now;
                return true;
            }
            return false;
        }
        if (adaptiveSkipEveryN > 1 && lastRenderedCenter != null && currentCenter.equals(lastRenderedCenter)) {
            // Adaptive throttling active: only re-render on every Nth frame.
            adaptiveSkipCounter++;
            if (adaptiveSkipCounter >= adaptiveSkipEveryN) {
                adaptiveSkipCounter = 0;
                return !hasCachedRenderData;
            }
            return false;
        }
        // Fast machine, or center changed (always re-render on center change).
        return lastRenderedCenter == null
                || !currentCenter.equals(lastRenderedCenter)
                || !hasCachedRenderData;
    }

    /** Records a completed heavy render pass. */
    void markRendered(BlockPos center, long writeCounter) {
        lastRenderedCenter = center;
        lastWriteCounter = writeCounter;
    }

    /** Test hook: override the write-render coalesce window (0 disables it). */
    void setWriteRenderCoalesceNanos(long nanos) {
        this.writeRenderCoalesceNanos = nanos;
    }

    boolean needsInitialQueue() {
        return needsInitialQueue;
    }

    void clearNeedsInitialQueue() {
        needsInitialQueue = false;
    }

    boolean initialDataReceived() {
        return initialDataReceived;
    }

    boolean textureNeedsUpload() {
        return textureNeedsUpload;
    }

    void markTextureUploaded() {
        textureNeedsUpload = false;
    }

    void markTextureNeedsUpload() {
        textureNeedsUpload = true;
    }

    /**
     * Invalidates everything after a resize: the new texture contains no data,
     * but the queued sampling range itself remains valid.
     */
    void invalidateAfterResize() {
        lastRenderedCenter = null;
        textureNeedsUpload = true;
        zoomCoalescePending = false;
    }

    /**
     * Full invalidation for a new world configuration / reused display.
     * Also drops the write-counter sentinel so the first render always
     * detects a change, and re-arms the initial-queue guarantee.
     */
    void invalidateAll() {
        lastRenderedCenter = null;
        lastWriteCounter = -1;
        lastWriteRenderNanos = 0;
        resetDragTimers();
        needsInitialQueue = true;
        textureNeedsUpload = true;
        initialDataReceived = false;
        // A full invalidation (new world config / reused display) overrides
        // any pending zoom window: the forced render must not be deferred.
        zoomCoalescePending = false;
        // Heavy-render stats describe one world configuration; carrying them
        // across a config change would blend two incomparable populations.
        heavyCount = 0;
        heavyTotalNanos = 0;
        heavyMaxNanos = 0;
        heavyDragCount = 0;
        heavyDragTotalNanos = 0;
        heavyLastNanos = 0;
        heavyLogLastNanos = 0;
    }

    /**
     * Partial invalidation used by {@code setSelectedBiomeId}/
     * {@code setHighlightCaves}: only the rendered-content cache goes stale.
     */
    void invalidateRenderedContent() {
        lastRenderedCenter = null;
    }

    /**
     * Opens the zoom coalesce window for a just-applied zoom step: the next
     * heavy render is deferred to the end of a short window instead of
     * running on the very next frame.  The window is fixed — a step landing
     * inside an already-open window does not extend it, so the map is
     * re-rendered at most one window after the first step of a burst.
     */
    void invalidateForZoom() {
        if (zoomCoalescePending) {
            return;
        }
        zoomCoalescePending = true;
        zoomCoalesceUntilNanos = System.nanoTime() + zoomRenderCoalesceNanos;
    }

    /** Test hook: override the zoom coalesce window (0 releases immediately). */
    void setZoomRenderCoalesceNanos(long nanos) {
        this.zoomRenderCoalesceNanos = nanos;
    }
}
