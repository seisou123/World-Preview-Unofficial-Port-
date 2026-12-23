package caeruleusTait.world.preview.client.gui.screens.settings;

import caeruleusTait.world.preview.WorldPreviewConfig;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.network.chat.Component;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SettingsDependenciesTest {
    @Test
    void styleControlsReadTheCurrentHeightDraftWithoutDiscardingTheirValues() throws Exception {
        var cfg = WorldPreviewConfig.defaults();
        cfg.sampleHeightmap = false;
        cfg.noiseTerrainOverlay = false;
        cfg.enableContours = true;
        cfg.contourInterval = 17;
        var page = new MapStyleSettingsPage(cfg);
        var interval = attachSlider(page, "contourIntervalWidget");

        page.tick();
        assertFalse(interval.active);
        assertEquals(17, cfg.contourInterval);

        // This toggle now lives on another page of the same settings session.
        cfg.sampleHeightmap = true;
        page.tick();
        assertTrue(interval.active);
        cfg.sampleHeightmap = false;
        cfg.noiseTerrainOverlay = true;
        page.tick();
        assertTrue(interval.active);
        assertEquals(17, cfg.contourInterval);

        cfg.enableContours = false;
        page.tick();
        assertFalse(interval.active);
        assertEquals(17, cfg.contourInterval);
    }

    @Test
    void isolineBandsFollowTheMasterToggle() throws Exception {
        var cfg = WorldPreviewConfig.defaults();
        cfg.noiseIsolines = false;
        cfg.noiseIsolineBands = 7;
        var page = new MapStyleSettingsPage(cfg);
        var bands = attachSlider(page, "isolineBandsWidget");

        page.tick();
        assertFalse(bands.active);
        cfg.noiseIsolines = true;
        page.tick();
        assertTrue(bands.active);
        assertEquals(7, cfg.noiseIsolineBands);
    }

    private static AbstractSliderButton attachSlider(MapStyleSettingsPage page, String name) throws Exception {
        // Test the actual widget state without creating a Minecraft window or a font renderer.
        var slider = new AbstractSliderButton(0, 0, 80, 20, Component.empty(), 0) {
            @Override protected void updateMessage() {}
            @Override protected void applyValue() {}
        };
        var field = MapStyleSettingsPage.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(page, slider);
        return slider;
    }
}
