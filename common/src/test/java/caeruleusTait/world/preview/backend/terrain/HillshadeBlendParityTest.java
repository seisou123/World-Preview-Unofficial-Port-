package caeruleusTait.world.preview.backend.terrain;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;

/** The byte tables must retain every float truncation of the original curves. */
class HillshadeBlendParityTest {
    @Test
    void lookupMatchesEveryChannelAndShadeForEveryNeutralBrightness() {
        for (int neutral = 0; neutral <= 256; neutral++) {
            checkLookup(neutral, false);
            checkLookup(neutral, true);
        }
    }

    @Test
    void lookupRetainsNeutralClampingOutsideTheBrightnessRange() {
        for (int neutral : new int[]{Integer.MIN_VALUE, -1, 511, 65_536, Integer.MAX_VALUE}) {
            checkLookup(neutral, false);
            checkLookup(neutral, true);
        }
    }

    @Test
    void defaultBlendMatchesEveryChannelShadeAndAlpha() {
        for (int shade = 0; shade < 256; shade++) {
            for (int channel = 0; channel < 256; channel++) {
                final int color = testColor(channel);
                final int expected = scalar(color, shade, 128, false);
                final int actual = HillshadeRenderer.applyShade(color, (byte) shade);
                if (expected != actual) {
                    fail("default blend changed at shade=" + shade + ", channel=" + channel);
                }
            }
        }
    }

    @Test
    void lookupKeepsTheTwoHighlightTruncationsDistinct() {
        // The legacy curve casts after adding the base channel; the symmetric
        // one casts the increment first. Float rounding can make those differ.
        assertEquals(0x7FA2A2A2,
                new HillshadeRenderer.ShadeLut(179, false).apply(0x7FA2A2A2, (byte) 179));
        for (boolean symmetric : new boolean[]{false, true}) {
            HillshadeRenderer.ShadeLut table = new HillshadeRenderer.ShadeLut(211, symmetric);
            for (int shade = 212; shade < 256; shade++) {
                for (int channel = 0; channel < 256; channel++) {
                    final int color = channel * 0x010101;
                    assertEquals(scalar(color, shade, 211, symmetric), table.apply(color, (byte) shade));
                }
            }
        }
    }

    private static void checkLookup(int neutral, boolean symmetric) {
        HillshadeRenderer.ShadeLut table = new HillshadeRenderer.ShadeLut(neutral, symmetric);
        for (int shade = 0; shade < 256; shade++) {
            for (int channel = 0; channel < 256; channel++) {
                final int color = testColor(channel);
                final int expected = scalar(color, shade, neutral, symmetric);
                final int actual = table.apply(color, (byte) shade);
                if (expected != actual) {
                    fail("lookup changed at neutral=" + neutral + ", symmetric=" + symmetric
                            + ", shade=" + shade + ", channel=" + channel
                            + ", expected=" + Integer.toHexString(expected)
                            + ", actual=" + Integer.toHexString(actual));
                }
            }
        }
    }

    private static int testColor(int channel) {
        return (channel << 24) | (channel << 16) | (((channel + 67) & 255) << 8)
                | ((channel + 151) & 255);
    }

    /** Independent scalar reference, retaining the original operation order. */
    private static int scalar(int color, int shade, int neutral, boolean symmetric) {
        final float factor = shade / (float) Math.max(1, neutral);
        int result = color & 0xFF000000;
        for (int shift = 0; shift <= 16; shift += 8) {
            int channel = (color >>> shift) & 0xFF;
            if (factor > 1f) {
                if (symmetric) {
                    channel += (int) ((255 - channel) * Math.min(1f, factor - 1f));
                } else {
                    channel = Math.min(255, (int) (channel + (255 - channel) * ((factor - 1f) * 0.3f)));
                }
            } else {
                channel = (int) (channel * factor);
            }
            result |= channel << shift;
        }
        return result;
    }
}
