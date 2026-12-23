package caeruleusTait.world.preview.backend.storage;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PreviewSectionConcurrencyTest {

    @Test
    void independentlySynchronizedPublishersCannotLoseSectionVersions() throws Exception {
        PreviewSection section = new PreviewSectionFull(0, 0);
        Object workerPublication = new Object();
        Object analysisPublication = new Object();
        CountDownLatch entered = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        int publications = 100_000;
        try {
            var first = executor.submit(() -> {
                entered.countDown();
                assertTrue(start.await(5, TimeUnit.SECONDS));
                for (int i = 0; i < publications; i++) {
                    synchronized (workerPublication) {
                        section.bumpWriteVersion();
                    }
                }
                return null;
            });
            var second = executor.submit(() -> {
                entered.countDown();
                assertTrue(start.await(5, TimeUnit.SECONDS));
                for (int i = 0; i < publications; i++) {
                    synchronized (analysisPublication) {
                        section.bumpWriteVersion();
                    }
                }
                return null;
            });
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            start.countDown();
            first.get(10, TimeUnit.SECONDS);
            second.get(10, TimeUnit.SECONDS);
            assertEquals(2L * publications, section.writeVersion());
        } finally {
            start.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void concurrentWritersOnDifferentCellsAreVisibleToReaders() throws Exception {
        PreviewSectionFull section = new PreviewSectionFull(0, 0);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(2);
        AtomicReference<Throwable> error = new AtomicReference<>();

        Thread t1 = new Thread(() -> {
            try {
                start.await();
                for (int i = 0; i < 1000; i++) {
                    section.set(0, 0, (short) 11);
                    section.set(1, 0, (short) 12);
                }
            } catch (Throwable t) {
                error.compareAndSet(null, t);
            } finally {
                done.countDown();
            }
        });
        Thread t2 = new Thread(() -> {
            try {
                start.await();
                for (int i = 0; i < 1000; i++) {
                    section.set(0, 1, (short) 21);
                    section.set(1, 1, (short) 22);
                }
            } catch (Throwable t) {
                error.compareAndSet(null, t);
            } finally {
                done.countDown();
            }
        });

        t1.start();
        t2.start();
        start.countDown();
        done.await();

        assertNull(error.get());
        assertEquals(11, section.get(0, 0));
        assertEquals(12, section.get(1, 0));
        assertEquals(21, section.get(0, 1));
        assertEquals(22, section.get(1, 1));
    }
}
