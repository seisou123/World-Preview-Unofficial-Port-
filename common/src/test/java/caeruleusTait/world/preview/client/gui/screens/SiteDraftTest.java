package caeruleusTait.world.preview.client.gui.screens;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SiteDraftTest {
    @Test
    void independentTogglesKeepValuesAndSnapshotOnlyCommitsEnabledConditions() {
        var initial = new SiteOptions(8, 64, 256, "minecraft:plains", true, 1024);
        var draft = new SiteDraft(initial);

        draft.toggleEnabled(0);
        assertEquals(8, draft.value(0));
        assertFalse(draft.enabled(0));
        assertEquals(new SiteOptions(0, 64, 256, "minecraft:plains", true, 1024), draft.snapshot());

        draft.toggleEnabled(0);
        draft.setValue(1, SiteDraft.next(SiteOptions.WATER, draft.value(1)));
        assertEquals(8, draft.snapshot().relief());
        assertEquals(128, draft.snapshot().water());
        assertEquals(64, initial.water());
    }

    @Test
    void changingDisabledConditionValueDoesNotEnableItUntilExplicitlyEnabled() {
        var draft = new SiteDraft(SiteOptions.defaults(false, 512));
        draft.setConditionValue(0, 8);
        assertFalse(draft.enabled(0));
        assertEquals(0, draft.snapshot().relief());
        draft.setEnabled(0, true);
        assertEquals(8, draft.snapshot().relief());
    }

    @Test
    void filterNeverChangesSelectionAndOnlyExplicitClearRemovesIt() {
        var draft = new SiteDraft(new SiteOptions(0, 0, 0, "minecraft:plains", true, 512));
        draft.setFilterText("desert");
        assertEquals("minecraft:plains", draft.biomeKey());
        draft.clearSelection();
        assertEquals("", draft.snapshot().biomeKey());
        assertEquals("desert", draft.filterText());
    }

    @Test
    void resetRevertsAllDraftCriteriaButKeepsFilterAndRestoresIndependentDefaultValues() {
        var draft = new SiteDraft(new SiteOptions(8, 128, 512, "minecraft:desert", false, 2048));
        draft.setFilterText("savanna");
        draft.toggleEnabled(0);
        draft.setRadius(256);
        draft.reset(SiteOptions.defaults(true, 512));
        assertEquals(4, draft.value(0));
        assertTrue(draft.enabled(0));
        assertEquals(32, draft.value(1));
        assertFalse(draft.enabled(1));
        assertEquals(0, draft.snapshot().water());
        assertEquals("", draft.biomeKey());
        assertFalse(draft.nearest());
        assertEquals(512, draft.radius());
        assertEquals("savanna", draft.filterText());
    }
}
