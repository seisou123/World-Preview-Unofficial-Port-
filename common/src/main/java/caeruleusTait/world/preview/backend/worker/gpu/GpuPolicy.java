// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker.gpu;

/**
 * Process-wide switch for the GPU compute paths.
 *
 * <p>The "GPU acceleration" setting and the {@code -Dworldpreview.gpuHeightScan}
 * override meet here. Every GPU pass checks {@link #enabled()} when it starts, so
 * switching the setting off takes effect with the next unit of work; switching it
 * back on is picked up when the next GPU pass is requested. With the switch off
 * the CPU paths run unchanged and produce the same results.</p>
 */
public final class GpuPolicy {

    /** System property override; when it is set it wins over the setting, in both directions. */
    public static final String PROPERTY = "worldpreview.gpuHeightScan";

    private static volatile boolean allowed = true;

    private GpuPolicy() {
    }

    /** Pushed from the live config whenever a preview environment is built. */
    public static void configure(boolean gpuAcceleration) {
        allowed = gpuAcceleration;
    }

    /** Whether the GPU paths may run right now. */
    public static boolean enabled() {
        final String override = System.getProperty(PROPERTY);
        if (override != null && !override.isBlank()) {
            return Boolean.parseBoolean(override.trim());
        }
        return allowed;
    }
}
