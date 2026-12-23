package caeruleusTait.world.preview.backend.analysis;

import caeruleusTait.world.preview.testing.MinecraftBootstrapExtension;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Exercises ID association against vanilla's real, bootstrapped worldgen registries. */
@ExtendWith(MinecraftBootstrapExtension.class)
class StructurePlacementRegistryTest {
    private static HolderLookup.RegistryLookup<StructureSet> structureSets;

    @BeforeAll
    static void bootstrapVanillaRegistries() {
        // Reuse the headless extension, including Forge post-registry NetworkHooks handling.
        // No WorldPreview singleton, client, fabricated holders or replacement registry.
        // Registry construction failures must fail this regression rather than skip it.
        structureSets = VanillaRegistries.createLookup().lookupOrThrow(Registries.STRUCTURE_SET);
    }

    @Test
    void villagePlainsUsesItsContainingRandomSpreadSet() {
        assertPlacement("minecraft:village_plains", StructurePlacementSupport.Level.SUPPORTED, 1, 0);
    }

    @Test
    void everyVillageVariantResolvesThroughTheSharedSet() {
        for (String variant : new String[] {"desert", "savanna", "snowy", "taiga"}) {
            assertPlacement("minecraft:village_" + variant, StructurePlacementSupport.Level.SUPPORTED, 1, 0);
        }
    }

    @Test
    void bothWeightedNetherEntriesResolveThroughTheSharedSet() {
        // Entry weights and multiple structures must not inflate placement counts.
        assertPlacement("minecraft:fortress", StructurePlacementSupport.Level.SUPPORTED, 1, 0);
        assertPlacement("minecraft:bastion_remnant", StructurePlacementSupport.Level.SUPPORTED, 1, 0);
    }

    @Test
    void strongholdConcentricRingsAreUnsupportedRatherThanUnknown() {
        assertPlacement("minecraft:stronghold", StructurePlacementSupport.Level.UNSUPPORTED, 0, 1);
    }

    @Test
    void structureSetIdsAreNotMistakenForStructureIds() {
        assertPlacement("minecraft:villages", StructurePlacementSupport.Level.UNKNOWN, 0, 0);
        assertPlacement("minecraft:strongholds", StructurePlacementSupport.Level.UNKNOWN, 0, 0);
    }

    @Test
    void missingIdsAndSamePathInAnotherNamespaceAreUnknown() {
        assertPlacement("minecraft:world_preview_missing_structure", StructurePlacementSupport.Level.UNKNOWN, 0, 0);
        assertPlacement("world_preview_test:village_plains", StructurePlacementSupport.Level.UNKNOWN, 0, 0);
        assertPlacement("world_preview_test:stronghold", StructurePlacementSupport.Level.UNKNOWN, 0, 0);
    }

    private static void assertPlacement(String id, StructurePlacementSupport.Level level,
                                        int supported, int unsupported) {
        // Parse a fresh ID: matching must use full identifier equality, not identity or path alone.
        assertEquals(new StructurePlacementSupport.Result(level, supported, unsupported),
                StructurePlacementSupport.inspect(structureSets, new ResourceLocation(id)), id);
    }
}
