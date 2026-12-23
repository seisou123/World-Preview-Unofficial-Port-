package caeruleusTait.world.preview.client.gui.screens;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ComparisonLayoutTest {
    @Test void rowsAndControlsStayWithinTheWindow() {
        for (int width : new int[]{320, 354, 400, 480, 640, 1024}) {
            for (int height : new int[]{180, 192, 219, 220, 239, 240, 300, 480, 768}) {
                for (boolean editing : new boolean[]{false, true}) {
                    ComparisonLayout layout = ComparisonLayout.of(width, height, editing);
                    assertTrue(layout.left() >= 8);
                    assertTrue(layout.left() + layout.width() <= width - 8);
                    assertTrue(layout.rowY(0) >= (editing ? 64 : 54));
                    assertTrue(layout.rowY(layout.rows()) <= layout.footer());
                    assertTrue(layout.footer() + 20 <= height);
                    assertTrue(layout.rowStep() >= 12);
                    if (editing) assertTrue(layout.rows() >= 4);
                    else assertEquals(8, layout.rows());
                    for (int slots : new int[]{2, 3, 4}) {
                        for (int i = 0; i < slots; i++) {
                            int right = layout.buttonX(i, slots) + layout.buttonWidth(i, slots);
                            assertTrue(layout.buttonWidth(i, slots) >= 72);
                            assertTrue(right <= width - 8);
                            assertTrue(right < layout.buttonX(i + 1, slots));
                        }
                    }
                    for (int col = 0; col < 5; col++) {
                        assertTrue(layout.columnX(col + 1) - layout.columnX(col) >= 40);
                    }
                }
            }
        }
    }

    @Test void lastTwoHitsCanReplaceAutomaticChoicesAndCancelLeavesOriginalIntact() {
        var hits = List.of("11", "22", "33", "44", "55", "66", "77", "88", "99", "100");
        var original = new ComparisonSeedSelection(hits);
        var draft = new ComparisonSeedSelection(original.values());
        int pageSize = ComparisonLayout.of(320, 180, true).rows();
        var last = ComparisonSeedSelection.page(hits, 2, pageSize);
        assertEquals(List.of("99", "100"), last);
        assertFalse(draft.add(last.get(0)));
        draft.remove("11");
        draft.remove("33");
        assertTrue(draft.add(last.get(1)));
        assertTrue(draft.add(last.get(0)));
        assertEquals(hits.subList(0, 8), original.values());
        assertEquals(List.of("22", "44", "55", "66", "77", "88", "100", "99"), draft.values());
    }
}
