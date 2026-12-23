// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker.gpu;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/** Production policy/publication seams with fake program IDs; never creates a native context. */
class GlComputeLinkHintPreferenceTest {
    @TempDir
    Path directory;

    private static String key(String source) {
        return ProgramBinaryCache.key(source, "vendor", "renderer", "driver", 7);
    }

    @Test
    void actualRecoveryIsRecordedOnlyAfterPublicationAndFreshPolicyUsesPlain() {
        LinkHintCache cache = new LinkHintCache(directory, () -> 1000L);
        String key = key("surface");
        GlCompute.LinkPolicy policy = new GlCompute.LinkPolicy();
        List<Boolean> attempts = new ArrayList<>();
        GlCompute.LinkedProgram result = policy.link(policy.useBinaryHint(true, cache, key), hint -> {
            attempts.add(hint);
            if (hint) throw new GlCompute.LinkResourceFailure("NVIDIA C9999: out of memory");
            return new GlCompute.LinkedProgram(11, false);
        });
        assertEquals(List.of(true, false), attempts);
        assertTrue(policy.recoveredLastLink());
        assertFalse(cache.prefersPlain(key), "link success alone must not publish persistent evidence");
        AtomicBoolean published = new AtomicBoolean();
        GlCompute.publishRecoveredProgram(result.program(), program -> {
            assertEquals(11, program);
            assertFalse(cache.prefersPlain(key), "persistence must follow publication");
            published.set(true);
        }, cache, key, policy.recoveredLastLink());
        assertTrue(published.get());
        LinkHintCache freshCache = new LinkHintCache(directory, () -> 1001L);
        GlCompute.LinkPolicy freshPolicy = new GlCompute.LinkPolicy();
        assertTrue(freshCache.prefersPlain(key));
        assertFalse(freshPolicy.useBinaryHint(true, freshCache, key));
        attempts.clear();
        result = freshPolicy.link(freshPolicy.useBinaryHint(true, freshCache, key), hint -> {
            attempts.add(hint);
            return new GlCompute.LinkedProgram(13, hint);
        });
        assertEquals(List.of(false), attempts);
        assertFalse(result.binaryRetrievable());
        assertFalse(freshPolicy.recoveredLastLink());
        assertTrue(freshPolicy.useBinaryHint(true), "a disk preference must not downgrade the context");
        assertTrue(freshPolicy.useBinaryHint(true, freshCache, key("other source")));
    }

    @Test
    void hintedSuccessAndSessionDowngradedOtherSourcesNeverCreateEvidence() {
        LinkHintCache cache = new LinkHintCache(directory, () -> 1000L);
        GlCompute.LinkPolicy policy = new GlCompute.LinkPolicy();
        GlCompute.LinkedProgram normal = policy.link(true, hint -> new GlCompute.LinkedProgram(17, hint));
        assertFalse(policy.recoveredLastLink());
        GlCompute.publishRecoveredProgram(normal.program(), ignored -> {}, cache, key("normal"),
                policy.recoveredLastLink());
        assertFalse(cache.prefersPlain(key("normal")));
        policy.link(true, hint -> {
            if (hint) throw new GlCompute.LinkResourceFailure("linker OOM");
            return new GlCompute.LinkedProgram(19, false);
        });
        assertTrue(policy.recoveredLastLink());
        GlCompute.LinkedProgram other = policy.link(true, hint -> {
            assertFalse(hint);
            return new GlCompute.LinkedProgram(23, false);
        });
        assertFalse(policy.recoveredLastLink(), "the previous source's evidence must not leak");
        GlCompute.publishRecoveredProgram(other.program(), ignored -> {}, cache, key("other"),
                policy.recoveredLastLink());
        assertFalse(cache.prefersPlain(key("other")));
    }

    @Test
    void nonRetrievableResultAloneIsNotProofOfActualFallback() {
        GlCompute.LinkPolicy policy = new GlCompute.LinkPolicy();
        policy.link(true, hint -> {
            assertTrue(hint);
            return new GlCompute.LinkedProgram(27, false);
        });
        assertFalse(policy.recoveredLastLink(), "must observe the unhinted fallback, not infer it from a flag");
        assertTrue(policy.useBinaryHint(true));
    }

    @Test
    void failedPublicationCannotSaveEvenAProvenRecovery() {
        LinkHintCache cache = new LinkHintCache(directory, () -> 1000L);
        GlCompute.LinkPolicy policy = new GlCompute.LinkPolicy();
        GlCompute.LinkedProgram result = policy.link(true, hint -> {
            if (hint) throw new GlCompute.LinkResourceFailure("hinted resource failure");
            return new GlCompute.LinkedProgram(29, false);
        });
        for (boolean heap : new boolean[]{false, true}) {
            if (heap) {
                assertThrows(OutOfMemoryError.class, () -> GlCompute.publishRecoveredProgram(result.program(),
                        ignored -> { throw new OutOfMemoryError("publication"); }, cache, key("surface"),
                        policy.recoveredLastLink()));
            } else {
                assertThrows(GlCompute.BusyException.class, () -> GlCompute.publishRecoveredProgram(result.program(),
                        ignored -> { throw new GlCompute.BusyException("publication"); }, cache, key("surface"),
                        policy.recoveredLastLink()));
            }
            assertFalse(cache.prefersPlain(key("surface")));
        }
    }

    @Test
    void failedAttemptsNeverEstablishEvidenceOrTriggerPublication() {
        LinkHintCache cache = new LinkHintCache(directory, () -> 1000L);
        for (boolean fallback : new boolean[]{false, true}) {
            for (RuntimeException failure : List.of(
                    GlCompute.linkFailure("syntax error", false),
                    new GlCompute.LinkResourceFailure("both attempts exhausted"),
                    new IllegalStateException("unrelated GL fault"),
                    new GlCompute.BusyException("canceled"))) {
                GlCompute.LinkPolicy policy = new GlCompute.LinkPolicy();
                AtomicBoolean published = new AtomicBoolean();
                assertSame(failure, assertThrows(RuntimeException.class, () -> {
                    GlCompute.LinkedProgram result = policy.link(true, hint -> {
                        if (hint && fallback) throw new GlCompute.LinkResourceFailure("first OOM");
                        throw failure;
                    });
                    GlCompute.publishRecoveredProgram(result.program(), ignored -> published.set(true), cache,
                            key("surface"), policy.recoveredLastLink());
                }));
                assertFalse(published.get());
                assertFalse(policy.recoveredLastLink());
                assertFalse(cache.prefersPlain(key("surface")));
            }
            GlCompute.LinkPolicy policy = new GlCompute.LinkPolicy();
            assertThrows(OutOfMemoryError.class, () -> policy.link(true, hint -> {
                if (hint && fallback) throw new GlCompute.LinkResourceFailure("first OOM");
                throw new OutOfMemoryError("heap allocation");
            }));
            assertFalse(policy.recoveredLastLink());
        }
    }

    @Test
    void disabledCacheAndOrdinaryPlainSuccessAreNotRecovery() {
        GlCompute.LinkPolicy policy = new GlCompute.LinkPolicy();
        GlCompute.LinkedProgram result = policy.link(policy.useBinaryHint(false, null, null), hint -> {
            assertFalse(hint);
            return new GlCompute.LinkedProgram(31, false);
        });
        assertFalse(policy.recoveredLastLink());
        assertDoesNotThrow(() -> GlCompute.publishRecoveredProgram(result.program(), ignored -> {},
                null, null, policy.recoveredLastLink()));
        assertTrue(policy.useBinaryHint(true));
        assertNull(new ProgramBinaryCache(null).linkHints());
    }

    @Test
    void preferredPlainFailureIsAttemptedOnceAndDoesNotBecomeFreshEvidence() throws Exception {
        String key = key("surface");
        LinkHintCache cache = new LinkHintCache(directory, () -> 1000L);
        cache.rememberRecovery(key);
        byte[] original = Files.readAllBytes(directory.resolve(LinkHintCache.FILE_NAME));
        LinkHintCache fresh = new LinkHintCache(directory, () -> 2000L);
        GlCompute.LinkPolicy policy = new GlCompute.LinkPolicy();
        List<Boolean> attempts = new ArrayList<>();
        GlCompute.LinkResourceFailure pressure = new GlCompute.LinkResourceFailure("plain resource failure");
        assertSame(pressure, assertThrows(GlCompute.LinkResourceFailure.class,
                () -> policy.link(policy.useBinaryHint(true, fresh, key), hint -> {
                    attempts.add(hint);
                    throw pressure;
                })));
        assertEquals(List.of(false), attempts);
        assertFalse(policy.recoveredLastLink());
        assertTrue(policy.useBinaryHint(true), "disk preference must not disable the context");
        assertArrayEquals(original, Files.readAllBytes(directory.resolve(LinkHintCache.FILE_NAME)));
        policy.reset();
        assertFalse(policy.recoveredLastLink());
        assertFalse(policy.useBinaryHint(true, fresh, key), "reset must not erase disk evidence");
    }

    @Test
    void optionalWriteFailuresCannotRevokePublishedProgram() throws Exception {
        Path blocked = directory.resolve("blocked");
        Files.write(blocked, new byte[]{1});
        for (LinkHintCache cache : List.of(new LinkHintCache(blocked),
                new LinkHintCache(directory, () -> { throw new OutOfMemoryError("optional write"); }))) {
            AtomicBoolean published = new AtomicBoolean();
            assertDoesNotThrow(() -> GlCompute.publishRecoveredProgram(37, ignored -> published.set(true),
                    cache, key("surface"), true));
            assertTrue(published.get());
            assertFalse(cache.prefersPlain(key("surface")));
            GlCompute.LinkPolicy policy = new GlCompute.LinkPolicy();
            assertTrue(policy.useBinaryHint(true, cache, key("surface")), "read failure leaves hint usable");
        }
    }
}
