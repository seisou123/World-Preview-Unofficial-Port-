package caeruleusTait.world.preview.backend.analysis;

import net.minecraft.core.HolderLookup;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.StructurePlacement;

import java.util.ArrayList;
import java.util.List;

/** Describes how completely seed search can probe a structure's active placement metadata. */
public final class StructurePlacementSupport {
    private StructurePlacementSupport() {}

    public enum Level { SUPPORTED, PARTIAL, UNSUPPORTED, UNKNOWN }
    public record Result(Level level, int supportedPlacements, int unsupportedPlacements) {}

    /** Classifies every active StructureSet placement associated with the structure identifier. */
    public static Result inspect(HolderLookup.RegistryLookup<StructureSet> registry, ResourceLocation structureId) {
        List<StructurePlacement> placements = new ArrayList<>();
        for (var setHolder : registry.listElements().toList()) {
            StructureSet set = setHolder.value();
            boolean associated = set.structures().stream().anyMatch(selection ->
                    selection.structure().unwrapKey().map(key -> key.location().equals(structureId)).orElse(false));
            if (associated) placements.add(set.placement());
        }
        if (placements.isEmpty()) return classify(false, 0, 0);
        int supported = 0, unsupported = 0;
        for (StructurePlacement placement : placements) {
            if (placement instanceof RandomSpreadStructurePlacement) supported++;
            else unsupported++;
        }
        return classify(true, supported, unsupported);
    }

    /** Pure decision function, exposed so the capability policy is testable without bootstrapping registries. */
    public static Result classify(boolean metadataKnown, int supported, int unsupported) {
        if (!metadataKnown || supported + unsupported == 0) return new Result(Level.UNKNOWN, supported, unsupported);
        if (unsupported == 0) return new Result(Level.SUPPORTED, supported, 0);
        if (supported == 0) return new Result(Level.UNSUPPORTED, 0, unsupported);
        return new Result(Level.PARTIAL, supported, unsupported);
    }
}
