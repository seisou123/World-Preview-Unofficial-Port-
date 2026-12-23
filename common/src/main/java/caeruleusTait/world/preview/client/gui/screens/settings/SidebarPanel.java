package caeruleusTait.world.preview.client.gui.screens.settings;

import caeruleusTait.world.preview.domain.ui.PageCategory;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.network.chat.Component;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** Left navigation for settings; the screen owns selection in both layouts. */
final class SidebarPanel {
    private final SettingsLayout.Rect bounds;
    private final Map<PageCategory, Button> buttons = new LinkedHashMap<>();

    SidebarPanel(SettingsLayout.Rect bounds, List<PageCategory> categories, Consumer<PageCategory> onSelect) {
        this.bounds = bounds;
        int y = bounds.y();
        for (PageCategory category : categories) {
            Button button = Button.builder(title(category), b -> onSelect.accept(category))
                    .bounds(bounds.x() + 4, y, bounds.width() - 4, SettingsTheme.CATEGORY_HEIGHT - 2)
                    .build();
            buttons.put(category, button);
            y += SettingsTheme.CATEGORY_HEIGHT;
        }
    }

    static Component title(PageCategory category) {
        return Component.translatable(switch (category) {
            case GENERAL -> "world_preview.settings.general.title";
            case WORLD -> "world_preview.settings.world.title";
            case MAP_STYLE -> "world_preview.settings.map_style.title";
            case HEIGHTMAP -> "world_preview.settings.heightmap.title";
            case RESOLUTION -> "world_preview.settings.sample.title";
            case CACHE -> "world_preview.settings.cache.title";
        });
    }

    void renderBackground(GuiGraphicsExtractor graphics, PageCategory selection) {
        graphics.fill(bounds.x(), bounds.y(), bounds.right(), bounds.bottom(), SettingsTheme.SIDEBAR_BG);
        Button selected = buttons.get(selection);
        if (selected != null) {
            graphics.fill(bounds.x(), selected.getY(), selected.getX(),
                    selected.getY() + selected.getHeight(), SettingsTheme.PRIMARY);
        }
    }

    Collection<Button> buttons() {
        return buttons.values();
    }
}
