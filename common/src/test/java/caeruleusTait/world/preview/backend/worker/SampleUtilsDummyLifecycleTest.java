package caeruleusTait.world.preview.backend.worker;

import caeruleusTait.world.preview.backend.WorkManager;
import caeruleusTait.world.preview.backend.storage.PreviewLevel;
import caeruleusTait.world.preview.compat.ModCompatRegistry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.server.level.ServerLevel;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class SampleUtilsDummyLifecycleTest {
    @Test
    void closeRunsSamplerTeardownOnLifecycleThreadAndWaitsForCompletion() throws Exception {
        final DummyServerLifecycle lifecycle = new DummyServerLifecycle();
        final Thread owner = lifecycle.thread();
        final BlockingPreviewLevel previewLevel = new BlockingPreviewLevel();
        final SampleUtils sampleUtils = allocateSampleUtils(lifecycle, previewLevel);
        final AtomicReference<Throwable> closeError = new AtomicReference<>();
        final Thread closer = new Thread(() -> {
            try {
                sampleUtils.close();
            } catch (Throwable error) {
                closeError.set(error);
            }
        }, "sample-utils-close-caller");

        try {
            closer.start();
            assertTrue(previewLevel.entered.await(5, TimeUnit.SECONDS), "close must reach the sampler teardown");
            assertSame(owner, previewLevel.detachThread.get(), "level must be detached on its owning lifecycle thread");
            assertTrue(closer.isAlive(), "caller must wait while closeSampler is still running");
            assertTrue(owner.isAlive());
            previewLevel.release.countDown();
            closer.join(TimeUnit.SECONDS.toMillis(5));
            assertFalse(closer.isAlive());
            assertNull(closeError.get());
            assertEquals(1, previewLevel.detachCount.get());
            assertFalse(owner.isAlive(), "close must stop the lifecycle thread before returning");
        } finally {
            previewLevel.release.countDown();
            closer.join(TimeUnit.SECONDS.toMillis(5));
            lifecycle.close();
        }
    }

    @Test
    void repeatedCloseInvokesSamplerTeardownOnce() throws Exception {
        final DummyServerLifecycle lifecycle = new DummyServerLifecycle();
        final Thread owner = lifecycle.thread();
        final BlockingPreviewLevel previewLevel = new BlockingPreviewLevel();
        previewLevel.release.countDown();
        final SampleUtils sampleUtils = allocateSampleUtils(lifecycle, previewLevel);
        try {
            sampleUtils.close();
            sampleUtils.close();
            assertEquals(1, previewLevel.detachCount.get());
            assertSame(owner, previewLevel.detachThread.get());
            assertFalse(owner.isAlive());
        } finally {
            lifecycle.close();
        }
    }

    @Test
    void secondLevelFailureRollsBackBootstrapAndServerOnLifecycleThread() throws Exception {
        final DummyServerLifecycle lifecycle = new DummyServerLifecycle();
        final Thread owner = lifecycle.thread();
        final List<String> events = Collections.synchronizedList(new ArrayList<>());
        final AtomicReference<Thread> bootstrapCreationThread = new AtomicReference<>();
        final AtomicReference<Thread> secondCreationThread = new AtomicReference<>();
        final AtomicReference<Thread> bootstrapCloseThread = new AtomicReference<>();
        final AtomicReference<Thread> serverTeardownThread = new AtomicReference<>();
        final AtomicBoolean rollbackPreviewGeneration = new AtomicBoolean();
        final ExecutorService ownedExecutor = Executors.newSingleThreadExecutor();
        final AutoCloseable bootstrapLevel;
        try {
            lifecycle.runAsPreviewGeneration(() -> events.add("create-server"));
            bootstrapLevel = lifecycle.callAsPreviewGeneration(() -> {
                bootstrapCreationThread.set(Thread.currentThread());
                events.add("create-bootstrap-level");
                return () -> {
                    bootstrapCloseThread.set(Thread.currentThread());
                    rollbackPreviewGeneration.set(WorkManager.PREVIEW_GENERATION.get());
                    events.add("close-bootstrap-level");
                };
            });

            final IllegalStateException failure = new IllegalStateException("second Level constructor failed");
            try {
                lifecycle.callAsPreviewGeneration(() -> {
                    secondCreationThread.set(Thread.currentThread());
                    throw failure;
                });
                fail("second level creation must fail");
            } catch (IllegalStateException thrown) {
                assertSame(failure, thrown);
            }

            SampleUtils.rollbackFailedDummySetup(
                    lifecycle,
                    null,
                    bootstrapLevel,
                    List.of(ownedExecutor),
                    () -> {
                        serverTeardownThread.set(Thread.currentThread());
                        events.add("teardown-server");
                    },
                    failure
            );

            assertSame(owner, bootstrapCreationThread.get());
            assertSame(owner, secondCreationThread.get(), "second level must be attempted on the same lifecycle thread");
            assertSame(owner, bootstrapCloseThread.get(), "rollback must close the first level on the lifecycle thread");
            assertSame(owner, serverTeardownThread.get(), "server teardown must run on the lifecycle thread");
            assertTrue(rollbackPreviewGeneration.get(), "rollback must keep preview-generation mixin state");
            assertEquals(List.of("create-server", "create-bootstrap-level", "close-bootstrap-level", "teardown-server"), events);
            assertTrue(ownedExecutor.isShutdown());
            assertFalse(owner.isAlive(), "rollback must stop the lifecycle thread before returning");
            assertEquals(0, failure.getSuppressed().length);
        } finally {
            ownedExecutor.shutdownNow();
            lifecycle.close();
        }
    }

    @Test
    void rollbackKeepsOriginalFailureWhenCleanupThrows() throws Exception {
        final DummyServerLifecycle lifecycle = new DummyServerLifecycle();
        final Throwable failure = new IllegalStateException("original setup failure");
        final AutoCloseable secondLevel = () -> {
            throw new IOException("second level close failed");
        };
        final AutoCloseable firstLevel = () -> {
            throw new IOException("first level close failed");
        };
        try {
            SampleUtils.rollbackFailedDummySetup(
                    lifecycle,
                    secondLevel,
                    firstLevel,
                    List.of(),
                    () -> {
                        throw new IllegalArgumentException("server teardown failed");
                    },
                    failure
            );
            assertEquals(3, failure.getSuppressed().length);
            assertEquals("second level close failed", failure.getSuppressed()[0].getMessage());
            assertEquals("first level close failed", failure.getSuppressed()[1].getMessage());
            assertEquals("server teardown failed", failure.getSuppressed()[2].getMessage());
            assertFalse(lifecycle.thread().isAlive());
        } finally {
            lifecycle.close();
        }
    }

    @Test
    void c2meDetectionUsesInstalledModNotCompatibilityEnableState() {
        final ModCompatRegistry registry = ModCompatRegistry.getInstance();
        try {
            registry.clear();
            registry.setInstalledMods(Set.of("world_preview"));
            assertFalse(SampleUtils.requiresDedicatedDummyServerLifecycle());
            registry.setInstalledMods(Set.of("world_preview", "c2me"));
            registry.setDisabledMods(Set.of("c2me"));
            assertTrue(SampleUtils.requiresDedicatedDummyServerLifecycle());
            registry.setInstalledMods(Set.of("world_preview", "c2me-rewrites-chunk-system"));
            registry.setDisabledMods(Set.of("c2me-rewrites-chunk-system"));
            assertTrue(SampleUtils.requiresDedicatedDummyServerLifecycle());
        } finally {
            registry.clear();
        }
    }

    private static SampleUtils allocateSampleUtils(DummyServerLifecycle lifecycle, PreviewLevel previewLevel) throws Exception {
        final Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        final Field singleton = unsafeClass.getDeclaredField("theUnsafe");
        singleton.setAccessible(true);
        final SampleUtils sampleUtils = (SampleUtils) unsafeClass.getMethod("allocateInstance", Class.class)
                .invoke(singleton.get(null), SampleUtils.class);
        setField(sampleUtils, "closed", new AtomicBoolean());
        setField(sampleUtils, "ownedExecutors", new ArrayList<>());
        setField(sampleUtils, "previewLevel", previewLevel);
        setField(sampleUtils, "dummyServerLifecycle", lifecycle);
        return sampleUtils;
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        final Field field = SampleUtils.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static class BlockingPreviewLevel extends PreviewLevel {
        final AtomicReference<Thread> detachThread = new AtomicReference<>();
        final AtomicInteger detachCount = new AtomicInteger();
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        BlockingPreviewLevel() {
            super(stubRegistryAccess(), null);
        }

        @Override
        public void attachLevel(ServerLevel backingLevel) {
            super.attachLevel(backingLevel);
            if (backingLevel != null) {
                return;
            }
            detachThread.set(Thread.currentThread());
            detachCount.incrementAndGet();
            entered.countDown();
            try {
                if (!release.await(5, TimeUnit.SECONDS)) {
                    throw new AssertionError("timed out waiting to release closeSampler");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("interrupted while waiting to release closeSampler", e);
            }
        }
    }

    /**
     * PreviewLevel's 1.20.1/1.21.1 constructor resolves the biome registry up
     * front, so the throwaway test level needs a minimal RegistryAccess.
     */
    private static RegistryAccess stubRegistryAccess() {
        final ClassLoader cl = SampleUtilsDummyLifecycleTest.class.getClassLoader();
        final Object biomeRegistry = Proxy.newProxyInstance(
                cl,
                new Class<?>[]{net.minecraft.core.Registry.class},
                (proxy, method, args) -> null
        );
        return (RegistryAccess) Proxy.newProxyInstance(
                cl,
                new Class<?>[]{RegistryAccess.class},
                (proxy, method, args) -> {
                    if ("registry".equals(method.getName())) {
                        return java.util.Optional.of(biomeRegistry);
                    }
                    if ("registryOrThrow".equals(method.getName())) {
                        return biomeRegistry;
                    }
                    return null;
                }
        );
    }
}
