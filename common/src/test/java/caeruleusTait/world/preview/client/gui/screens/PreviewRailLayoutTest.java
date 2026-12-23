package caeruleusTait.world.preview.client.gui.screens;

import net.minecraft.client.gui.components.Button;
import net.minecraft.network.chat.Component;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.*;

class PreviewRailLayoutTest {
    private static final int X = 2;
    private static final int FIRST_ACTION_Y = 78;
    private static final int WIDTH = 58;

    @ParameterizedTest
    @CsvSource({"true, true, 100, 122", "false, true, 78, 100",
            "true, false, 100, 100", "false, false, 78, 78"})
    void onlyVisibleActionsTakeUpRows(boolean showSeedSearch, boolean showAnalysis, int analysisY, int findY) {
        Button seedSearch = button();
        Button analysis = button();

        int nextY = PreviewContainer.layoutRailActions(X, FIRST_ACTION_Y, WIDTH, seedSearch, analysis,
                showSeedSearch, showAnalysis);

        assertButton(seedSearch, FIRST_ACTION_Y, showSeedSearch);
        assertButton(analysis, analysisY, showAnalysis);
        assertEquals(findY, nextY);
    }

    @Test
    void reEnablingSeedSearchRestoresTheOriginalRows() {
        Button seedSearch = button();
        Button analysis = button();

        assertEquals(100, PreviewContainer.layoutRailActions(X, FIRST_ACTION_Y, WIDTH, seedSearch, analysis,
                false, true));
        assertFalse(seedSearch.active);

        assertEquals(122, PreviewContainer.layoutRailActions(X, FIRST_ACTION_Y, WIDTH, seedSearch, analysis,
                true, true));
        assertButton(seedSearch, FIRST_ACTION_Y, true);
        assertButton(analysis, 100, true);
    }

    private static Button button() {
        return Button.builder(Component.empty(), ignored -> {}).bounds(0, 0, 20, 18).build();
    }

    private static void assertButton(Button button, int y, boolean visible) {
        assertEquals(X, button.getX());
        assertEquals(y, button.getY());
        assertEquals(WIDTH, button.getWidth());
        assertEquals(visible, button.isVisible());
        assertEquals(visible, button.active);
        assertEquals(visible, button.isActive());
        assertTrue(button.getRectangle().containsPoint(X + 1, y + 1));
        if (!visible) {
            // Visible widgets also consult Minecraft's last input type, unavailable headless.
            assertFalse(button.isMouseOver(X + 1, y + 1));
        }
    }
}
