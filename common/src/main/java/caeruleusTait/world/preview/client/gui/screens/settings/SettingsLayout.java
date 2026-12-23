package caeruleusTait.world.preview.client.gui.screens.settings;

/** The same rectangles drive settings drawing, widgets, and scrolling. */
record SettingsLayout(Rect panel, Rect navigation, Rect content, Rect reset, Rect cancel, Rect done,
                      int headerHeight, boolean sidebar) {
    private static final int MARGIN = 8;
    private static final int INSET = 8;
    private static final int HEADER_HEIGHT = 26;
    private static final int FOOTER_HEIGHT = 28;
    private static final int BUTTON_HEIGHT = 20;
    private static final int NAV_GAP = 6;
    private static final int BUTTON_GAP = 4;
    private static final int MIN_SIDE_CONTENT_WIDTH = 282;

    record Rect(int x, int y, int width, int height) {
        int right() { return x + width; }
        int bottom() { return y + height; }
        boolean hasArea() { return width > 0 && height > 0; }
    }

    static SettingsLayout of(int width, int height, int categoryCount) {
        int w = Math.max(0, Math.min(800, width - 2 * MARGIN));
        int h = Math.max(0, Math.min(600, height - 2 * MARGIN));
        Rect panel = new Rect((width - w) / 2, (height - h) / 2, w, h);
        int inset = Math.min(INSET, w / 2);
        int left = panel.x() + inset, innerWidth = w - 2 * inset;
        int footerHeight = Math.min(FOOTER_HEIGHT, h);
        int headerHeight = Math.min(HEADER_HEIGHT, h - footerHeight);
        int footerTop = panel.bottom() - footerHeight;
        int bodyTop = panel.y() + headerHeight, bodyHeight = footerTop - bodyTop;
        int sidebarHeight = categoryCount * SettingsTheme.CATEGORY_HEIGHT;
        int sidebarContentWidth = innerWidth - SettingsTheme.SIDEBAR_WIDTH - NAV_GAP;
        boolean sidebar = sidebarContentWidth >= MIN_SIDE_CONTENT_WIDTH && sidebarHeight <= bodyHeight;
        Rect navigation = sidebar
                ? new Rect(left, bodyTop, SettingsTheme.SIDEBAR_WIDTH, sidebarHeight)
                : new Rect(left, bodyTop, innerWidth, Math.min(BUTTON_HEIGHT, bodyHeight));
        int contentX = sidebar ? navigation.right() + NAV_GAP : left;
        int contentY = sidebar ? bodyTop : Math.min(footerTop, navigation.bottom() + NAV_GAP);
        Rect content = new Rect(contentX, contentY, sidebar ? sidebarContentWidth : innerWidth, footerTop - contentY);

        int gap = Math.min(BUTTON_GAP, innerWidth / 2);
        int available = innerWidth - gap * 2;
        int resetWidth = Math.min(160, available * 2 / 5);
        int actionWidth = Math.min(120, (available - resetWidth) / 2);
        int buttonHeight = Math.min(BUTTON_HEIGHT, footerHeight);
        int buttonY = footerTop + (footerHeight - buttonHeight) / 2;
        Rect reset = new Rect(left, buttonY, resetWidth, buttonHeight);
        Rect done = new Rect(left + innerWidth - actionWidth, buttonY, actionWidth, buttonHeight);
        Rect cancel = new Rect(done.x() - gap - actionWidth, buttonY, actionWidth, buttonHeight);
        return new SettingsLayout(panel, navigation, content, reset, cancel, done, headerHeight, sidebar);
    }
}
