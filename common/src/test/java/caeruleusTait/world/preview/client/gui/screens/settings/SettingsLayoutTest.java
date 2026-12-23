package caeruleusTait.world.preview.client.gui.screens.settings;

import caeruleusTait.world.preview.RenderSettings;
import caeruleusTait.world.preview.WorldPreviewConfig;
import caeruleusTait.world.preview.client.gui.screens.PreviewContainer;
import caeruleusTait.world.preview.domain.ui.PageCategory;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.network.chat.Component;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SettingsLayoutTest {
    @ParameterizedTest
    @CsvSource({"480, 250, true", "480, 180, false", "320, 180, false", "854, 480, true", "240, 220, false"})
    void navigationAndFooterLeaveAUsableContentViewport(int width, int height, boolean sidebar) {
        int categoryCount = PageCategory.values().length;
        SettingsLayout layout = SettingsLayout.of(width, height, categoryCount);
        assertEquals(sidebar, layout.sidebar());
        var panel = layout.panel();
        var navigation = layout.navigation();
        var view = layout.content();
        assertContains(new SettingsLayout.Rect(0, 0, width, height), panel);
        for (var rect : List.of(navigation, view, layout.reset(), layout.cancel(), layout.done())) {
            assertTrue(rect.hasArea());
            assertContains(panel, rect);
        }
        assertTrue(view.height() >= SettingsTheme.ROW_HEIGHT + SettingsTheme.ROW_VSPACE);
        assertTrue(navigation.y() >= panel.y() + layout.headerHeight());
        if (sidebar) {
            assertEquals(categoryCount * SettingsTheme.CATEGORY_HEIGHT, navigation.height());
            assertTrue(navigation.right() < view.x());
        } else {
            assertEquals(20, navigation.height());
            assertEquals(view.width(), navigation.width());
            assertTrue(navigation.bottom() < view.y());
        }
        assertTrue(Math.max(view.bottom(), navigation.bottom()) <= layout.reset().y());
        assertTrue(layout.reset().right() < layout.cancel().x());
        assertTrue(layout.cancel().right() < layout.done().x());
    }

    @Test
    void wideSidebarUsesTheRegisteredPagesInOrder() {
        var registry = SettingsScreen.createPages(WorldPreviewConfig.defaults(), RenderSettings.defaults(), null, null);
        var categories = registry.categories();
        assertEquals(List.of(PageCategory.GENERAL, PageCategory.WORLD, PageCategory.MAP_STYLE,
                PageCategory.HEIGHTMAP, PageCategory.RESOLUTION, PageCategory.CACHE), categories);
        var nav = SettingsLayout.of(480, 250, categories.size()).navigation();
        var sidebar = new SidebarPanel(nav, categories, ignored -> {});
        assertEquals(categories.stream().map(SidebarPanel::title).toList(),
                sidebar.buttons().stream().map(button -> button.getMessage()).toList());
        for (var button : sidebar.buttons()) {
            assertContains(nav, new SettingsLayout.Rect(button.getX(), button.getY(), button.getWidth(), button.getHeight()));
        }
    }

    @ParameterizedTest
    @CsvSource({"320, 180, true", "480, 250, false", "854, 480, false"})
    void formKeepsLabelAndControlInsideTheScrollbarGutter(int width, int height, boolean stacked) {
        var view = SettingsLayout.of(width, height, PageCategory.values().length).content();
        var area = new ScreenRectangle(view.x(), view.y(), view.width() - SettingsContentContainer.SCROLLBAR_WIDTH,
                view.height());
        var page = new ProbePage();
        int x = area.left() + SettingsTheme.CONTENT_PADDING, y = area.top();
        int controlX = page.formControlX(area, x), controlY = page.formControlY(area, x, y);
        if (stacked) {
            assertEquals(x, controlX);
            assertTrue(y + page.formLabelHeight(area, x) <= controlY);
        } else {
            assertEquals(y, controlY);
            assertTrue(x + page.formLabelWidth(area, x) < controlX);
        }
        assertTrue(controlX + page.controlWidth(area, controlX) <= area.right() - SettingsTheme.CONTENT_PADDING);
        assertTrue(controlY + 20 < y + page.formRowHeight(area, x));
    }

    private static void assertContains(SettingsLayout.Rect outer, SettingsLayout.Rect inner) {
        assertTrue(inner.x() >= outer.x() && inner.y() >= outer.y()
                && inner.right() <= outer.right() && inner.bottom() <= outer.bottom(),
                () -> inner + " outside " + outer);
    }

    private static class ProbePage extends AbstractSettingsPage {
        ProbePage() { super("test", PageCategory.GENERAL); }

        @Override
        public void build(ScreenRectangle area, PreviewContainer previewContainer) {}
    }
}
