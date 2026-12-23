package caeruleusTait.world.preview.backend.analysis;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;

class StructurePlacementSupportTest {
    @Test void reportsUnknownWhenActiveRegistryHasNoAssociation() {
        assertEquals(StructurePlacementSupport.Level.UNKNOWN, StructurePlacementSupport.classify(false, 0, 0).level());
    }
    @Test void reportsSupportedOnlyWhenEveryAssociatedPlacementIsScannable() {
        assertEquals(StructurePlacementSupport.Level.SUPPORTED, StructurePlacementSupport.classify(true, 2, 0).level());
    }
    @Test void reportsUnsupportedWhenNoPlacementIsScannable() {
        assertEquals(StructurePlacementSupport.Level.UNSUPPORTED, StructurePlacementSupport.classify(true, 0, 2).level());
    }
    @Test void reportsUnknownWhenAssociationHasNoPlacementMetadata() {
        assertEquals(StructurePlacementSupport.Level.UNKNOWN, StructurePlacementSupport.classify(true, 0, 0).level());
    }
    @Test void preservesMixedPlacementAsPartialSupport() {
        var result = StructurePlacementSupport.classify(true, 1, 2);
        assertEquals(StructurePlacementSupport.Level.PARTIAL, result.level());
        assertEquals(1, result.supportedPlacements());
        assertEquals(2, result.unsupportedPlacements());
    }
}
