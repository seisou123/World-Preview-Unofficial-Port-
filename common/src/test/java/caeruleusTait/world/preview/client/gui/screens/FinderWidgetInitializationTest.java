package caeruleusTait.world.preview.client.gui.screens;

import net.minecraft.client.gui.Font;
import net.minecraft.network.chat.Component;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Exercise the actual vanilla-derived widgets, without opening a game window. */
class FinderWidgetInitializationTest {
    @Test
    void placeholderDoesNotCallVanillaWithNull() {
        // The empty edit box does not need a glyph source or GPU resources.
        Font font = new Font((Font.Provider) null);
        var filter = new FinderEditBox(font, 8, 42, 180, 18, Component.literal("Filter"));
        assertDoesNotThrow(() -> filter.setHint(Component.literal("Name or ID")));
        assertDoesNotThrow(() -> filter.setHint(null));
        assertDoesNotThrow(() -> filter.setHint(Component.literal("Coordinates")));
        assertEquals("", filter.getValue());
        assertTrue(filter.isMouseOver(8, 42));
    }

    @Test
    void unboundSlotsAreHiddenAndCannotEnterDrawing() {
        var layout = MapTargetLayout.of(480, 250, false);
        for (boolean catalog : new boolean[]{false, true}) {
            var row = new FinderRowButton(null, null, layout, 0, catalog, ignored -> fail("Unbound row activated"));
            assertFalse(row.isVisible());
            assertFalse(row.active);
            // A direct drawing call also fails closed before touching graphics or font.
            assertDoesNotThrow(() -> row.extractContents(null));
            var place = catalog ? null : new MapTargetState.Place("Example", "example", 0, 64, 0, false);
            assertDoesNotThrow(() -> row.bind(0, (short) 1, 0, "Example", "minecraft:example",
                    Component.literal("Example"), place, layout.columns(false, false, false), 0, -1, -1, -1, false));
            assertFalse(row.isVisible(), "The screen publishes only after binding completes");
            assertFalse(row.active);
        }
    }
    @Test
    void partiallyVisibleRowOnlyRespondsInsideTheViewport() {
        var layout = MapTargetLayout.of(480, 250, false);
        for (boolean catalog : new boolean[]{true, false}) {
            var row = new FinderRowButton(null, null, layout, 0, catalog, ignored -> fail("Unexpected activation"));
            var area = layout.viewport(catalog);
            row.bind(0, (short) 1, 0, "Example", "minecraft:example", Component.literal("Example"),
                    null, layout.columns(false, false, false), 0, -1, -1, -1, false);
            row.setVisible(true);
            row.active = true;
            row.setY(area.slotY(0, 5));
            int x = row.getX() + 2;
            assertFalse(row.isMouseOver(x, area.top() - 1));
            // A visible hit uses the same rectangle before vanilla checks the input device.
            assertTrue(row.areCoordinatesInRectangle(x, area.top()));
            row.setY(area.bottom() - 3);
            assertTrue(row.areCoordinatesInRectangle(x, area.bottom() - 1));
            assertFalse(row.isMouseOver(x, area.bottom()));
            row.setVisible(false);
            assertFalse(row.isMouseOver(x, area.bottom() - 1));
        }
    }
}
