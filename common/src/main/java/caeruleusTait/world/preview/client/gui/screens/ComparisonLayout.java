package caeruleusTait.world.preview.client.gui.screens;

/** GUI pixels shared by the comparison table and the editable candidate list. */
record ComparisonLayout(int left, int width, int footer, int rowTop, int rowStep, int rows) {
    static ComparisonLayout of(int screenWidth, int screenHeight, boolean editing) {
        int width = Math.max(1, Math.min(680, screenWidth - 16));
        int left = (screenWidth - width) / 2;
        int footer = screenHeight - 24;
        int top = editing ? 66 : 55;
        int step = editing ? 22 : Math.min(24, Math.max(12, (footer - top) / ComparisonSeedSelection.MAX_SEEDS));
        int rows = editing ? Math.max(1, (footer - top) / step) : ComparisonSeedSelection.MAX_SEEDS;
        return new ComparisonLayout(left, width, footer, top, step, rows);
    }

    int rowY(int slot) { return rowTop + slot * rowStep; }
    int buttonX(int slot, int count) { return left + (width + 3) * slot / count; }
    int buttonWidth(int slot, int count) { return buttonX(slot + 1, count) - buttonX(slot, count) - 3; }

    // Allocate more space for seed text and the dominant biome on wide screens.
    int columnX(int column) {
        return left + switch (column) {
            case 0 -> 0;
            case 1 -> width * 32 / 100;
            case 2 -> width * 46 / 100;
            case 3 -> width * 62 / 100;
            case 4 -> width - Math.min(80, width / 7);
            case 5 -> width;
            default -> throw new IndexOutOfBoundsException(column);
        };
    }
}
