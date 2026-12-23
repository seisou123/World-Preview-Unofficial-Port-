package caeruleusTait.world.preview.client.gui.screens;

import java.util.List;

/** Committed choices; biome keys survive a rebuild of the preview's numeric ID table. */
record SiteOptions(int relief, int water, int village, String biomeKey, boolean nearest, int radius) {
    static final List<Integer> RELIEF = List.of(0, 1, 2, 4, 8, 16);
    static final List<Integer> WATER = List.of(0, 32, 64, 128, 256);
    static final List<Integer> VILLAGE = List.of(0, 128, 256, 512, 1024);

    record Biome(String key, String name) {}

    static SiteOptions defaults(boolean sampleHeightmap, int radius) {
        return new SiteOptions(sampleHeightmap ? 4 : 0, 0, 0, "", !sampleHeightmap, radius);
    }

    SiteOptions withRadius(int value) {
        return new SiteOptions(relief, water, village, biomeKey, nearest, value);
    }
}
