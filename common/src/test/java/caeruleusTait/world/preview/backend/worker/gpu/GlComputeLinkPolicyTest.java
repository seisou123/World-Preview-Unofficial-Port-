// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker.gpu;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/** Bounded link policy only: no native device, worldgen bootstrap, global-state mutation or sleeps. */
class GlComputeLinkPolicyTest {
    @Test
    void hintedSuccessLinksOnceAndPermitsBinaryExport() {
        List<Boolean> hints = new ArrayList<>();
        GlCompute.LinkedProgram expected = new GlCompute.LinkedProgram(17, true);
        GlCompute.LinkedProgram actual = GlCompute.linkWithOptionalBinary(true, hint -> {
            hints.add(hint);
            return expected;
        });
        assertSame(expected, actual, "the policy must not allocate a second native-ownership wrapper");
        assertEquals(17, actual.program());
        assertTrue(actual.binaryRetrievable());
        assertEquals(List.of(true), hints);
    }

    @Test
    void hintedResourceFailureRecoversWithoutBinaryExportOrCooldown() {
        for (RuntimeException pressure : List.of(
                GlCompute.linkFailure("NVIDIA C9999: out of memory", false),
                GlCompute.linkFailure("link failed", true))) {
            assertInstanceOf(GlCompute.LinkResourceFailure.class, pressure);
            assertFalse(pressure instanceof IllegalArgumentException, "resource pressure is not a bad kernel");
            ShaderBuildCooldown cooldown = new ShaderBuildCooldown(() -> 0L);
            List<Boolean> hints = new ArrayList<>();
            GlCompute.LinkedProgram recovered = new GlCompute.LinkedProgram(23, false);
            GlCompute.LinkedProgram actual;
            try {
                actual = GlCompute.linkWithOptionalBinary(true, hint -> {
                    hints.add(hint);
                    assertTrue(cooldown.canBuild(), "the first failure must not start a cooldown");
                    if (hint) {
                        throw pressure;
                    }
                    return recovered;
                });
            } catch (GlCompute.LinkResourceFailure e) {
                cooldown.failed("surface"); // Same boundary as buildProgram's existing retry policy.
                throw e;
            }
            assertSame(recovered, actual);
            assertEquals(23, actual.program());
            assertFalse(actual.binaryRetrievable());
            assertEquals(List.of(true, false), hints);
            assertTrue(cooldown.canBuild(), "successful fallback must leave other kernels runnable");
        }
    }

    @Test
    void unhintedSuccessLinksOnceWithoutBinaryExport() {
        List<Boolean> hints = new ArrayList<>();
        GlCompute.LinkedProgram expected = new GlCompute.LinkedProgram(31, false);
        GlCompute.LinkedProgram actual = GlCompute.linkWithOptionalBinary(false, hint -> {
            hints.add(hint);
            return expected;
        });
        assertSame(expected, actual);
        assertFalse(actual.binaryRetrievable());
        assertEquals(List.of(false), hints);
    }

    @Test
    void unhintedResourceFailureIsNotRetried() {
        List<Boolean> hints = new ArrayList<>();
        GlCompute.LinkResourceFailure pressure = new GlCompute.LinkResourceFailure("linker out of memory");
        assertSame(pressure, assertThrows(GlCompute.LinkResourceFailure.class,
                () -> GlCompute.linkWithOptionalBinary(false, hint -> {
                    hints.add(hint);
                    throw pressure;
                })));
        assertEquals(List.of(false), hints);
    }

    @Test
    void secondResourceFailureEscapesToOuterCooldownExactlyOnce() {
        AtomicLong now = new AtomicLong();
        ShaderBuildCooldown cooldown = new ShaderBuildCooldown(now::get);
        List<Boolean> hints = new ArrayList<>();
        GlCompute.LinkResourceFailure first = new GlCompute.LinkResourceFailure("hinted linker out of memory");
        GlCompute.LinkResourceFailure second = new GlCompute.LinkResourceFailure("plain linker out of memory");
        GlCompute.LinkResourceFailure actual = assertThrows(GlCompute.LinkResourceFailure.class,
                () -> GlCompute.linkWithOptionalBinary(true, hint -> {
                    hints.add(hint);
                    assertTrue(cooldown.canBuild(), "both immediate attempts precede the outer cooldown");
                    throw hint ? first : second;
                }));
        assertSame(second, actual, "the fallback failure belongs to the existing outer retry policy");
        assertEquals(List.of(true, false), hints, "a third immediate attempt is forbidden");
        assertEquals(5000L, cooldown.failed("surface"));
        assertFalse(cooldown.canBuild());
        now.addAndGet(ShaderBuildCooldown.INITIAL_NANOS);
        assertTrue(cooldown.canBuild());
    }

    @Test
    void deterministicBadGlslAndLinkVerdictsNeverRetry() {
        for (String log : List.of("syntax error, unexpected identifier", "no matching overloaded function found")) {
            List<Boolean> hints = new ArrayList<>();
            RuntimeException invalid = GlCompute.linkFailure(log, false);
            assertInstanceOf(IllegalArgumentException.class, invalid);
            assertSame(invalid, assertThrows(IllegalArgumentException.class,
                    () -> GlCompute.linkWithOptionalBinary(true, hint -> {
                        hints.add(hint);
                        throw invalid;
                    })));
            assertTrue(invalid.getMessage().contains(log));
            assertEquals(List.of(true), hints);
        }
    }

    @Test
    void unrelatedGlErrorsBusySignalsAndHeapOomPropagateWithoutRetry() {
        for (RuntimeException failure : List.of(
                new IllegalStateException("compute compiler GL error 0x502"),
                new GlCompute.BusyException("shutting down"),
                new RuntimeException("untyped out of memory text is not a link resource verdict"))) {
            List<Boolean> hints = new ArrayList<>();
            assertSame(failure, assertThrows(RuntimeException.class,
                    () -> GlCompute.linkWithOptionalBinary(true, hint -> {
                        hints.add(hint);
                        throw failure;
                    })));
            assertEquals(List.of(true), hints);
        }
        List<Boolean> hints = new ArrayList<>();
        OutOfMemoryError heap = new OutOfMemoryError("ownership wrapper allocation");
        assertSame(heap, assertThrows(OutOfMemoryError.class,
                () -> GlCompute.linkWithOptionalBinary(true, hint -> {
                    hints.add(hint);
                    throw heap;
                })));
        assertEquals(List.of(true), hints, "heap OOM remains the outer build/publication policy's responsibility");
    }

    @Test
    void fallbackDoesNotSwallowDeterministicOrUnrelatedGlFailures() {
        for (RuntimeException failure : List.of(
                GlCompute.linkFailure("incompatible interface", false),
                new IllegalStateException("compute compiler GL error 0x502"),
                new GlCompute.BusyException("shutting down"))) {
            List<Boolean> hints = new ArrayList<>();
            assertSame(failure, assertThrows(RuntimeException.class,
                    () -> GlCompute.linkWithOptionalBinary(true, hint -> {
                        hints.add(hint);
                        if (hint) {
                            throw new GlCompute.LinkResourceFailure("hinted linker out of memory");
                        }
                        throw failure;
                    })));
            assertEquals(List.of(true, false), hints);
        }
    }

    @Test
    void sessionUsesPlainLinksForLaterSourcesOnlyAfterSuccessfulFallback() {
        GlCompute.LinkPolicy policy = new GlCompute.LinkPolicy();
        List<Boolean> firstSource = new ArrayList<>();
        GlCompute.LinkedProgram first = policy.link(true, hint -> {
            firstSource.add(hint);
            if (hint) {
                throw new GlCompute.LinkResourceFailure("NVIDIA C9999: out of memory");
            }
            return new GlCompute.LinkedProgram(41, false);
        });
        assertEquals(List.of(true, false), firstSource);
        assertFalse(first.binaryRetrievable());
        assertFalse(policy.useBinaryHint(true));

        List<Boolean> secondSource = new ArrayList<>();
        GlCompute.LinkedProgram second = policy.link(true, hint -> {
            secondSource.add(hint);
            return new GlCompute.LinkedProgram(43, hint);
        });
        assertEquals(List.of(false), secondSource, "a different source must not repeat the costly hinted failure");
        assertFalse(second.binaryRetrievable());
        assertEquals(43, second.program());
    }

    @Test
    void plainSuccessOrFailureDoesNotDisableHintCapability() {
        GlCompute.LinkPolicy policy = new GlCompute.LinkPolicy();
        List<Boolean> plain = new ArrayList<>();
        GlCompute.LinkedProgram linked = policy.link(false, hint -> {
            plain.add(hint);
            return new GlCompute.LinkedProgram(47, hint);
        });
        assertFalse(linked.binaryRetrievable());
        assertEquals(List.of(false), plain);
        assertTrue(policy.useBinaryHint(true), "disabled disk caching is not a driver capability failure");

        GlCompute.LinkResourceFailure pressure = new GlCompute.LinkResourceFailure("plain linker out of memory");
        List<Boolean> failed = new ArrayList<>();
        assertSame(pressure, assertThrows(GlCompute.LinkResourceFailure.class,
                () -> policy.link(false, hint -> {
                    failed.add(hint);
                    throw pressure;
                })));
        assertEquals(List.of(false), failed);
        assertTrue(policy.useBinaryHint(true));
    }

    @Test
    void unsuccessfulHintedOrFallbackAttemptsNeverDowngradeSession() {
        for (boolean resourceFirst : new boolean[]{false, true}) {
            for (RuntimeException failure : List.of(
                    GlCompute.linkFailure("syntax error", false),
                    new IllegalStateException("compute compiler GL error 0x502"),
                    new GlCompute.BusyException("shutting down"),
                    new GlCompute.LinkResourceFailure("linker out of memory"))) {
                GlCompute.LinkPolicy policy = new GlCompute.LinkPolicy();
                List<Boolean> hints = new ArrayList<>();
                assertSame(failure, assertThrows(RuntimeException.class,
                        () -> policy.link(true, hint -> {
                            hints.add(hint);
                            if (hint && resourceFirst) {
                                throw new GlCompute.LinkResourceFailure("hinted linker out of memory");
                            }
                            throw failure;
                        })));
                boolean fallback = resourceFirst || failure instanceof GlCompute.LinkResourceFailure;
                assertEquals(fallback ? List.of(true, false) : List.of(true), hints);
                assertTrue(policy.useBinaryHint(true), "a failed build cannot establish that plain linking works");
            }
        }
        for (boolean resourceFirst : new boolean[]{false, true}) {
            GlCompute.LinkPolicy policy = new GlCompute.LinkPolicy();
            OutOfMemoryError heap = new OutOfMemoryError("ownership wrapper allocation");
            assertSame(heap, assertThrows(OutOfMemoryError.class,
                    () -> policy.link(true, hint -> {
                        if (hint && resourceFirst) {
                            throw new GlCompute.LinkResourceFailure("hinted linker out of memory");
                        }
                        throw heap;
                    })));
            assertTrue(policy.useBinaryHint(true));
        }
    }

    @Test
    void resetAndNewContextRestoreHintWithoutChangingOtherSessions() {
        GlCompute.LinkPolicy policy = new GlCompute.LinkPolicy();
        GlCompute.LinkPolicy independentContext = new GlCompute.LinkPolicy();
        policy.link(true, hint -> {
            if (hint) {
                throw new GlCompute.LinkResourceFailure("hinted linker out of memory");
            }
            return new GlCompute.LinkedProgram(53, false);
        });
        assertFalse(policy.useBinaryHint(true));
        assertTrue(independentContext.useBinaryHint(true));
        policy.reset();
        assertTrue(policy.useBinaryHint(true));
        assertFalse(policy.useBinaryHint(false));
        List<Boolean> hints = new ArrayList<>();
        GlCompute.LinkedProgram linked = policy.link(true, hint -> {
            hints.add(hint);
            return new GlCompute.LinkedProgram(59, hint);
        });
        assertEquals(List.of(true), hints);
        assertTrue(linked.binaryRetrievable());
        assertTrue(policy.useBinaryHint(true), "normal hinted success keeps the capability enabled");
    }
}
