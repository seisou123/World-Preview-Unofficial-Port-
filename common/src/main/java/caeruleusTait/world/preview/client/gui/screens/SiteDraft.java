package caeruleusTait.world.preview.client.gui.screens;

import java.util.List;

/** Mutable draft state kept separate from committed search criteria. */
final class SiteDraft {
    private final int[] values = new int[3];
    private final boolean[] enabled = new boolean[3];
    private String biomeKey;
    private String filterText = "";
    private int defaultRelief = 4, defaultWater = 32, defaultVillage = 128;
    private int radius;
    private boolean nearest;

    SiteDraft(SiteOptions initial) {
        values[0] = initial.relief() > 0 ? initial.relief() : 4;
        values[1] = initial.water() > 0 ? initial.water() : 32;
        values[2] = initial.village() > 0 ? initial.village() : 128;
        enabled[0] = initial.relief() > 0;
        enabled[1] = initial.water() > 0;
        enabled[2] = initial.village() > 0;
        biomeKey = initial.biomeKey();
        nearest = initial.nearest();
        radius = initial.radius();
    }

    int value(int index) { return values[index]; }
    boolean enabled(int index) { return enabled[index]; }
    void setEnabled(int index, boolean value) { enabled[index] = value; }
    void toggleEnabled(int index) { enabled[index] = !enabled[index]; }
    void setValue(int index, int value) { values[index] = value; enabled[index] = value > 0; }
    void setConditionValue(int index, int value) { values[index] = value; }
    String biomeKey() { return biomeKey; }
    void setBiomeKey(String key) { biomeKey = key == null ? "" : key; }
    String filterText() { return filterText; }
    void setFilterText(String value) { filterText = value == null ? "" : value; }
    int radius() { return radius; }
    void setRadius(int value) { radius = value; }
    boolean nearest() { return nearest; }
    void setNearest(boolean value) { nearest = value; }

    void clearSelection() { biomeKey = ""; }
    void reset(SiteOptions defaults) {
        defaultRelief = defaults.relief() > 0 ? defaults.relief() : defaultRelief;
        defaultWater = defaults.water() > 0 ? defaults.water() : defaultWater;
        defaultVillage = defaults.village() > 0 ? defaults.village() : defaultVillage;
        values[0] = defaultRelief;
        values[1] = defaultWater;
        values[2] = defaultVillage;
        enabled[0] = defaults.relief() > 0;
        enabled[1] = defaults.water() > 0;
        enabled[2] = defaults.village() > 0;
        biomeKey = defaults.biomeKey();
        nearest = defaults.nearest();
        radius = defaults.radius();
    }
    SiteOptions snapshot() {
        return new SiteOptions(enabled[0] ? values[0] : 0, enabled[1] ? values[1] : 0,
                enabled[2] ? values[2] : 0, biomeKey, nearest, radius);
    }

    static int next(List<Integer> choices, int current) {
        if (choices.isEmpty()) return current;
        int index = choices.indexOf(current);
        return choices.get((index + 1 + choices.size()) % choices.size());
    }
}
