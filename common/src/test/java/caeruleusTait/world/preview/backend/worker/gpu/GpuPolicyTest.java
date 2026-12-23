// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker.gpu;

import caeruleusTait.world.preview.RenderSettings;
import caeruleusTait.world.preview.WorldPreviewConfig;
import caeruleusTait.world.preview.backend.WorkManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The process-wide GPU switch: the setting decides, the system property overrides both ways. */
@ResourceLock("worldpreview.gpuHeightScan")
@ResourceLock("java.lang.System.properties")
class GpuPolicyTest {
    private String previousProperty;
    private boolean previousSetting;

    @BeforeEach
    void saveGlobalState() {
        previousProperty = System.getProperty(GpuPolicy.PROPERTY);
        System.clearProperty(GpuPolicy.PROPERTY);
        previousSetting = GpuPolicy.enabled();
    }

    @AfterEach
    void restore() {
        GpuPolicy.configure(previousSetting);
        if (previousProperty == null) {
            System.clearProperty(GpuPolicy.PROPERTY);
        } else {
            System.setProperty(GpuPolicy.PROPERTY, previousProperty);
        }
    }

    @Test
    void theSettingDecidesWhenNoPropertyIsSet() {
        GpuPolicy.configure(false);
        assertFalse(GpuPolicy.enabled());
        GpuPolicy.configure(true);
        assertTrue(GpuPolicy.enabled());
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
    void thePropertyOverridesTheSettingInBothDirections() {
        GpuPolicy.configure(true);
        System.setProperty(GpuPolicy.PROPERTY, "false");
        assertFalse(GpuPolicy.enabled());
        GpuPolicy.configure(false);
        System.setProperty(GpuPolicy.PROPERTY, "true");
        assertTrue(GpuPolicy.enabled());
    }

    @Test
    void changesAreReadForEveryPass() {
        GpuPolicy.configure(true);
        assertTrue(GpuPolicy.enabled());
        System.setProperty(GpuPolicy.PROPERTY, " false ");
        assertFalse(GpuPolicy.enabled());
        System.setProperty(GpuPolicy.PROPERTY, " TRUE ");
        assertTrue(GpuPolicy.enabled());
        System.clearProperty(GpuPolicy.PROPERTY);
        GpuPolicy.configure(false);
        assertFalse(GpuPolicy.enabled());
        GpuPolicy.configure(true);
        assertTrue(GpuPolicy.enabled());
    }

    @Test
    void aBlankPropertyIsIgnored() {
        GpuPolicy.configure(false);
        System.setProperty(GpuPolicy.PROPERTY, "  ");
        assertFalse(GpuPolicy.enabled());
    }
}
