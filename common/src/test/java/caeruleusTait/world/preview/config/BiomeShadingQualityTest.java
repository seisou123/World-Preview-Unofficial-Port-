package caeruleusTait.world.preview.config;

import caeruleusTait.world.preview.WorldPreviewConfig;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The biome-view shading quality tier: clamping, copy and grid mapping. */
class BiomeShadingQualityTest {

    @Test
    void qualityTierIsClampedOnNormalization() {
        WorldPreviewConfig cfg = new WorldPreviewConfig();
        cfg.biomeTerrainShadingQuality = 7;
        assertEquals(3, cfg.normalized().biomeTerrainShadingQuality);
        cfg.biomeTerrainShadingQuality = -3;
        assertEquals(0, cfg.normalized().biomeTerrainShadingQuality);
    }

    @Test
    void gridFactorTradesDetailForSpeed() {
        WorldPreviewConfig cfg = new WorldPreviewConfig();
        assertEquals(1, cfg.biomeTerrainShadingGridFactor(), "high samples the full field");
        cfg.biomeTerrainShadingQuality = 1;
        assertEquals(2, cfg.biomeTerrainShadingGridFactor(), "medium samples every second cell");
        cfg.biomeTerrainShadingQuality = 0;
        assertEquals(4, cfg.biomeTerrainShadingGridFactor(), "low samples every fourth cell");
    }

    @Test
    void ultraSupersamplesInsteadOfCoarsening() {
        WorldPreviewConfig cfg = new WorldPreviewConfig();
        assertEquals(1, cfg.biomeTerrainShadingSupersample(), "high does not supersample");
        cfg.biomeTerrainShadingQuality = 3;
        assertEquals(2, cfg.biomeTerrainShadingSupersample(), "ultra doubles each axis");
        assertEquals(1, cfg.biomeTerrainShadingGridFactor(), "ultra starts from the full field");
    }

    @Test
    void copyKeepsQualityTier() {
        WorldPreviewConfig cfg = new WorldPreviewConfig();
        cfg.biomeTerrainShading = true;
        cfg.biomeTerrainShadingQuality = 1;
        WorldPreviewConfig copy = cfg.copy();
        assertEquals(1, copy.biomeTerrainShadingQuality);
        assertEquals(true, copy.biomeTerrainShading);
    }
}
