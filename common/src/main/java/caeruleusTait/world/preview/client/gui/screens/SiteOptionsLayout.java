package caeruleusTait.world.preview.client.gui.screens;

/** Geometry for the site editor, including the bounds used for hit testing. */
record SiteOptionsLayout(boolean split, int width, int height, int margin, int contentWidth,
                         int leftX, int leftWidth, int rightX, int rightWidth, int panelTop,
                         int headerHeight, int controlHeight, int conditionGap, int toolbarY,
                         int dependencyY, int dependencyLines, int rightPanelTop, int filterY,
                         int listTop, int listBottom, int rowPitch, int footer, int footerHeight) {
    static final int SCROLLBAR_WIDTH = 6;
    static final int DEPENDENCY_PITCH = 10;
    private static final int CONTROL_INSET = 6;
    private static final int FILTER_GAP = 4;
    private static final int CLEAR_GAP = 3;
    private static final int FOOTER_GAP = 4;

    static SiteOptionsLayout of(int width, int height) {
        return of(width, height, 2);
    }

    static SiteOptionsLayout of(int width, int height, int missingDependencies) {
        int safeWidth = Math.max(1, width);
        int safeHeight = Math.max(1, height);
        int margin = Math.min(safeWidth / 4, safeWidth >= 900 ? 12 : safeWidth >= 480 ? 8 : 6);
        int contentWidth = safeWidth - margin * 2;
        boolean split = safeWidth >= 480;
        int gap = split ? 8 : 0;
        int leftWidth = split ? (contentWidth - gap) / 2 : contentWidth;
        int rightX = split ? margin + leftWidth + gap : margin;
        int rightWidth = split ? contentWidth - leftWidth - gap : contentWidth;

        boolean compact = !split || safeHeight < 250;
        int panelTop = compact ? 20 : 27;
        int headerHeight = compact ? 14 : 18;
        int controlHeight = compact ? 13 : 20;
        int conditionGap = compact ? 0 : 3;
        int rowPitch = compact ? 16 : 20;
        int footerHeight = compact ? 16 : 20;
        int footer = safeHeight - footerHeight - 4;
        int toolbarY = panelTop + headerHeight + 3 * controlHeight + 2 * conditionGap + (compact ? 2 : 4);
        int dependencyY = toolbarY + controlHeight + (compact ? 2 : 4);
        int listBottom = footer - 3;
        int rowHeight = rowPitch - 2;
        // In stacked mode keep a complete biome row before allocating room to inline warnings.
        // Any warning that cannot fit is still available on its condition button's tooltip.
        int dependencySpace = split ? listBottom - dependencyY
                : listBottom - (dependencyY + 3 + headerHeight + controlHeight + 3 + rowHeight);
        int dependencyLines = Math.min(Math.max(0, missingDependencies), Math.max(0, dependencySpace / DEPENDENCY_PITCH));
        int rightPanelTop = split ? panelTop : dependencyY + dependencyLines * DEPENDENCY_PITCH + 3;
        int filterY = rightPanelTop + headerHeight;
        int listTop = filterY + controlHeight + (compact ? 3 : 4);
        return new SiteOptionsLayout(split, safeWidth, safeHeight, margin, contentWidth,
                margin, leftWidth, rightX, rightWidth, panelTop, headerHeight, controlHeight, conditionGap,
                toolbarY, dependencyY, dependencyLines, rightPanelTop, filterY,
                listTop, Math.max(listTop, listBottom), rowPitch, footer, footerHeight);
    }

    int resetHeight() { return controlHeight == 13 ? 14 : 18; }
    int resetY() { return (panelTop - resetHeight()) / 2; }
    int resetWidth() { return Math.min(84, Math.max(1, contentWidth / 3)); }
    int resetX() { return margin + contentWidth - resetWidth(); }
    int titleWidth() { return Math.max(0, resetX() - margin - 6); }
    int titleY(int lineHeight) { return Math.max(0, (panelTop - lineHeight) / 2); }
    int leftPanelBottom() { return split ? rightPanelBottom() : rightPanelTop - 2; }
    int rightPanelBottom() { return listBottom + 1; }
    int conditionY(int index) { return panelTop + headerHeight + index * (controlHeight + conditionGap); }
    int conditionToggleX() { return conditionValueX() - 3 - conditionToggleWidth(); }
    int conditionToggleWidth() { return Math.min(60, Math.max(1, leftWidth / 5)); }
    int conditionValueX() { return leftX + leftWidth - CONTROL_INSET - conditionValueWidth(); }
    int conditionValueWidth() { return Math.min(84, Math.max(1, leftWidth * 36 / 100)); }
    int toolbarX() { return leftX + CONTROL_INSET; }
    int toolbarButtonWidth() { return Math.max(1, (leftWidth - CONTROL_INSET * 2 - 5) / 2); }
    int toolbarSecondX() { return toolbarX() + toolbarButtonWidth() + 5; }
    int rowHeight() { return rowPitch - 2; }
    int listRows() { return (viewport().height() + 2) / rowPitch; }
    FinderViewport viewport() { return new FinderViewport(listTop, listBottom, rowPitch, 1, rowHeight()); }

    int visibleSlot(int index, double offset, int count) {
        var view = viewport();
        int slot = index - view.firstIndex(offset);
        return slot >= 0 && index < view.visibleEnd(offset, count)
                && view.intersects(view.slotY(slot, offset), rowHeight()) ? slot : -1;
    }

    /** Reveal a row without moving one that already fits in the viewport. */
    double offsetToReveal(int index, double offset, int count) {
        var view = viewport();
        double rowTop = (double) index * view.pitch();
        double bottomAligned = Math.min(rowTop, rowTop + rowHeight() - view.height());
        long pixel = Math.round(offset); // Match the viewport's rendered pixel positions.
        if (pixel > rowTop) return view.clamp(rowTop, count);
        if (pixel < bottomAligned) return view.clamp(bottomAligned, count);
        return view.clamp(offset, count);
    }

    int biomeFilterX() { return rightX + CONTROL_INSET; }
    int biomeSelectedX() { return biomeFilterX() + biomeFilterWidth() + FILTER_GAP; }
    int biomeClearX() { return biomeSelectedX() + biomeSelectedWidth() + CLEAR_GAP; }
    private int biomeControlSpace() { return scrollbarX() - biomeFilterX() - FILTER_GAP - CLEAR_GAP; }
    int biomeClearWidth() { return Math.min(Math.max(18, controlHeight + 2), Math.max(1, biomeControlSpace() / 5)); }
    int biomeFilterWidth() { return Math.max(1, (biomeControlSpace() - biomeClearWidth()) / 2); }
    int biomeSelectedWidth() { return Math.max(1, biomeControlSpace() - biomeFilterWidth() - biomeClearWidth()); }
    int biomeRowWidth() { return Math.max(1, scrollbarX() - biomeFilterX() - 3); }

    boolean containsList(double x, double y) {
        var view = viewport();
        return view.height() > 0 && x >= biomeFilterX() && x < rightX + rightWidth - 3
                && y >= view.top() && y < view.bottom();
    }

    boolean containsScrollbar(double x, double y) { return containsList(x, y) && x >= scrollbarX() - 3; }
    int scrollbarX() { return rightX + rightWidth - SCROLLBAR_WIDTH - 4; }

    int footerButtonWidth() { return Math.min(132, Math.max(1, (contentWidth - FOOTER_GAP) / 2)); }
    int cancelX() { return margin + contentWidth - footerButtonWidth(); }
    int searchX() { return cancelX() - footerButtonWidth() - FOOTER_GAP; }
}
