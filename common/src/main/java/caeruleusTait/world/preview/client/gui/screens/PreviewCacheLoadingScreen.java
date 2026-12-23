// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.client.gui.screens;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

public class PreviewCacheLoadingScreen extends Screen {
    protected PreviewCacheLoadingScreen(Component component) {
        super(component);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor guiGraphicsExtractor) {
        super.extractRenderState(guiGraphicsExtractor);
        guiGraphicsExtractor.centeredText(Minecraft.getInstance().font, title, width / 2, height / 2, 0xFFFFFFFF);
    }
}
