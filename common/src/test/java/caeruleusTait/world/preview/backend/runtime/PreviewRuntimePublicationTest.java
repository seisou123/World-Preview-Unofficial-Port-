package caeruleusTait.world.preview.backend.runtime;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class PreviewRuntimePublicationTest {
    private final Queue<Runnable> retirement = new ConcurrentLinkedQueue<>();
    private final PreviewRuntimeCache cache = new PreviewRuntimeCache(retirement::add);

    @Test void failedSetupDoesNotEvictOldOwnerAndCandidateDrainsItsBorrower() throws IOException {
        var oldClosed = new AtomicInteger();
        var failedClosed = new AtomicInteger();
        var old = cache.acquire("old", key -> entry(key, oldClosed));
        PreviewRuntimeCache.Entry failed;
        try (var a = cache.beginSetup()) {
            failed = a.borrow("A", key -> entry(key, failedClosed), true);
            assertFalse(cache.isCached("A"));
            assertSame(old, cache.acquireBorrowed("old", key -> unexpectedBuild()));
        } // the sampler/UI tail failed: no acceptance
        drainRetirement();
        assertEquals(0, oldClosed.get());
        assertEquals(0, failedClosed.get(), "abandoning the owner cannot close a live sampler borrow");
        cache.releaseBorrowed(failed);
        assertEquals(0, failedClosed.get(), "last-reference cleanup is not inline");
        drainRetirement();
        assertEquals(1, failedClosed.get());
        assertTrue(cache.isCached("old"));
        cache.invalidate();
        assertEquals(0, oldClosed.get(), "the original entry can still be borrowed after the failure");
        cache.releaseBorrowed(old);
        drainRetirement();
        assertEquals(1, oldClosed.get());
    }

    @Test void bSupersedesAAndOnlyTheAcceptedOwnerCanReplaceOld() throws IOException {
        var oldClosed = new AtomicInteger();
        var aClosed = new AtomicInteger();
        var bClosed = new AtomicInteger();
        var old = cache.acquireBorrowed("old", key -> entry(key, oldClosed));
        try (var a = cache.beginSetup(); var b = cache.beginSetup()) {
            var fromA = a.borrow("A", key -> entry(key, aClosed), true);
            assertTrue(cache.isCached("old"));
            var fromB = b.borrow("B", key -> entry(key, bClosed), true);
            assertTrue(cache.isCached("old"));
            a.close();
            b.accept();
            assertTrue(cache.isCached("B"));
            assertFalse(cache.isCached("A"));
            assertEquals(0, oldClosed.get());
            a.accept(); // a stale, already abandoned transaction cannot overwrite B
            drainRetirement();
            assertEquals(0, oldClosed.get());
            assertEquals(0, aClosed.get());
            cache.releaseBorrowed(old);
            cache.releaseBorrowed(fromA);
            cache.releaseBorrowed(fromB);
            drainRetirement();
            assertEquals(1, oldClosed.get());
            assertEquals(1, aClosed.get());
            assertEquals(0, bClosed.get());
            assertTrue(cache.isCached("B"));
        }
        cache.invalidate();
        assertEquals(1, bClosed.get());
    }

    @Test void acceptanceKeepsTheFirstOwnerForConcurrentEqualFingerprints() throws IOException {
        var firstClosed = new AtomicInteger();
        var secondClosed = new AtomicInteger();
        try (var a = cache.beginSetup(); var b = cache.beginSetup()) {
            var first = a.borrow("same", key -> entry(key, firstClosed), true);
            var second = b.borrow("same", key -> entry(key, secondClosed), true);
            a.accept();
            b.accept();
            assertSame(first, cache.acquire("same", key -> unexpectedBuild()));
            drainRetirement();
            assertEquals(0, secondClosed.get());
            for (var borrower : List.of(first, second)) cache.releaseBorrowed(borrower);
            drainRetirement();
            assertEquals(0, firstClosed.get());
            assertEquals(1, secondClosed.get());
        }
        cache.invalidate();
        assertEquals(1, firstClosed.get());
    }

    @Test void hitAndDisabledCacheNeverPublishAReplacement() throws IOException {
        var oldClosed = new AtomicInteger();
        var newerClosed = new AtomicInteger();
        var privateClosed = new AtomicInteger();
        var old = cache.acquire("old", key -> entry(key, oldClosed));
        try (var hit = cache.beginSetup(); var disabled = cache.beginSetup()) {
            var fromHit = hit.borrow("old", key -> unexpectedBuild(), true);
            assertSame(old, fromHit);
            var privateEntry = disabled.borrow("private", key -> entry(key, privateClosed), false);
            cache.acquire("newer", key -> entry(key, newerClosed)); // standalone API still publishes immediately
            hit.accept();
            disabled.accept();
            assertTrue(cache.isCached("newer"));
            assertFalse(cache.isCached("private"));
            drainRetirement();
            assertEquals(0, oldClosed.get());
            assertEquals(0, privateClosed.get());
            cache.releaseBorrowed(fromHit);
            cache.releaseBorrowed(privateEntry);
            drainRetirement();
            assertEquals(1, oldClosed.get());
            assertEquals(1, privateClosed.get());
        }
        cache.invalidate();
        assertEquals(1, newerClosed.get());
    }

    @Test void aBuildingMissDoesNotHoldUpAcceptanceAndCloseAbandonsIt() throws Exception {
        var oldClosed = new AtomicInteger();
        var aClosed = new AtomicInteger();
        var bClosed = new AtomicInteger();
        cache.acquire("old", key -> entry(key, oldClosed));
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try (var a = cache.beginSetup(); var b = cache.beginSetup()) {
            var running = pool.submit(() -> a.borrow("A", key -> {
                entered.countDown();
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) throw new IOException("fixture timed out");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException(e);
                }
                return entry(key, aClosed);
            }, true));
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                pool.submit(() -> {
                    var borrower = b.borrow("B", key -> entry(key, bClosed), true);
                    a.close();
                    b.accept();
                    cache.releaseBorrowed(borrower);
                    return null;
                }).get(3, TimeUnit.SECONDS);
                assertTrue(cache.isCached("B"));
                assertEquals(0, oldClosed.get());
            } finally { release.countDown(); }
            assertInstanceOf(java.util.concurrent.CancellationException.class,
                    assertThrows(ExecutionException.class, () -> running.get(5, TimeUnit.SECONDS)).getCause());
        } finally {
            pool.shutdownNow();
        }
        drainRetirement();
        assertEquals(1, oldClosed.get());
        assertEquals(1, aClosed.get());
        assertTrue(cache.isCached("B"));
        cache.invalidate();
        assertEquals(1, bClosed.get());
    }

    @Test void legacyBuildDoesNotHoldTheAcceptanceLockAndItsFailureLeavesWinnerCached() throws Exception {
        var oldClosed = new AtomicInteger();
        var winnerClosed = new AtomicInteger();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        cache.acquire("old", key -> entry(key, oldClosed));
        var pool = Executors.newFixedThreadPool(2);
        try (var winner = cache.beginSetup()) {
            var borrower = winner.borrow("winner", key -> entry(key, winnerClosed), true);
            var standalone = pool.submit(() -> cache.acquireBorrowed("analysis", key -> {
                entered.countDown();
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) throw new IOException("fixture timed out");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException(e);
                }
                throw new IOException("analysis build failed");
            }));
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                pool.submit(winner::accept).get(3, TimeUnit.SECONDS);
                assertTrue(cache.isCached("winner"));
                assertEquals(0, oldClosed.get());
            } finally { release.countDown(); }
            assertEquals("analysis build failed", assertThrows(ExecutionException.class,
                    () -> standalone.get(5, TimeUnit.SECONDS)).getCause().getMessage());
            assertTrue(cache.isCached("winner"));
            cache.releaseBorrowed(borrower);
        } finally {
            pool.shutdownNow();
        }
        drainRetirement();
        assertEquals(1, oldClosed.get());
        assertEquals(0, winnerClosed.get());
        cache.invalidate();
        assertEquals(1, winnerClosed.get());
    }

    private void drainRetirement() {
        for (Runnable cleanup; (cleanup = retirement.poll()) != null; ) cleanup.run();
    }

    private static PreviewRuntimeCache.Entry entry(String key, AtomicInteger closed) {
        return new PreviewRuntimeCache.Entry(key, closed::incrementAndGet);
    }

    private static PreviewRuntimeCache.Entry unexpectedBuild() {
        throw new AssertionError("cached runtime must not rebuild");
    }
}
