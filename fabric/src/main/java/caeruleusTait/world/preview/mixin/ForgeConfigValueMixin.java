package caeruleusTait.world.preview.mixin;

import caeruleusTait.world.preview.backend.WorkManager;
import net.neoforged.neoforge.common.ModConfigSpec;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = "net.neoforged.neoforge.common.ModConfigSpec$ConfigValue", remap = false)
public abstract class ForgeConfigValueMixin<T> {
    @Shadow
    private ModConfigSpec spec;

    @Shadow
    public abstract T getDefault();

    @Inject(method = "get()Ljava/lang/Object;", at = @At("HEAD"), cancellable = true)
    private void worldPreview$defaultDuringSetup(CallbackInfoReturnable<T> cir) {
        // Dummy preview levels run mod constructor hooks before server configs load.
        // Return here so the temporary default never enters ConfigValue's cache.
        if (Boolean.TRUE.equals(WorkManager.PREVIEW_GENERATION.get())
                && spec != null && !spec.isLoaded()) {
            cir.setReturnValue(getDefault());
        }
    }
}
