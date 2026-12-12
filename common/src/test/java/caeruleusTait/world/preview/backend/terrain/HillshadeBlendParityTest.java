package caeruleusTait.world.preview.backend.terrain;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class HillshadeBlendParityTest {
    @Test
    void lookupMatchesEveryShadeChannelAndAlpha() {
        for (int shade = 0; shade < 256; shade++) {
            for (int channel = 0; channel < 256; channel++) {
                final int color = (channel << 24) | (channel << 16)
                        | (((channel + 67) & 255) << 8) | ((channel + 151) & 255);
                final int expected = scalar(color, shade);
                final int actual = HillshadeRenderer.applyShade(color, (byte) shade);
                if (expected != actual) {
                    assertEquals(expected, actual, "shade=" + shade + ", channel=" + channel);
                }
            }
        }
    }

    private static int scalar(int color, int shade) {
        final float factor = shade / 128f;
        int result = color & 0xFF000000;
        for (int shift = 0; shift <= 16; shift += 8) {
            int channel = (color >>> shift) & 255;
            channel = factor > 1f
                    ? Math.min(255, (int) (channel + (255 - channel) * ((factor - 1f) * 0.3f)))
                    : (int) (channel * factor);
            result |= channel << shift;
        }
        return result;
    }
}
