package caeruleusTait.world.preview.client.gui.screens;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class MapTargetLayoutTest {
    @Test
    void screenshotSizeShowsTenCatalogCardsAndSixOrdinaryResults() {
        var layout = MapTargetLayout.of(480, 250, false);
        assertEquals(2, layout.catalogColumns());
        assertEquals(5, layout.catalogRows());
        assertEquals(6, layout.rows());
        assertFalse(layout.wide());
        var metrics = MapTargetLayout.of(480, 250, true);
        assertEquals(4, metrics.rows());
        assertTrue(metrics.stackedMetrics());
        assertFalse(metrics.compactCoordinates());
        var compact = MapTargetLayout.of(320, 180, true);
        assertEquals(1, compact.catalogColumns());
        assertEquals(1, compact.rows());
        assertTrue(compact.compactCoordinates());
        assertTrue(compact.columns(true, true, true).nameEnd() > 76);
    }

    @Test
    void catalogAndResultGeometryAgreeWithHitTesting() {
        for (int width = 320; width <= 1280; width++) {
            for (int height : new int[]{180, 214, 237, 238, 249, 250, 360, 720}) {
                var l = MapTargetLayout.of(width, height, true);
                String size = width + "x" + height;
                assertTrue(l.rowWidth() + l.x() + 2 < l.scrollX(), size);
                assertTrue(l.rowY(l.rows()) <= l.listBottom(), size);
                assertTrue(l.listBottom() + 14 < l.actionY(), size);
                assertTrue(l.actionY() + 20 <= height, size);
                if (l.wide()) assertTrue(l.detailWidth() >= 220, size);
                for (int i = 0; i < l.catalogRows() * l.catalogColumns(); i++) {
                    assertTrue(l.cardWidth(i) >= 100, size);
                    assertTrue(l.cardX(i) >= l.x(), size);
                    assertTrue(l.cardX(i) + l.cardWidth(i) < l.catalogScrollX(), size);
                    assertTrue(l.cardY(i) + MapTargetLayout.CARD_PITCH - 4 <= l.catalogBottom(), size);
                    assertTrue(l.inViewport(true, l.cardX(i), l.cardY(i)), size);
                    if (i % l.catalogColumns() != 0) assertTrue(l.cardX(i - 1) + l.cardWidth(i - 1) < l.cardX(i), size);
                }
                assertFalse(l.inViewport(true, l.x(), MapTargetLayout.HEADER_Y), size);
                assertFalse(l.inViewport(true, l.x(), l.catalogBottom()), size);
                assertFalse(l.inViewport(false, l.x() + l.tableWidth(), MapTargetLayout.LIST_Y), size);
                var c = l.columns(true, true, true);
                assertTrue(c.nameEnd() >= 76, size);
                assertTrue(c.distance() < l.rowWidth(), size);
                if (l.compactCoordinates()) {
                    assertEquals(-1, c.x(), size);
                    assertEquals(-1, c.z(), size);
                } else {
                    assertTrue(c.z() - c.x() >= 60, size);
                }
                if (l.stackedMetrics()) {
                    assertEquals(-1, c.relief(), size);
                    assertEquals(-1, c.water(), size);
                    assertEquals(-1, c.village(), size);
                } else {
                    assertTrue(c.z() < c.relief() && c.relief() < c.water() && c.water() < c.village() && c.village() < c.distance(), size);
                }
            }
        }
    }

    @Test
    void disabledMetricsGiveSpaceBackToName() {
        var table = MapTargetLayout.of(650, 250, true);
        var all = table.columns(true, true, true);
        var water = table.columns(false, true, false);
        assertEquals(-1, water.village());
        assertEquals(-1, water.relief());
        assertTrue(water.water() >= 0);
        assertTrue(water.nameEnd() > all.nameEnd());
    }

    @Test
    void scrollbarReachesLastPartialCatalogRowWithoutSkippingEntries() {
        for (var l : new MapTargetLayout[]{MapTargetLayout.of(320, 180, true), MapTargetLayout.of(480, 250, false), MapTargetLayout.of(810, 500, false)}) {
            for (boolean catalog : new boolean[]{false, true}) {
                var area = l.viewport(catalog);
                for (int count : new int[]{0, 1, 67, 501}) {
                    double last = area.maxOffset(count);
                    assertEquals(0, area.offsetAt(-100, count), 0.00001);
                    assertEquals(last, area.offsetAt(10000, count), 0.00001);
                    assertEquals(last, area.offsetAt(area.thumbPosition(last, count), count), 0.00001);
                    assertEquals(last / 2, area.offsetAt(area.thumbPosition(last / 2, count), count), 0.00001);
                    if (last > 0) {
                        assertTrue(area.thumbHeight(count) < area.height());
                        assertTrue(area.firstIndex(last) < count);
                        assertEquals(count, area.visibleEnd(last, count));
                        int rowSlot = count - 1 - area.firstIndex(last);
                        assertTrue(area.slotY(rowSlot, last) >= area.top() - area.pitch());
                        assertEquals(area.bottom(), area.slotY(rowSlot, last) + area.rowHeight());
                    }
                }
            }
        }
    }

    @Test
    void viewportMovesWithinARowAndIncludesPartiallyVisibleNextRow() {
        var layout = MapTargetLayout.of(480, 250, false);
        for (boolean catalog : new boolean[]{false, true}) {
            var area = layout.viewport(catalog);
            int stride = area.columns();
            assertEquals(0, area.firstIndex(3.25));
            assertEquals(area.top() - 3, area.slotY(0, 3.25));
            assertEquals(area.top() + area.pitch() - 3, area.slotY(stride, 3.25));
            assertEquals(stride, area.firstIndex(area.pitch() + 3.25));
            assertTrue(area.intersects(area.slotY(0, 3.25), area.pitch() - 4));
            assertFalse(area.intersects(area.top() - area.pitch(), area.pitch()));
            assertFalse(area.intersects(area.bottom(), area.pitch()));
            for (int px = 0; px < area.pitch(); px++) {
                int end = area.visibleEnd(px, 1000);
                assertTrue(end - area.firstIndex(px) <= area.poolSize());
                int lastSlot = end - area.firstIndex(px) - 1;
                assertTrue(area.slotY(lastSlot, px) < area.bottom());
            }
        }
    }
    @Test
    void thumbGrabKeepsFractionalPositionAndTrackClickCentersThumb() {
        var area = new FinderViewport(91, 231, 26, 2, 22);
        int count = 67;
        for (double position : new double[]{0, 3.25, 26.75, 133.125, area.maxOffset(count)}) {
            double top = area.thumbPosition(position, count);
            double pointer = Math.round(top); // top edge of the rendered thumb
            double anchor = area.grabOffset(pointer, position, count);
            assertEquals(position, area.offsetAt(pointer - anchor, count), 1e-8);
            assertEquals(0, area.offsetAt(-100 - anchor, count), 1e-8);
            assertEquals(area.maxOffset(count), area.offsetAt(10000 - anchor, count), 1e-8);
        }
        assertEquals(area.thumbHeight(count) / 2.0, area.grabOffset(area.bottom() - 1, 0, count));
        assertEquals(0, new FinderViewport(0, 22, 26, 2, 22).maxOffset(2));
    }
}
