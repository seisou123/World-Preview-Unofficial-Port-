package caeruleusTait.world.preview.client.gui.screens;

/** Shared geometry for the type catalog and the coordinate result table. */
record MapTargetLayout(int x, int width, int height, int tableWidth, int rowHeight, int rows) {
    static final int TAB_Y = 22, TOOL_Y = 42, STATUS_Y = 64, HEADER_Y = 77, LIST_Y = 91;
    static final int FOOTER = 42, GUTTER = 10, CARD_PITCH = 26;

    static MapTargetLayout of(int width, int height, boolean metrics) {
        int content = Math.min(944, width - 16);
        int table = content >= 660 && height >= 238 ? Math.max(420, content * 62 / 100) : content;
        int pitch = metrics && table < 500 ? 28 : 19;
        return new MapTargetLayout((width - content) / 2, content, height, table, pitch,
                Math.max(0, (height - FOOTER - LIST_Y) / pitch));
    }

    boolean wide() { return tableWidth < width; }
    boolean stackedMetrics() { return rowHeight > 19; }
    boolean compactCoordinates() { return stackedMetrics() && rowWidth() < 340; }
    int rowY(int slot) { return LIST_Y + slot * rowHeight; }
    int rowWidth() { return tableWidth - GUTTER - 4; }
    int scrollX() { return x + tableWidth - GUTTER; }
    int listBottom() { return height - FOOTER; }
    int detailX() { return x + tableWidth + 6; }
    int detailWidth() { return x + width - detailX(); }
    int actionY() { return height - 23; }
    int tabX(int i) { return x + i * width / 4; }
    int tabWidth(int i) { return tabX(i + 1) - tabX(i) - 3; }

    int catalogColumns() { return width >= 700 ? 3 : width >= 400 ? 2 : 1; }
    int catalogBottom() { return height - 19; }
    int catalogRows() { return Math.max(0, (catalogBottom() - LIST_Y) / CARD_PITCH); }
    int catalogScrollX() { return x + width - GUTTER; }
    int cardX(int slot) {
        int column = slot % catalogColumns();
        return x + 4 + column * (width - GUTTER - 5) / catalogColumns();
    }
    int cardWidth(int slot) {
        int column = slot % catalogColumns();
        int next = column + 1 == catalogColumns() ? catalogScrollX() - 1 : cardX(slot + 1);
        return next - cardX(slot) - 4;
    }
    int cardY(int slot) { return LIST_Y + slot / catalogColumns() * CARD_PITCH; }
    FinderViewport viewport(boolean catalog) {
        return new FinderViewport(LIST_Y, viewportBottom(catalog), pitch(catalog), catalog ? catalogColumns() : 1,
                catalog ? CARD_PITCH - 4 : rowHeight - 1);
    }
    int viewportBottom(boolean catalog) { return catalog ? catalogBottom() : listBottom(); }
    int scrollbarX(boolean catalog) { return catalog ? catalogScrollX() : scrollX(); }
    int viewportWidth(boolean catalog) { return catalog ? width : tableWidth; }
    int pitch(boolean catalog) { return catalog ? CARD_PITCH : rowHeight; }
    boolean inViewport(boolean catalog, double mx, double my) {
        return mx >= x && mx < x + viewportWidth(catalog) && my >= LIST_Y && my < viewportBottom(catalog);
    }

    record Columns(int x, int z, int relief, int water, int village, int distance) {
        int nameEnd() { return x < 0 ? distance - 56 : x - 59; }
    }

    /** Right edges relative to the row. A negative edge means not drawn on the first line. */
    Columns columns(boolean relief, boolean water, boolean village) {
        int right = rowWidth() - 5;
        if (compactCoordinates()) return new Columns(-1, -1, -1, -1, -1, right);
        int cursor = right - 56;
        int v = -1, w = -1, h = -1;
        if (!stackedMetrics()) {
            if (village) { v = cursor; cursor -= 48; }
            if (water) { w = cursor; cursor -= 44; }
            if (relief) { h = cursor; cursor -= 36; }
        }
        return new Columns(cursor - 62, cursor, h, w, v, right);
    }

}
