package caeruleusTait.world.preview.compat.temperaturebands;

import net.minecraftforge.fml.loading.LoadingModList;

public final class TemperatureBandsMixinPlugin extends TemperatureBandsCompatibilityPlugin {
    @Override
    protected String installedVersion() {
        var list = LoadingModList.get();
        if (list == null) {
            return null;
        }
        var file = list.getModFileById(MOD_ID);
        if (file == null) {
            return null;
        }
        return file.getMods().stream()
                .filter(mod -> MOD_ID.equals(mod.getModId()))
                .findFirst()
                .map(mod -> mod.getVersion().toString())
                .orElse(null);
    }
}
