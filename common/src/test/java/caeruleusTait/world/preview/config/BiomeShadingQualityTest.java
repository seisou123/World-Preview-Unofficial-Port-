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
        assertEquals(1, cfg.normalized().biomeTerrainShadingQuality);
        cfg.biomeTerrainShadingQuality = 0;
        assertEquals(1, cfg.normalized().biomeTerrainShadingQuality,
                "the removed fourth-cell tier migrates to Low");
    }

    @Test
    void gridFactorTradesDetailForSpeed() {
        WorldPreviewConfig cfg = new WorldPreviewConfig();
        assertEquals(1, cfg.biomeTerrainShadingGridFactor(), "high samples the full field");
        cfg.biomeTerrainShadingQuality = 1;
        assertEquals(2, cfg.biomeTerrainShadingGridFactor(), "low samples every second cell");
        cfg.biomeTerrainShadingQuality = 2;
        assertEquals(1, cfg.biomeTerrainShadingGridFactor(), "high samples the full field");
        cfg.biomeTerrainShadingQuality = 3;
        assertEquals(1, cfg.biomeTerrainShadingGridFactor(), "ultra starts from the full field");
    }

    @Test
    void ultraSupersamplesToTheTextureResolution() {
        WorldPreviewConfig cfg = new WorldPreviewConfig();
        assertEquals(1, cfg.biomeTerrainShadingSupersample(4), "high does not supersample");
        cfg.biomeTerrainShadingQuality = 3;
        assertEquals(1, cfg.biomeTerrainShadingSupersample(1), "at 1 texel/cell ultra is already 1:1");
        assertEquals(4, cfg.biomeTerrainShadingSupersample(4), "ultra shades one sample per texel");
        assertEquals(1, cfg.biomeTerrainShadingGridFactor(), "ultra starts from the full field");
    }

    @Test
    void copyKeepsQualityTier() {
        WorldPreviewConfig cfg = new WorldPreviewConfig();
        cfg.biomeTerrainShading = true;
        cfg.biomeTerrainShadingQuality = 1;
        cfg.biomeTerrainPalette = true;
        WorldPreviewConfig copy = cfg.copy();
        assertEquals(1, copy.biomeTerrainShadingQuality);
        assertEquals(true, copy.biomeTerrainShading);
        assertEquals(true, copy.biomeTerrainPalette);
    }
}
