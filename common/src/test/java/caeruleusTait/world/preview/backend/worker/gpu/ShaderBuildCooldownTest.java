// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker.gpu;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class ShaderBuildCooldownTest {
    @Test
    void compilerOomIsRetryableButBadGlslIsNot() {
        for (String log : new String[]{"out of memory", "OUT_OF_MEMORY", "Out-of-memory",
                "compiler heap exhausted", "failed to allocate 4096 bytes", "memory allocation failed"}) {
            assertTrue(ShaderBuildCooldown.isResourceFailure(log), log);
        }
        assertFalse(ShaderBuildCooldown.isResourceFailure("syntax error, unexpected identifier"));
        assertFalse(ShaderBuildCooldown.isResourceFailure("no matching overloaded function found"));
        assertFalse(ShaderBuildCooldown.isResourceFailure(null));
    }

    @Test
    void cooldownDoesNotSlideUnderPollingAndBackoffIsBounded() {
        AtomicLong now = new AtomicLong(123);
        ShaderBuildCooldown gate = new ShaderBuildCooldown(now::get);
        assertTrue(gate.canBuild());
        assertEquals(5000, gate.failed("shader"));
        for (int i = 0; i < 10_000; i++) {
            assertFalse(gate.canBuild()); // Polling isReady/dispatch must not create another native build.
        }
        now.addAndGet(ShaderBuildCooldown.INITIAL_NANOS - 1);
        assertFalse(gate.canBuild());
        now.incrementAndGet();
        assertTrue(gate.canBuild());
        assertEquals(10_000, gate.failed("shader"));
        for (int i = 0; i < 20; i++) {
            now.addAndGet(ShaderBuildCooldown.MAX_NANOS);
            assertTrue(gate.canBuild());
            assertTrue(gate.failed("shader") <= 120_000);
        }
    }

    @Test
    void resourcePressureThrottlesOtherKernelsTooAndSuccessResetsOwnBackoff() {
        AtomicLong now = new AtomicLong();
        ShaderBuildCooldown gate = new ShaderBuildCooldown(now::get);
        gate.failed("large shader");
        assertFalse(gate.canBuild());
        gate.succeeded("unrelated shader");
        assertFalse(gate.canBuild());
        now.addAndGet(ShaderBuildCooldown.MAX_NANOS);
        gate.succeeded("large shader");
        assertEquals(5000, gate.failed("large shader"));
        gate.clear();
        assertTrue(gate.canBuild());
    }

    @Test
    void monotonicClockWrapDoesNotRemoveCooldown() {
        AtomicLong now = new AtomicLong(Long.MAX_VALUE - 100);
        ShaderBuildCooldown gate = new ShaderBuildCooldown(now::get);
        gate.failed("shader");
        assertFalse(gate.canBuild());
        now.addAndGet(ShaderBuildCooldown.INITIAL_NANOS);
        assertTrue(gate.canBuild());
    }
}
