// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.mixin.client;

import caeruleusTait.world.preview.client.gui.screens.PreviewTab;
import net.minecraft.client.gui.components.tabs.Tab;
import net.minecraft.client.gui.components.tabs.TabManager;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(TabManager.class)
public abstract class TabManagerMixin {

    @Shadow public abstract @Nullable Tab getCurrentTab();

    @Inject(method = "setCurrentTab(Lnet/minecraft/client/gui/components/tabs/Tab;ZZ)V", at = @At("HEAD"))
    private void onTabChange(Tab tab, boolean playSound, boolean addWidget, CallbackInfo ci) {
        if (tab == getCurrentTab()) {
            return;
        }
        if (tab instanceof PreviewTab previewTab) {
            if (!previewTab.mainScreenWidget().isCacheLoading()) {
                previewTab.mainScreenWidget().start();
            }
        } else if (getCurrentTab() instanceof PreviewTab previewTab) {
            previewTab.mainScreenWidget().stop();
        }
    }

}
