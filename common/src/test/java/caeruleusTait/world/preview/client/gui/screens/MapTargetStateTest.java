package caeruleusTait.world.preview.client.gui.screens;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;

class MapTargetStateTest {
    @Test
    void filteringSitesKeepsTheFlatnessOrderWhileOrdinaryTargetsStayNearestFirst() {
        var near = new MapTargetState.Place("Plains", "minecraft:plains", 8, 64, 8, false);
        var flat = new MapTargetState.Place("Plains", "minecraft:plains", -120, 72, 8, false);
        var ranked = List.of(flat, near);
        assertEquals(ranked, MapTargetState.filtered(ranked, "PLAINS"));
        assertEquals(List.of(flat), MapTargetState.filtered(ranked, "-120 72"));
        assertEquals(List.of(near, flat), MapTargetState.sorted(ranked, 0, 0, ""));
    }

    private static MapTargetState.Context context(Object storage, long epoch, long seed, String dimension, String fingerprint) {
        return new MapTargetState.Context(storage, epoch, seed, dimension, fingerprint);
    }

    @Test void newSearchRejectsPreviousCompletion() {
        var state = new MapTargetState();
        var ctx = context(new Object(), 1, 2, "minecraft:overworld", "data");
        long first = state.cancel();
        assertTrue(state.accepts(first, ctx, ctx));
        long second = state.cancel();
        assertFalse(state.accepts(first, ctx, ctx));
        assertTrue(state.accepts(second, ctx, ctx));
    }

    @Test void closeRejectsQueuedCallbackAndSaveLineage() {
        var state = new MapTargetState();
        var ctx = context(new Object(), 1, 2, "minecraft:overworld", "data");
        long ticket = state.cancel();
        state.cancel();
        assertFalse(state.current(ticket));
        assertFalse(state.accepts(ticket, ctx, ctx));
    }

    @Test void everyContextChangeInvalidatesResult() {
        Object storage = new Object();
        var ctx = context(storage, 1, 2, "minecraft:overworld", "data");
        assertFalse(ctx.matches(null));
        assertFalse(ctx.matches(context(new Object(), 1, 2, "minecraft:overworld", "data")));
        assertFalse(ctx.matches(context(storage, 2, 2, "minecraft:overworld", "data")));
        assertFalse(ctx.matches(context(storage, 1, 3, "minecraft:overworld", "data")));
        assertFalse(ctx.matches(context(storage, 1, 2, "minecraft:the_nether", "data")));
        assertFalse(ctx.matches(context(storage, 1, 2, "minecraft:overworld", "other pack")));
    }

    @Test void namesAndFullNamespacedIdsAreCaseInsensitive() {
        assertTrue(MapTargetState.matches("堡垒", "下界堡垒", "minecraft:fortress"));
        assertTrue(MapTargetState.matches(" MINECRAFT:FORT ", "下界堡垒", "minecraft:fortress"));
        assertFalse(MapTargetState.matches("village", "下界堡垒", "minecraft:fortress"));
        Locale old = Locale.getDefault();
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));
            assertTrue(MapTargetState.matches("MINECRAFT", "name", "minecraft:plains"));
        } finally { Locale.setDefault(old); }
    }

    @Test void distanceUsesXZNotYAndHasDeterministicTies() {
        var a = new MapTargetState.Place("a", "a", 10, 9999, 0, false);
        var b = new MapTargetState.Place("b", "b", -10, 0, 0, false);
        var c = new MapTargetState.Place("c", "c", 11, 0, 0, false);
        assertEquals(List.of(b, a, c), MapTargetState.sorted(List.of(c, a, b), 0, 0, ""));
    }

    @Test void coordinateAndWaypointIdFiltering() {
        var point = new MapTargetState.Place("Base", "unique-waypoint-id", 42, 64, -900, true);
        assertEquals(List.of(point), MapTargetState.sorted(List.of(point), 0, 0, "WAYPOINT"));
        assertEquals(List.of(point), MapTargetState.sorted(List.of(point), 0, 0, "-900"));
        assertTrue(MapTargetState.sorted(List.of(point), 0, 0, "missing").isEmpty());
    }

    @Test void coordinateExtremesDoNotOverflow() {
        var point = new MapTargetState.Place("far", "id", Integer.MAX_VALUE, 0, Integer.MAX_VALUE, false);
        assertTrue(point.distanceSquared(Integer.MIN_VALUE, Integer.MIN_VALUE) > Long.MAX_VALUE);
    }

    @Test void listScrollClampsAfterFilterAndResize() {
        assertEquals(0, MapTargetState.clampScroll(-1, 100, 5));
        assertEquals(95, MapTargetState.clampScroll(999, 100, 5));
        assertEquals(0, MapTargetState.clampScroll(95, 2, 5));
        assertEquals(0, MapTargetState.clampScroll(95, 0, 1));
        assertEquals(99, MapTargetState.clampScroll(100, 100, 0));
    }

    @Test void radiusOptionsAreExactlyTheBackendContract() {
        assertEquals(List.of(256, 512, 1024, 2048), MapTargetState.RADII);
    }

    @Test void liveTicketLosingItsMapInvalidatesRatherThanLeavingItBusy() {
        var state = new MapTargetState();
        var map = context(new Object(), 1, 2, "minecraft:overworld", "pack");
        long a = state.cancel();
        long b = state.cancel();
        assertEquals(MapTargetState.Completion.IGNORE, state.completion(a, true, map, null));
        assertEquals(MapTargetState.Completion.PUBLISH, state.completion(b, true, map, map));
        assertEquals(MapTargetState.Completion.INVALIDATE, state.completion(b, true, map, null));
        assertEquals(MapTargetState.Completion.IGNORE, state.completion(b, false, map, map));
    }

    @Test void returningToASavedRowCannotSaveItAgain() {
        var selection = new MapTargetState.Selection();
        var map = context(new Object(), 1, 2, "minecraft:overworld", "pack");
        selection.reset(map);
        var a = new MapTargetState.Place("Village", "village", 16, 78, 32, false);
        var b = new MapTargetState.Place("Village", "village", 32, 78, 32, false);
        selection.select(a);
        assertTrue(selection.canSave());
        selection.saved();
        selection.select(b);
        assertTrue(selection.canSave());
        selection.select(a);
        assertFalse(selection.canSave());
        selection.reset(map);
        assertNull(selection.current());
        selection.select(a);
        assertFalse(selection.canSave());
        selection.reset(context(new Object(), 2, 3, "minecraft:overworld", "pack"));
        selection.select(a);
        assertTrue(selection.canSave());
    }

    @Test void selectionSurvivesPagingButNotFilteringOrAWaypointSave() {
        var selection = new MapTargetState.Selection();
        var a = new MapTargetState.Place("Base", "id", 16, 78, 32, true);
        var b = new MapTargetState.Place("Village", "village", 32, 78, 32, false);
        selection.select(a);
        selection.retain(List.of(b, a));
        assertSame(a, selection.current());
        assertFalse(selection.canSave());
        selection.retain(List.of(b));
        assertNull(selection.current());
        assertFalse(selection.canSave());
    }
}
