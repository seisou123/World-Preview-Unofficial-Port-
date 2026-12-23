package caeruleusTait.world.preview.backend.terrain;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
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

    /**
     * The integer Sobel accumulation and the shared squared-gradient term must
     * reproduce the former left-to-right float evaluation bit for bit over the
     * whole unsigned-short range, including sentinels, zero rows and the image
     * borders.
     */
    @Test
    void renderMatchesTheOriginalFloatSobelEverywhere() {
        final int width = 37;
        final int height = 23;
        final Random random = new Random(0x48494C4C);
        final short[][] fields = new short[6][];
        final short[] extremes = {0, 1, 255, 256, 32767, -32768, -1, 65535 - 65536};
        for (int f = 0; f < fields.length; f++) {
            fields[f] = new short[width * height];
            for (int i = 0; i < fields[f].length; i++) {
                fields[f][i] = f == 0 ? extremes[random.nextInt(extremes.length)]
                        : f == 1 ? (short) random.nextInt()
                        : f == 2 ? (short) random.nextInt(1024)
                        : f == 3 ? 0
                        : (short) random.nextInt(Short.MAX_VALUE);
            }
            // A sentinel hole and an all-zero row, both must keep their fast path.
            fields[f][width * 7 + 5] = Short.MIN_VALUE;
            if (f == 4) {
                Arrays.fill(fields[f], width * 3, width * 4, (short) 0);
            }
        }
        final float[][] params = {
                {315f, 45f, 0.3f, 1f, 0.5f, 1f},
                {0f, 20f, 0f, 3f, 1f, 4f},
                {180f, 80f, 1f, 0.5f, 0.2f, 8f},
                {47f, 5f, 0.75f, 12f, 0.9f, 4f},
        };
        for (float[] p : params) {
            for (boolean toneMap : new boolean[]{true, false}) {
                final HillshadeRenderer renderer = new HillshadeRenderer(
                        p[0], p[1], p[2], p[3], p[4], toneMap);
                final float blockScale = p[5];
                for (short[] field : fields) {
                    final short[] copy = field.clone();
                    final byte[] actual = renderer.render(field, width, height, blockScale, new byte[width * height]);
                    assertArrayEquals(copy, field, "height field must stay read-only");
                    final byte[] expected = reference(field, width, height, blockScale,
                            p[0], p[1], p[2], p[3], p[4], toneMap);
                    assertArrayEquals(expected, actual,
                            "render changed with azimuth=" + p[0] + ", toneMap=" + toneMap);
                }
            }
        }
    }

    /** Faithful copy of the original per-pixel float implementation. */
    private static byte[] reference(short[] heights, int width, int height, float blockScale,
                                    float azimuthDegrees, float altitudeDegrees, float ambient,
                                    float verticalExaggeration, float slopeWeight, boolean toneMap) {
        final float azimuthRad = (float) Math.toRadians(azimuthDegrees);
        final float altitudeRad = (float) Math.toRadians(altitudeDegrees);
        final float amb = Math.max(0f, Math.min(1f, ambient));
        final float exaggeration = Math.max(0.1f, verticalExaggeration);
        final float weight = Math.max(0f, Math.min(1f, slopeWeight));
        final float horiz = (float) Math.cos(altitudeRad);
        final float lightX = horiz * (float) Math.sin(azimuthRad);
        final float lightY = (float) Math.sin(altitudeRad);
        final float lightZ = -horiz * (float) Math.cos(azimuthRad);
        final float gradScale = exaggeration / (8f * blockScale);
        float flat = amb + (1f - amb) * lightY;
        if (toneMap) {
            flat = flat / (flat + 0.15f);
        }
        final int flatVal = powLut(Math.min(255, (int) (flat * 255f)));
        final byte[] result = new byte[width * height];
        for (int y = 0; y < height; y++) {
            final int row0 = (y > 0 ? y - 1 : 0) * width;
            final int row2 = (y < height - 1 ? y + 1 : height - 1) * width;
            final int row1 = y * width;
            for (int x = 0; x < width; x++) {
                final int xm1 = x > 0 ? x - 1 : 0;
                final int xp1 = x < width - 1 ? x + 1 : width - 1;
                final short s00 = heights[row0 + xm1];
                final short s10 = heights[row0 + x];
                final short s20 = heights[row0 + xp1];
                final short s01 = heights[row1 + xm1];
                final short s21 = heights[row1 + xp1];
                final short s02 = heights[row2 + xm1];
                final short s12 = heights[row2 + x];
                final short s22 = heights[row2 + xp1];
                final int idx = row1 + x;
                if ((s00 | s10 | s20 | s01 | s21 | s02 | s12 | s22) < 0) {
                    result[idx] = (byte) flatVal;
                    continue;
                }
                final int r00 = s00 & 0xFFFF;
                final int r10 = s10 & 0xFFFF;
                final int r20 = s20 & 0xFFFF;
                final int r01 = s01 & 0xFFFF;
                final int r21 = s21 & 0xFFFF;
                final int r02 = s02 & 0xFFFF;
                final int r12 = s12 & 0xFFFF;
                final int r22 = s22 & 0xFFFF;
                if ((r00 | r10 | r20 | r01 | r21 | r02 | r12 | r22) == 0) {
                    result[idx] = (byte) flatVal;
                    continue;
                }
                final float dzdx = gradScale * (-r00 + r20 - 2f * r01 + 2f * r21 - r02 + r22);
                final float dzdz = gradScale * (-r00 - 2f * r10 - r20 + r02 + 2f * r12 + r22);
                final float nx = -dzdx;
                final float nz = -dzdz;
                final float invLen = fastInvSqrtRef(nx * nx + 1f + nz * nz);
                final float diffuse = Math.max(0f, (nx * lightX + lightY + nz * lightZ) * invLen);
                final float slope = (float) Math.sqrt(dzdx * dzdx + dzdz * dzdz);
                final float slopeFactor = 1f - weight * Math.min(1f, slope * 0.3f);
                float intensity = amb + (1f - amb) * diffuse * slopeFactor;
                if (toneMap) {
                    intensity = intensity / (intensity + 0.15f);
                }
                result[idx] = (byte) powLut(Math.min(255, (int) (intensity * 255f)));
            }
        }
        return result;
    }

    private static int powLut(int i) {
        return (byte) (int) (Math.pow(i / 255.0, 0.8) * 255.0) & 0xFF;
    }

    private static float fastInvSqrtRef(float x) {
        final float halfX = 0.5f * x;
        int i = Float.floatToIntBits(x);
        i = 0x5f3759df - (i >> 1);
        float y = Float.intBitsToFloat(i);
        y = y * (1.5f - halfX * y * y);
        return y;
    }
}
