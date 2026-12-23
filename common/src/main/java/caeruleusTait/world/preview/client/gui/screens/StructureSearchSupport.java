package caeruleusTait.world.preview.client.gui.screens;

import caeruleusTait.world.preview.backend.analysis.StructurePlacementSupport;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;

public final class StructureSearchSupport {
    private StructureSearchSupport() {}
    public static StructurePlacementSupport.Result inspect(PreviewContainer container, ResourceLocation id) {
        try {
            var context = container.workManager().worldgenContext();
            if (context == null) return StructurePlacementSupport.classify(false, 0, 0);
            var access = context.registryAccess().compositeAccess();
            return StructurePlacementSupport.inspect(access.lookupOrThrow(Registries.STRUCTURE_SET), id);
        } catch (RuntimeException ex) {
            return StructurePlacementSupport.classify(false, 0, 0);
        }
    }
    public static net.minecraft.network.chat.Component message(StructurePlacementSupport.Result result) {
        return net.minecraft.network.chat.Component.translatable(switch (result.level()) {
            case SUPPORTED -> "world_preview.search.placement.supported";
            case PARTIAL -> "world_preview.search.placement.partial";
            case UNSUPPORTED -> "world_preview.search.placement.unsupported";
            case UNKNOWN -> "world_preview.search.placement.unknown";
        });
    }
}
