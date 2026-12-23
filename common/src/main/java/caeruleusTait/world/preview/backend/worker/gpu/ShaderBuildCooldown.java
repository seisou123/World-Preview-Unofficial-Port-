// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker.gpu;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** Device-free monotonic retry gate, shared across kernels to avoid compiler-memory retry storms. */
final class ShaderBuildCooldown {
    static final long INITIAL_NANOS = TimeUnit.SECONDS.toNanos(5);
    static final long MAX_NANOS = TimeUnit.MINUTES.toNanos(2);
    private static final int MAX_FAILURES = 32;
    private final LongSupplier clock;
    private final Map<String, Integer> failures = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Integer> eldest) {
            return size() > MAX_FAILURES;
        }
    };
    private long retryAt;
    private boolean cooling;

    ShaderBuildCooldown() {
        this(System::nanoTime);
    }

    ShaderBuildCooldown(LongSupplier clock) {
        this.clock = clock;
    }

    synchronized boolean canBuild() {
        return !cooling || clock.getAsLong() - retryAt >= 0;
    }

    synchronized long failed(String source) {
        int count = Math.min(6, failures.getOrDefault(source, 0) + 1);
        long delay = Math.min(MAX_NANOS, INITIAL_NANOS << (count - 1));
        retryAt = clock.getAsLong() + delay;
        cooling = true;
        try {
            failures.put(source, count);
        } catch (OutOfMemoryError ignored) {
            // The allocation-free global deadline still throttles retries when heap itself is exhausted.
        }
        return TimeUnit.NANOSECONDS.toMillis(delay);
    }

    synchronized void succeeded(String source) {
        failures.remove(source);
    }

    synchronized void clear() {
        failures.clear();
        cooling = false;
    }

    static boolean isResourceFailure(String log) {
        String text = log == null ? "" : log.toLowerCase(Locale.ROOT);
        return text.contains("out of memory") || text.contains("out-of-memory") || text.contains("out_of_memory")
                || text.contains("out of heap") || text.contains("not enough memory")
                || text.contains("insufficient memory") || text.contains("memory allocation")
                || text.contains("failed to allocate") || text.contains("cannot allocate")
                || text.contains("compiler heap");
    }
}
