// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker.gpu;

import caeruleusTait.world.preview.RenderSettings;
import caeruleusTait.world.preview.WorldPreviewConfig;
import caeruleusTait.world.preview.backend.WorkManager;
import caeruleusTait.world.preview.backend.worker.SampleUtils;
import net.minecraft.SharedConstants;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.lang.reflect.Field;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The "GPU acceleration" setting gates every GPU pass without poisoning other tests. */
@ResourceLock("worldpreview.gpuHeightScan")
@ResourceLock("java.lang.System.properties")
class GpuPolicyTest {
    private static HolderLookup.Provider lookup;
    private static NoiseGeneratorSettings settings;
    private String previousProperty;
    private boolean previousSetting;

    @BeforeEach
    void saveGlobalState() {
        previousProperty = System.getProperty(GpuPolicy.PROPERTY);
        System.clearProperty(GpuPolicy.PROPERTY);
        previousSetting = GpuPolicy.enabled();
    }

    @BeforeAll
    static void bootstrap() {
        try {
            SharedConstants.tryDetectVersion();
            Bootstrap.bootStrap();
            lookup = VanillaRegistries.createWorldLookup();
            settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                    .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
        } catch (Throwable t) {
            Assumptions.abort("Worldgen bootstrap unavailable in this headless test env: " + t);
        }
    }

    @AfterEach
    void restoreGlobalState() {
        GpuPolicy.configure(previousSetting);
        if (previousProperty == null) {
            System.clearProperty(GpuPolicy.PROPERTY);
        } else {
            System.setProperty(GpuPolicy.PROPERTY, previousProperty);
        }
    }

    @Test
    void workManagerAppliesTheLiveGpuSettingWithoutRebuilding() {
        WorldPreviewConfig config = WorldPreviewConfig.defaults();
        WorkManager manager = new WorkManager(new RenderSettings(), config);
        config.gpuAcceleration = false;
        manager.applyGpuPolicy();
        assertFalse(GpuPolicy.enabled(), "a retained WorkManager must apply a changed off setting");
        config.gpuAcceleration = true;
        manager.applyGpuPolicy();
        assertTrue(GpuPolicy.enabled(), "a retained WorkManager must apply a changed on setting");
    }

    @Test
    void propertyOverridesSettingInBothDirections() {
        GpuPolicy.configure(false);
        assertFalse(GpuPolicy.enabled(), "setting off must disable the GPU paths");
        System.setProperty(GpuPolicy.PROPERTY, "true");
        assertTrue(GpuPolicy.enabled(), "property true must win over the setting");

        GpuPolicy.configure(true);
        System.setProperty(GpuPolicy.PROPERTY, "false");
        assertFalse(GpuPolicy.enabled(), "property false must win over the setting");

        System.setProperty(GpuPolicy.PROPERTY, " ");
        assertTrue(GpuPolicy.enabled(), "a blank property falls back to the setting");
    }

    @Test
    void disabledSettingReturnsNullScannerWithoutLatching() throws Exception {
        GpuPolicy.configure(false);
        final SampleUtils utils = worldState(42L);
        assertNull(utils.gpuHeightScan(), "no scanner while the switch is off");
        assertNull(utils.gpuHeightScan(), "a disabled request must not latch");

        GpuPolicy.configure(true);
        final GpuHeightScan26 scanner = utils.gpuHeightScan();
        Assumptions.assumeTrue(scanner != null, "Vulkan unavailable or graph unsupported");
        try (scanner) {
            assertNotNull(scanner.tryTopSolidHeights(0, 0, 8, 4, -64, 255),
                    "switching the setting on must be picked up by the next unit of work");
        }
    }

    @Test
    void everyGpuPassKeepsTheCpuPathWhileTheSwitchIsOff() throws Exception {
        final SampleUtils utils = worldState(42L);
        GpuPolicy.configure(true);
        final GpuHeightScan26 scanner = utils.gpuHeightScan();
        Assumptions.assumeTrue(scanner != null, "Vulkan unavailable or graph unsupported");
        try (scanner) {
            assertNotNull(scanner.tryTopSolidHeights(0, 0, 8, 4, -64, 255));

            GpuPolicy.configure(false);
            assertNull(scanner.tryTopSolidHeights(0, 0, 8, 4, -64, 255));
            assertNull(scanner.tryTopSolidHeightGrid(0, 0, 3, 5, 4, -64, 255, () -> false));
            assertNull(scanner.trySurfaceEstimateGrid(0, 0, 4, 4, 4, () -> false));

            GpuPolicy.configure(true);
            assertNotNull(scanner.tryTopSolidHeights(0, 0, 8, 4, -64, 255),
                    "switching the setting back on must resume the GPU passes");
        }
    }

    @Test
    void systemPropertyEnablesTheScannerWhileTheSettingIsOff() throws Exception {
        GpuPolicy.configure(false);
        System.setProperty(GpuPolicy.PROPERTY, "true");
        final SampleUtils utils = worldState(42L);
        final GpuHeightScan26 scanner = utils.gpuHeightScan();
        Assumptions.assumeTrue(scanner != null, "Vulkan unavailable or graph unsupported");
        try (scanner) {
            assertNotNull(scanner.tryTopSolidHeights(0, 0, 8, 4, -64, 255));
        }
    }

    @Test
    void systemPropertyDisablesTheScannerWhileTheSettingIsOn() throws Exception {
        GpuPolicy.configure(true);
        System.setProperty(GpuPolicy.PROPERTY, "false");
        final SampleUtils utils = worldState(42L);
        assertNull(utils.gpuHeightScan());
    }

    /** Lightweight SampleUtils with only the world-state fields the scanner reads. */
    private static SampleUtils worldState(long seed) throws Exception {
        final Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        final Field singleton = unsafeClass.getDeclaredField("theUnsafe");
        singleton.setAccessible(true);
        final Object unsafe = singleton.get(null);
        final SampleUtils utils = (SampleUtils) unsafeClass.getMethod("allocateInstance", Class.class)
                .invoke(unsafe, SampleUtils.class);
        final Field settingsField = SampleUtils.class.getDeclaredField("noiseGeneratorSettings");
        settingsField.setAccessible(true);
        settingsField.set(utils, settings);
        final Field stateField = SampleUtils.class.getDeclaredField("randomState");
        stateField.setAccessible(true);
        stateField.set(utils, RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), seed, settings));
        return utils;
    }
}
