package caeruleusTait.world.preview.compat.temperaturebands;

import net.fabricmc.loader.api.FabricLoader;

public final class TemperatureBandsMixinPlugin extends TemperatureBandsCompatibilityPlugin {
    @Override
    protected String installedVersion() {
        return FabricLoader.getInstance().getModContainer(MOD_ID)
                .map(container -> container.getMetadata().getVersion().getFriendlyString())
                .orElse(null);
    }
}
