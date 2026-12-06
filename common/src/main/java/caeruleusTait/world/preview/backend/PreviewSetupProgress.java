// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend;

import caeruleusTait.world.preview.WorldPreview;
import org.jetbrains.annotations.Nullable;

import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Progress of the preview setup sequence, for the loading overlay and the log.
 *
 * <p>Building the preview runtime is the slowest part of opening the map: a
 * dummy server has to be created, its datapacks copied and loaded, and only
 * then can the first chunk be sampled.  That used to run synchronously on the
 * render thread, so the window showed a frozen black frame with a static
 * "initializing" line for the whole duration.  The setup now runs on a
 * background executor and this class publishes which stage it is in, so the
 * overlay can render a live label and elapsed time instead.</p>
 *
 * <p>Per-stage durations are accumulated and logged once when the sequence
 * ends, which is what tells a user whether the wait is datapack copying,
 * resource loading or the dummy server itself.</p>
 */
public final class PreviewSetupProgress {

    public enum Stage {
        PREPARING("world_preview.preview.stage.preparing"),
        CACHED("world_preview.preview.stage.cached"),
        DATAPACKS("world_preview.preview.stage.datapacks"),
        RESOURCES("world_preview.preview.stage.resources"),
        RUNTIME("world_preview.preview.stage.runtime"),
        WORLD("world_preview.preview.stage.world"),
        FINISHING("world_preview.preview.stage.finishing");

        private final String translationKey;

        Stage(String translationKey) {
            this.translationKey = translationKey;
        }

        public String translationKey() {
            return translationKey;
        }
    }

    private static final AtomicReference<Stage> STAGE = new AtomicReference<>(null);
    private static final Map<Stage, Long> STAGE_MILLIS = new EnumMap<>(Stage.class);
    private static volatile long startedNanos;
    private static volatile long lastStageNanos;

    private PreviewSetupProgress() {
    }

    /** Starts a setup sequence. */
    public static synchronized void begin() {
        STAGE_MILLIS.clear();
        startedNanos = System.nanoTime();
        lastStageNanos = startedNanos;
        STAGE.set(Stage.PREPARING);
    }

    /** Publishes the current stage and books the time spent in the previous one. */
    public static synchronized void stage(Stage stage) {
        final long now = System.nanoTime();
        final Stage previous = STAGE.get();
        if (previous != null && lastStageNanos != 0L) {
            STAGE_MILLIS.merge(previous, (now - lastStageNanos) / 1_000_000L, Long::sum);
        }
        lastStageNanos = now;
        STAGE.set(stage);
    }

    /** Ends a setup sequence, logging where the time went. */
    public static synchronized void end() {
        final long start = startedNanos;
        final Stage current = STAGE.get();
        final long now = System.nanoTime();
        if (current != null && lastStageNanos != 0L) {
            STAGE_MILLIS.merge(current, (now - lastStageNanos) / 1_000_000L, Long::sum);
        }
        if (start != 0L) {
            try {
                WorldPreview.LOGGER.info("Preview setup finished in {} ms: {}",
                        (now - start) / 1_000_000L, STAGE_MILLIS);
            } catch (RuntimeException ignored) {
                // Logging must never break teardown.
            }
        }
        STAGE.set(null);
        startedNanos = 0L;
        lastStageNanos = 0L;
        STAGE_MILLIS.clear();
    }

    /** Current stage, or {@code null} when no setup is running. */
    public static @Nullable Stage stage() {
        return STAGE.get();
    }

    /** Milliseconds since {@link #begin()}, or 0 when idle. */
    public static long elapsedMillis() {
        final long start = startedNanos;
        return start == 0L ? 0L : (System.nanoTime() - start) / 1_000_000L;
    }
}
