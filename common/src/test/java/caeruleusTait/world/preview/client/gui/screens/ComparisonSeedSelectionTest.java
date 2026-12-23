package caeruleusTait.world.preview.client.gui.screens;

import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class ComparisonSeedSelectionTest {
    @Test void deduplicatesInOrderAndStopsAtEightUntilRemoved() {
        ComparisonSeedSelection state = new ComparisonSeedSelection(List.of("a", "b", "a", " "));
        for (int i = 0; i < 6; i++) assertTrue(state.add("s" + i));
        assertEquals(8, state.size());
        assertFalse(state.add("ninth"));
        assertTrue(state.remove("b"));
        assertTrue(state.add("ninth"));
        assertEquals(List.of("a", "s0", "s1", "s2", "s3", "s4", "s5", "ninth"), state.values());
        assertFalse(state.add("ninth"));
    }

    @Test void preservesExactTextAndRejectsOnlyExactDuplicatesAndBlank() {
        ComparisonSeedSelection state = new ComparisonSeedSelection(List.of(" 42 "));
        assertFalse(state.add(" 42 "));
        assertTrue(state.add("42"));
        assertFalse(state.add(null));
        assertFalse(state.add("\t"));
        assertEquals(List.of(" 42 ", "42"), state.values());
        assertEquals(42L, SeedSearchScreen.parseSeed(" 42 "));
        assertEquals(42L, SeedSearchScreen.parseSeed("42"));
    }

    @Test void pagedCandidatesExposeNinthAndTenthWithoutReaddingRemovedEntries() {
        List<String> candidates = List.of("0", "1", "2", "3", "4", "5", "6", "7", "8", "9");
        assertEquals(List.of("8", "9"), ComparisonSeedSelection.page(candidates, 2, 4));
        ComparisonSeedSelection selection = new ComparisonSeedSelection(candidates.subList(0, 8));
        assertTrue(selection.remove("0"));
        assertTrue(selection.add(ComparisonSeedSelection.page(candidates, 2, 4).get(0)));
        assertEquals("1", selection.values().get(0));
        assertEquals("8", selection.values().get(7));
    }
}
