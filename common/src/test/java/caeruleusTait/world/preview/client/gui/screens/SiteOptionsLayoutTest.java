package caeruleusTait.world.preview.client.gui.screens;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SiteOptionsLayoutTest {
    @Test
    void compactScreenReservesFullWidthWarningsAndAUsableBiomeRow() {
        var compact = SiteOptionsLayout.of(320, 180);
        assertFalse(compact.split());
        assertEquals(2, compact.dependencyLines());
        assertEquals(1, compact.listRows());

        var oneMissing = SiteOptionsLayout.of(320, 180, 1);
        var noneMissing = SiteOptionsLayout.of(320, 180, 0);
        assertEquals(1, oneMissing.dependencyLines());
        assertEquals(0, noneMissing.dependencyLines());
        assertTrue(oneMissing.listTop() < compact.listTop());
        assertTrue(noneMissing.listRows() > compact.listRows());

        var oneLine = SiteOptionsLayout.of(320, 170);
        var tooltipsOnly = SiteOptionsLayout.of(320, 160);
        assertEquals(1, oneLine.dependencyLines());
        assertEquals(0, tooltipsOnly.dependencyLines());
        assertEquals(1, oneLine.listRows());
        assertEquals(1, tooltipsOnly.listRows());
    }

    @Test
    void shortWideWindowsStillUseTwoPanes() {
        assertFalse(SiteOptionsLayout.of(479, 180).split());
        var shortWide = SiteOptionsLayout.of(480, 180);
        assertTrue(shortWide.split());
        assertTrue(shortWide.listRows() >= 6);
        assertFalse(SiteOptionsLayout.of(479, 250).split());
        var normal = SiteOptionsLayout.of(480, 250);
        assertTrue(normal.split());
        assertTrue(normal.listRows() >= 7);
        assertTrue(normal.leftWidth() >= 214);
        assertTrue(normal.rightWidth() >= 214);
    }

    @Test
    void renderedBoundsLeaveRoomForTextControlsAndScrollbar() {
        int fontHeight = 9;
        for (int width : new int[]{220, 320, 390, 479, 480, 699, 900, 1280}) {
            for (int height : new int[]{160, 169, 170, 179, 180, 181, 219, 249, 250, 320, 800}) {
                for (int warnings = 0; warnings <= 2; warnings++) {
                    var l = SiteOptionsLayout.of(width, height, warnings);
                    String size = width + "x" + height + ", warnings=" + warnings;
                    assertTrue(l.titleY(fontHeight) >= 0, size);
                    assertTrue(l.titleY(fontHeight) + fontHeight < l.panelTop(), size);
                    assertTrue(l.margin() + l.titleWidth() < l.resetX(), size);
                    assertTrue(l.resetY() + l.resetHeight() < l.panelTop(), size);
                    assertTrue(l.resetX() + l.resetWidth() <= width - l.margin(), size);

                    assertEquals(l.panelTop() + l.headerHeight(), l.conditionY(0), size);
                    assertTrue(l.conditionY(2) + l.controlHeight() < l.toolbarY(), size);
                    assertTrue(l.conditionToggleX() >= l.leftX() + 14, size);
                    assertTrue(l.conditionToggleX() + l.conditionToggleWidth() < l.conditionValueX(), size);
                    assertTrue(l.conditionValueX() + l.conditionValueWidth() <= l.leftX() + l.leftWidth() - 6, size);
                    assertTrue(l.toolbarX() + l.toolbarButtonWidth() < l.toolbarSecondX(), size);
                    assertTrue(l.toolbarSecondX() + l.toolbarButtonWidth() <= l.leftX() + l.leftWidth() - 6, size);
                    assertTrue(l.toolbarY() + l.controlHeight() < l.dependencyY(), size);
                    assertTrue(l.dependencyY() + l.dependencyLines() * SiteOptionsLayout.DEPENDENCY_PITCH < l.leftPanelBottom(), size);

                    if (l.split()) {
                        assertTrue(l.leftX() + l.leftWidth() < l.rightX(), size);
                        assertEquals(l.panelTop(), l.rightPanelTop(), size);
                    } else {
                        assertEquals(l.leftX(), l.rightX(), size);
                        assertEquals(l.leftWidth(), l.rightWidth(), size);
                        assertTrue(l.leftPanelBottom() < l.rightPanelTop(), size);
                    }
                    assertTrue(l.rightX() + l.rightWidth() <= width - l.margin(), size);
                    assertEquals(l.rightPanelTop() + l.headerHeight(), l.filterY(), size);
                    assertTrue(l.biomeFilterX() + l.biomeFilterWidth() < l.biomeSelectedX(), size);
                    assertTrue(l.biomeSelectedX() + l.biomeSelectedWidth() < l.biomeClearX(), size);
                    assertTrue(l.biomeClearX() + l.biomeClearWidth() <= l.scrollbarX(), size);
                    assertTrue(l.filterY() + l.controlHeight() < l.listTop(), size);
                    assertTrue(l.listRows() >= 1, size);
                    var view = l.viewport();
                    assertTrue(view.slotY(l.listRows() - 1, 0) + l.rowHeight() <= view.bottom(), size);
                    assertTrue(view.slotY(l.listRows(), 0) + l.rowHeight() > view.bottom(), size);
                    assertTrue(l.biomeFilterX() + l.biomeRowWidth() < l.scrollbarX(), size);
                    assertTrue(l.scrollbarX() + SiteOptionsLayout.SCROLLBAR_WIDTH < l.rightX() + l.rightWidth(), size);
                    assertTrue(l.rightPanelBottom() < l.footer(), size);

                    assertTrue(l.searchX() >= l.margin(), size);
                    assertTrue(l.searchX() + l.footerButtonWidth() < l.cancelX(), size);
                    assertTrue(l.cancelX() + l.footerButtonWidth() <= width - l.margin(), size);
                    assertTrue(l.footer() + l.footerHeight() <= height, size);
                }
            }
        }
    }

    @Test
    void listHitTestingExcludesFilterFooterAndPanelPadding() {
        var l = SiteOptionsLayout.of(320, 180);
        assertTrue(l.containsList(l.biomeFilterX(), l.listTop()));
        assertTrue(l.containsList(l.scrollbarX(), l.listBottom() - 0.5));
        assertFalse(l.containsList(l.biomeFilterX() - 0.5, l.listTop()));
        assertFalse(l.containsList(l.rightX() + l.rightWidth() - 3, l.listTop()));
        assertFalse(l.containsList(l.biomeFilterX(), l.filterY()));
        assertFalse(l.containsList(l.scrollbarX(), l.listTop() - 0.5));
        assertFalse(l.containsList(l.scrollbarX(), l.listBottom()));
        assertFalse(l.containsScrollbar(l.biomeFilterX(), l.listTop()));
        assertTrue(l.containsScrollbar(l.scrollbarX() - 3, l.listTop()));
        assertFalse(l.containsScrollbar(l.scrollbarX(), l.footer()));
    }

    @Test
    void pixelMotionKeepsTheSamePoolBindingAndShowsPartialRows() {
        var l = SiteOptionsLayout.of(320, 180);
        var view = l.viewport();
        double offset = 3.25;
        assertEquals(0, view.firstIndex(offset));
        assertEquals(view.top() - 3, view.slotY(0, offset));
        assertTrue(view.slotY(1, offset) + l.rowHeight() > view.bottom());
        assertTrue(view.intersects(view.slotY(0, offset), l.rowHeight()));
        assertTrue(view.intersects(view.slotY(1, offset), l.rowHeight()));
        assertFalse(view.intersects(view.slotY(2, offset), l.rowHeight()));
        assertEquals(2, view.visibleEnd(offset, 120));
        assertTrue(view.poolSize() > l.listRows());

        double beforeBoundary = view.pitch() - 0.75;
        assertEquals(0, view.firstIndex(beforeBoundary));
        assertFalse(view.intersects(view.slotY(0, beforeBoundary), l.rowHeight()));
        double afterBoundary = view.pitch() - 0.25;
        assertEquals(1, view.firstIndex(afterBoundary));
        assertEquals(view.top(), view.slotY(0, afterBoundary));
    }

    @Test
    void contentEndAlignsTheLastActualRowWithTheViewport() {
        var compact = SiteOptionsLayout.of(320, 180);
        assertEquals(compact.rowHeight(), compact.viewport().height());
        assertEquals(0.0, compact.viewport().maxOffset(1));
        var l = SiteOptionsLayout.of(320, 184);
        var view = l.viewport();
        assertTrue(view.maxOffset(2) > 0 && view.maxOffset(2) < view.pitch());
        for (int count : new int[]{2, 120}) {
            double max = view.maxOffset(count);
            int lastSlot = count - 1 - view.firstIndex(max);
            assertEquals(count, view.visibleEnd(max, count));
            assertTrue(lastSlot >= 0 && lastSlot < view.poolSize());
            assertEquals(view.bottom(), view.slotY(lastSlot, max) + l.rowHeight());
        }

        var closed = SiteOptionsLayout.of(320, 100);
        assertEquals(0, closed.viewport().poolSize());
        assertEquals(0.0, closed.viewport().maxOffset(120));
        assertFalse(closed.containsList(closed.biomeFilterX(), closed.listTop()));
    }

    @Test
    void scrollbarClampsEndsAndRetainsFractionalGrabOffset() {
        for (var l : new SiteOptionsLayout[]{SiteOptionsLayout.of(320, 180), SiteOptionsLayout.of(480, 250)}) {
            var view = l.viewport();
            for (int count : new int[]{0, l.listRows() - 1, l.listRows()}) {
                assertEquals(view.height(), view.thumbHeight(count));
                assertEquals(0.0, view.maxOffset(count));
                assertEquals(0.0, view.offsetAt(view.bottom(), count));
            }
            for (int count : new int[]{l.listRows() + 1, 120, Integer.MAX_VALUE}) {
                double max = view.maxOffset(count);
                int thumbHeight = view.thumbHeight(count);
                int travel = view.height() - thumbHeight;
                assertTrue(thumbHeight > 0 && travel > 0);
                assertEquals(0.0, view.clamp(-1, count));
                assertEquals(max, view.clamp(Double.MAX_VALUE, count));
                assertEquals(0.0, view.offsetAt(view.thumbPosition(0, count), count));
                assertEquals(max, view.offsetAt(view.thumbPosition(max, count), count));

                double offset = view.offsetAt(view.top() + (travel - 1) / 2 + 0.25, count);
                int thumbTop = (int) Math.round(view.thumbPosition(offset, count));
                double mouseY = thumbTop + 0.125;
                double grabOffset = view.grabOffset(mouseY, offset, count);
                assertTrue(grabOffset < 0);
                assertEquals(offset, view.offsetAt(mouseY - grabOffset, count), 0.0001);
                assertEquals(thumbHeight / 2.0, view.grabOffset(thumbTop - 0.5, offset, count));
                assertEquals(0.0, view.offsetAt(view.top() - 200 - grabOffset, count));
                assertEquals(max, view.offsetAt(view.bottom() + 200 - grabOffset, count));
            }
        }
    }

    @Test
    void keyboardFocusTracksTheEntryAndRevealsPartialRows() {
        var l = SiteOptionsLayout.of(320, 180);
        var view = l.viewport();
        int count = 120;
        double offset = 3.25;
        int lastPartial = view.visibleEnd(offset, count) - 1;
        assertEquals(1, l.visibleSlot(lastPartial, offset, count));
        assertEquals(-1, l.visibleSlot(0, view.pitch() - 0.75, count));
        assertEquals(1, l.visibleSlot(lastPartial, view.pitch() - 0.75, count));
        assertEquals(0, l.visibleSlot(lastPartial, view.pitch() - 0.25, count));

        double down = l.offsetToReveal(lastPartial, offset, count);
        assertTrue(down > offset);
        assertEquals(view.bottom(), view.slotY(l.visibleSlot(lastPartial, down, count), down) + l.rowHeight());
        assertEquals(down + 0.25, l.offsetToReveal(lastPartial, down + 0.25, count));
        assertEquals(0.0, l.offsetToReveal(0, down, count));

        double last = l.offsetToReveal(count - 1, view.maxOffset(count) - view.pitch(), count);
        assertTrue(last <= view.maxOffset(count));
        int lastY = view.slotY(l.visibleSlot(count - 1, last, count), last);
        assertTrue(lastY >= view.top() && lastY + l.rowHeight() <= view.bottom());
    }

    @Test
    void panAdvancesByPixelsAndStopsAtFilteredBounds() {
        var view = SiteOptionsLayout.of(320, 180).viewport();
        var pan = new FinderScrollPan();
        assertFalse(pan.begin(view.top(), view.maxOffset(1), 0));
        double max = view.maxOffset(120);
        assertTrue(pan.begin(view.top(), max, 0));
        double mouseY = view.top() + 4;
        double first = pan.advance(mouseY, 100, max);
        assertTrue(first > 0 && first < view.pitch());
        double second = pan.advance(mouseY, 200, max);
        assertTrue(second > first);
        assertTrue(pan.advance(view.top() - 4, 300, max) < second);
        assertEquals(0.0, pan.advance(mouseY, 400, view.maxOffset(1)));
        assertFalse(pan.active());
        pan.set(3.25, max);
        assertTrue(pan.begin(view.top(), max, 500));
        pan.end();
        assertEquals(3.25, pan.advance(mouseY, 600, max));
    }

    @Test
    void fractionalWheelStepsEaseTowardTheirAccumulatedPixelTarget() {
        var view = SiteOptionsLayout.of(320, 180).viewport();
        var pan = new FinderScrollPan();
        double max = view.maxOffset(120);
        double step = view.pitch() / 4.0;
        pan.wheel(step, max, 0);
        double first = pan.advance(view.top(), 30, max);
        assertTrue(first > 0 && first < step);
        pan.wheel(step, max, 30);
        double second = pan.advance(view.top(), 60, max);
        assertTrue(second > first && second < 2 * step);
        for (int ms = 160; ms <= 960; ms += 100) pan.advance(view.top(), ms, max);
        assertEquals(2 * step, pan.position());
        assertFalse(pan.moving());
    }

    @Test
    void draftEditsDoNotChangeCommittedCriteria() {
        var initial = new SiteOptions(4, 64, 512, "minecraft:plains", false, 256);
        var draft = new SiteDraft(initial);
        draft.setRadius(1024);
        assertEquals(initial.withRadius(1024), draft.snapshot());
        draft.setBiomeKey("minecraft:forest");
        draft.setFilterText("forest");
        assertEquals(new SiteOptions(4, 64, 512, "minecraft:plains", false, 256), initial);
        var defaults = SiteOptions.defaults(false, 512);
        draft.reset(defaults);
        assertEquals(defaults, draft.snapshot());
        assertEquals("forest", draft.filterText());
        assertTrue(defaults.nearest());
        assertEquals(0, defaults.relief());
    }
}
