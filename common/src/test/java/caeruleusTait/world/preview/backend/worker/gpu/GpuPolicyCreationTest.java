// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker.gpu;

import caeruleusTait.world.preview.backend.worker.SampleUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.lang.reflect.Field;
import java.util.Properties;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** Deterministic creation-policy races; no worldgen bootstrap or native device is used. */
@ResourceLock("worldpreview.gpuHeightScan")
@ResourceLock("java.lang.System.properties")
class GpuPolicyCreationTest {
    private Properties previousProperties;
    private boolean previousSetting;
    private boolean previousInterrupted;

    @BeforeEach
    void saveGlobalState() {
        previousProperties = System.getProperties();
        previousInterrupted = Thread.interrupted();
        final Properties isolated = new Properties();
        isolated.putAll(previousProperties);
        isolated.remove(GpuPolicy.PROPERTY);
        System.setProperties(isolated);
        previousSetting = GpuPolicy.enabled();
    }

    @AfterEach
    void restoreGlobalState() {
        GpuPolicy.configure(previousSetting);
        System.setProperties(previousProperties);
        Thread.interrupted();
        if (previousInterrupted) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void configFlipBetweenOuterRequestAndFactoryStaysRetryable() {
        GpuPolicy.configure(true);
        assertTrue(GpuPolicy.enabled(), "outer request is allowed");
        GpuPolicy.configure(false);
        final AtomicInteger attempts = new AtomicInteger();
        final GpuHeightScan262.Creation skipped = GpuHeightScan262.tryCreate(() -> {
            attempts.incrementAndGet();
            return null;
        });
        GpuPolicy.configure(true);
        assertTrue(GpuPolicy.enabled(), "policy may be on again before the caller inspects the result");
        assertFalse(skipped.attempted());
        assertNull(skipped.scanner());
        assertEquals(0, attempts.get(), "disabled factory must not create a device");
        assertTrue(GpuHeightScan262.tryCreate(() -> {
            attempts.incrementAndGet();
            return null;
        }).attempted(), "the next enabled request must reach the factory");
        assertEquals(1, attempts.get());
    }

    @Test
    void propertyOverrideBetweenOuterRequestAndFactoryStaysRetryable() {
        GpuPolicy.configure(false);
        System.setProperty(GpuPolicy.PROPERTY, "true");
        assertTrue(GpuPolicy.enabled(), "property true overrides the disabled setting");
        GpuPolicy.configure(true);
        System.setProperty(GpuPolicy.PROPERTY, "false");
        final GpuHeightScan262.Creation skipped = GpuHeightScan262.tryCreate(() -> {
            fail("property false must skip device creation even when the setting is on");
            return null;
        });
        System.setProperty(GpuPolicy.PROPERTY, "true");
        GpuPolicy.configure(false);
        assertFalse(skipped.attempted());
        assertTrue(GpuHeightScan262.tryCreate(() -> null).attempted());
    }

    @Test
    void actualUnsupportedAttemptIsNotReclassifiedByALaterPolicyChange() {
        GpuPolicy.configure(true);
        final GpuHeightScan262.Creation unsupported = GpuHeightScan262.tryCreate(() -> {
            GpuPolicy.configure(false);
            return null;
        });
        assertTrue(unsupported.attempted(), "an actual unsupported result keeps the existing cache contract");
        assertNull(unsupported.scanner());
        GpuPolicy.configure(true);
        assertTrue(unsupported.attempted());
    }

    @Test
    void surfacedCancellationOrBusyRequestCanRetry() {
        GpuPolicy.configure(true);
        final GpuHeightScan262.Creation canceled = GpuHeightScan262.tryCreate(() -> {
            throw new CancellationException("busy or canceled creation");
        });
        assertFalse(canceled.attempted());
        assertNull(canceled.scanner());
        assertTrue(GpuHeightScan262.tryCreate(() -> null).attempted());
    }

    @Test
    void interruptedCreationDoesNotLatchOrClearTheInterrupt() {
        GpuPolicy.configure(true);
        Thread.currentThread().interrupt();
        assertFalse(GpuHeightScan262.tryCreate(() -> {
            fail("already interrupted request must not reach the factory");
            return null;
        }).attempted());
        assertTrue(Thread.interrupted(), "the gate must preserve the interrupt");
        assertFalse(GpuHeightScan262.tryCreate(() -> {
            Thread.currentThread().interrupt();
            return null;
        }).attempted());
        assertTrue(Thread.interrupted(), "an interrupted null result remains retryable");
    }

    @Test
    void sampleUtilsDoesNotLatchAFactorySkipEvenIfThePolicyAlreadyReenabled() throws Exception {
        GpuPolicy.configure(true);
        final SampleUtils utils = emptySampleUtils();
        final AtomicInteger reads = new AtomicInteger();
        final Properties flip = new Properties() {
            @Override
            public String getProperty(String key) {
                if (!GpuPolicy.PROPERTY.equals(key)) {
                    return super.getProperty(key);
                }
                final int read = reads.incrementAndGet();
                if (read == 1) {
                    GpuPolicy.configure(false);
                    return "true";
                }
                if (read == 2) {
                    GpuPolicy.configure(true);
                    return "false";
                }
                return "false";
            }
        };
        flip.putAll(System.getProperties());
        System.setProperties(flip);
        assertNull(utils.gpuHeightScan());
        assertEquals(2, reads.get(), "flip occurs between outer request and factory entry");
        assertFalse(tried(utils), "a skipped factory must not latch even though config is already on again");
        assertNull(utils.gpuHeightScan());
        assertEquals(3, reads.get(), "the next request must still consult policy");
        assertFalse(tried(utils));
    }

    @Test
    void publicFactoryKeepsItsNullContractWhileDisabled() throws Exception {
        GpuPolicy.configure(false);
        assertNull(GpuHeightScan262.create(emptySampleUtils()));
        assertNull(GpuHeightScan262.create((SampleUtils) null));
    }

    private static boolean tried(SampleUtils utils) throws Exception {
        final Field field = SampleUtils.class.getDeclaredField("gpuHeightScanTried");
        field.setAccessible(true);
        return field.getBoolean(utils);
    }

    /** Bypass constructors so a disabled request cannot initialize worldgen or create a device. */
    private static SampleUtils emptySampleUtils() throws Exception {
        final Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        final Field singleton = unsafeClass.getDeclaredField("theUnsafe");
        singleton.setAccessible(true);
        return (SampleUtils) unsafeClass.getMethod("allocateInstance", Class.class)
                .invoke(singleton.get(null), SampleUtils.class);
    }
}
