package caeruleusTait.world.preview.client.gui.screens;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class FinderScrollPanTest {
    @Test
    void subpixelStepsAccumulateAndReleaseKeepsExactPosition() {
        var pan = new FinderScrollPan();
        assertFalse(pan.begin(100, 0, 0));
        pan.set(3.25, 100);
        assertTrue(pan.begin(100, 100, 0));
        assertEquals(3.25, pan.advance(103, 100, 100), 1e-9);
        assertEquals(3.442, pan.advance(104, 116, 100), 1e-9);
        assertEquals(3.634, pan.advance(104, 132, 100), 1e-9);
        pan.end();
        assertEquals(3.634, pan.advance(1000, 3000, 100), 1e-9);
        assertTrue(pan.begin(100, 100, 3000));
        assertEquals(3.634, pan.advance(100, 3016, 100), 1e-9);
    }

    @Test
    void symmetricSpeedCapAndNoJumpAfterLongFrame() {
        var pan = new FinderScrollPan();
        pan.set(100, 300);
        assertTrue(pan.begin(100, 300, 0));
        assertEquals(148, pan.advance(10000, 10000, 300), 1e-9);
        assertEquals(100, pan.advance(-10000, 10100, 300), 1e-9);
        assertEquals(100, pan.advance(100, 10000, 300), 1e-9);
    }

    @Test
    void clampsBothEndsAndStopsIfFilteringRemovesOverflow() {
        var pan = new FinderScrollPan();
        assertTrue(pan.begin(100, 40, 0));
        assertEquals(40, pan.advance(200, 100, 40), 1e-9);
        assertEquals(40, pan.advance(200, 200, 40), 1e-9);
        assertEquals(0, pan.advance(0, 300, 40), 1e-9);
        assertEquals(0, pan.advance(200, 400, 0), 1e-9);
        assertFalse(pan.moving());
    }

    @Test
    void wheelGlidesAndMiddleButtonTakesOverWithoutSnapping() {
        var pan = new FinderScrollPan();
        pan.set(4.25, 300);
        pan.wheel(26, 300, 0);
        double part = pan.advance(100, 16, 300);
        assertTrue(part > 4.25 && part < 30.25);
        pan.wheel(26, 300, 16);
        assertEquals(part, pan.position(), 1e-9);
        double next = pan.advance(100, 32, 300);
        assertTrue(next > part && next < 56.25);
        assertTrue(pan.begin(100, 300, 32));
        assertEquals(next, pan.advance(100, 48, 300), 1e-9);
        pan.end();
        pan.wheel(26, 300, 48);
        for (int i = 1; i <= 20; i++) pan.advance(100, 48 + 100L * i, 300);
        assertEquals(next + 26, pan.position(), 1e-9);
        assertFalse(pan.moving());
    }
}
