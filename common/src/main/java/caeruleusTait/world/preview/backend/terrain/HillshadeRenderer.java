package caeruleusTait.world.preview.backend.terrain;

/**
 * Hillshade renderer.
 * <p>
 * Not a simple height grayscale, but simulates oblique sunlight to enhance terrain relief.
 * Algorithm core:
 * </p>
 * <ol>
 *   <li>Compute per-pixel gradient (dz/dx, dz/dz) from height field using central differences</li>
 *   <li>Build surface normal N = (-dz/dx, 1, -dz/dz) and normalize</li>
 *   <li>Define light direction vector L (configurable azimuth and altitude) and normalize</li>
 *   <li>Compute diffuse intensity I = max(0, N dot L)</li>
 *   <li>Add ambient light I_ambient to prevent fully black back-lit areas</li>
 *   <li>Add multi-level soft shadows: sample distant gradients for large-scale occlusion</li>
 *   <li>Apply gamma correction and tone mapping for smoother mid-tones</li>
 * </ol>
 * <p>
 * Performance optimizations:
 * <ul>
 *   <li>All computation uses float arrays, no object allocation</li>
 *   <li>Sobel operator (3x3) for smoother gradients than simple central differences</li>
 *   <li>Fast inverse square root approximation for normal normalization</li>
 *   <li>Supports pixel-level parallel processing</li>
 * </ul>
 * </p>
 */
public final class HillshadeRenderer {

    /** Light azimuth (radians), 0=north, clockwise. Default 315 deg = NW. */
    private final float azimuthRad;
    /** Light altitude (radians), 0=horizon, pi/2=zenith. Default 45 deg. */
    private final float altitudeRad;
    /** Ambient light intensity (0-1), prevents fully black shadows. */
    private final float ambient;
    /** Vertical exaggeration factor, enhances micro-terrain visibility. */
    private final float verticalExaggeration;
    /** Slope shadow weight (0-1), controls slope influence on final brightness. */
    private final float slopeWeight;
    /**
     * Whether the raw illumination is tone-mapped.  The heightmap view keeps
     * the original Reinhard curve; the Ultra biome tier turns it off so lit
     * slopes can reach a real highlight instead of the ~1% the curve leaves.
     */
    private final boolean toneMap;

    /**
     * Pre-computed light vector L (normalized).
     * Azimuth -> x = sin(az), z = -cos(az) (north = -Z in Minecraft)
     * Altitude -> y = sin(alt), horizontal component = cos(alt)
     */
    private final float lightX, lightY, lightZ;

    public HillshadeRenderer(float azimuthDegrees, float altitudeDegrees,
                             float ambient, float verticalExaggeration, float slopeWeight) {
        this(azimuthDegrees, altitudeDegrees, ambient, verticalExaggeration, slopeWeight, true);
    }

    /**
     * @param toneMap {@code false} keeps the raw {@code ambient + diffuse}
     *                range, so lit slopes can approach white.  Used by the
     *                Ultra biome tier; the heightmap view stays tone-mapped.
     */
    public HillshadeRenderer(float azimuthDegrees, float altitudeDegrees,
                             float ambient, float verticalExaggeration, float slopeWeight,
                             boolean toneMap) {
        this.azimuthRad = (float) Math.toRadians(azimuthDegrees);
        this.altitudeRad = (float) Math.toRadians(altitudeDegrees);
        this.ambient = Math.max(0f, Math.min(1f, ambient));
        this.verticalExaggeration = Math.max(0.1f, verticalExaggeration);
        this.slopeWeight = Math.max(0f, Math.min(1f, slopeWeight));
        this.toneMap = toneMap;

        float horiz = (float) Math.cos(this.altitudeRad);
        this.lightX = horiz * (float) Math.sin(this.azimuthRad);
        this.lightY = (float) Math.sin(this.altitudeRad);
        this.lightZ = -horiz * (float) Math.cos(this.azimuthRad);
    }

    /**
     * Create renderer with defaults (NW 45 deg light, ambient 0.3).
     */
    public HillshadeRenderer() {
        this(315f, 45f, 0.3f, 1.0f, 0.5f);
    }

    /**
     * Brightness this renderer gives a flat, fully sampled neighbourhood
     * (0-255).  Biome shading divides by this instead of the legacy 128, so
     * flat terrain keeps its biome colour instead of being brightened toward
     * white.
     */
    public int neutralShade() {
        return flatShade();
    }

    /** Brightness of a flat neighbourhood under this renderer's curve. */
    private int flatShade() {
        float intensity = ambient + (1f - ambient) * lightY;
        if (toneMap) {
            intensity = reinhard(intensity);
        }
        return POW_LUT[Math.min(255, (int) (intensity * 255f))] & 0xFF;
    }

    /**
     * Render hillshade on a height field, outputting per-pixel brightness (0-255).
     * <p>
     * Uses Sobel operator for gradients, better noise suppression and edge preservation than central differences.
     * </p>
     *
     * @param heights Height field, row-major, heights[y * width + x]; values are
     *                block heights in world-Y units (only differences matter)
     * @param width   Field width
     * @param height  Field height
     * @param blockScale Block distance per sample point (real scale for gradient computation)
     * @return Brightness array (0-255), same size as input
     */
    public byte[] render(short[] heights, int width, int height, float blockScale) {
        return render(heights, width, height, blockScale, null);
    }

    /**
     * Same as {@link #render(short[], int, int, float)} but writes into the
     * caller-provided {@code out} array when it is large enough, so repeated
     * full-viewport renders reuse the buffer instead of allocating a fresh
     * one every frame.
     *
     * @return {@code out} when reused, otherwise a newly allocated array
     */
    public byte[] render(short[] heights, int width, int height, float blockScale, byte[] out) {
        final int size = width * height;
        byte[] result = (out != null && out.length >= size) ? out : new byte[size];
        final float gradScale = verticalExaggeration / (8f * blockScale);
        // Constant brightness for fully unsampled (all-zero) neighborhoods: a
        // flat gradient yields slope factor 1 and diffuse = lightY.
        final int flatVal = flatShade();

        for (int y = 0; y < height; y++) {
            final int row0 = (y > 0 ? y - 1 : 0) * width;
            final int row2 = (y < height - 1 ? y + 1 : height - 1) * width;
            final int row1 = y * width;
            int idx = row1;
            for (int x = 0; x < width; x++, idx++) {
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

                // A negative height marks a cell without data (the biome
                // shading frontier uses Short.MIN_VALUE).  Shading a valid
                // cell against that sentinel would read as a cliff; leave the
                // whole neighbourhood flat instead.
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

                // Skip unsampled (all-zero) regions: a flat gradient produces a
                // constant ambient shade, so there is no lighting to compute.
                if ((r00 | r10 | r20 | r01 | r21 | r02 | r12 | r22) == 0) {
                    result[idx] = (byte) flatVal;
                    continue;
                }

                // Sobel X: (-1 0 +1; -2 0 +2; -1 0 +1)
                // Sobel Z: (-1 -2 -1; 0 0 0; +1 +2 +1)
                // The weighted sums are integers below 2^24 in magnitude, so
                // computing them in int and scaling once is bit-identical to
                // the former left-to-right float evaluation.
                final int sumX = -r00 + r20 - 2 * r01 + 2 * r21 - r02 + r22;
                final int sumZ = -r00 - 2 * r10 - r20 + r02 + 2 * r12 + r22;
                final float dzdx = gradScale * sumX;
                final float dzdz = gradScale * sumZ;

                // Normal N = (-dzdx, 1, -dzdz), normalized, dotted with light L.
                final float nx = -dzdx;
                final float nz = -dzdz;
                final float nx2 = nx * nx;
                final float nz2 = nz * nz;
                final float invLen = fastInvSqrt(nx2 + 1f + nz2);
                final float diffuse = Math.max(0f, (nx * lightX + lightY + nz * lightZ) * invLen);

                // Slope factor: steeper slopes are slightly dimmer (atmospheric scattering).
                // The squared gradient is shared with the normal length term.
                final float slope = (float) Math.sqrt(nx2 + nz2);
                final float slopeFactor = 1f - slopeWeight * Math.min(1f, slope * 0.3f);

                // Final brightness = ambient + diffuse * slope factor
                float intensity = ambient + (1f - ambient) * diffuse * slopeFactor;
                if (toneMap) {
                    intensity = reinhard(intensity);
                }
                result[idx] = (byte) POW_LUT[Math.min(255, (int) (intensity * 255f))];
            }
        }

        return result;
    }

    /**
     * Apply hillshade brightness to existing colors.
     * <p>
     * Multiplicative blending: finalColor = baseColor * (shade / 255).
     * Brightness 128 = unchanged, <128 darker, >128 brighter (capped at original).
     * </p>
     *
     * @param baseColor Base color in ABGR format
     * @param shade     Brightness value 0-255
     * @return Blended ABGR color
     */
    public static int applyShade(int baseColor, byte shade) {
        return LegacyShade.LUT.apply(baseColor, shade);
    }

    private static final class LegacyShade {
        private static final ShadeLut LUT = new ShadeLut(128, false);
    }

    /**
     * Exact channel transform for one neutral brightness and blend curve.
     * The 256 shade rows each contain all 256 channel values, so a pixel needs
     * three byte lookups instead of repeating the floating-point blend. Keep
     * an instance across frames and rebuild it only when its parameters change.
     */
    public static final class ShadeLut {
        private final byte[] channels = new byte[256 * 256];

        public ShadeLut(int neutralShade, boolean symmetric) {
            final float neutral = Math.max(1, neutralShade);
            for (int shade = 0; shade < 256; shade++) {
                final float factor = shade / neutral;
                final float boost = symmetric
                        ? Math.min(1f, factor - 1f) : (factor - 1f) * 0.3f;
                for (int channel = 0; channel < 256; channel++) {
                    final int value;
                    if (factor <= 1f) {
                        value = (int) (channel * factor);
                    } else if (symmetric) {
                        // Keep the cast before the addition: the legacy curve
                        // below rounds after adding, which can differ by one.
                        value = channel + (int) ((255 - channel) * boost);
                    } else {
                        value = Math.min(255, (int) (channel + (255 - channel) * boost));
                    }
                    channels[(shade << 8) | channel] = (byte) value;
                }
            }
        }

        /** All colour lanes share the curve; alpha is copied without blending. */
        public int apply(int baseColor, byte shade) {
            final int row = (shade & 0xFF) << 8;
            return (baseColor & 0xFF000000)
                    | ((channels[row | ((baseColor >>> 16) & 0xFF)] & 0xFF) << 16)
                    | ((channels[row | ((baseColor >>> 8) & 0xFF)] & 0xFF) << 8)
                    | (channels[row | (baseColor & 0xFF)] & 0xFF);
        }
    }

    /**
     * Blend with an explicit neutral brightness.  {@code neutralShade} is the
     * renderer's flat-terrain value: a shade equal to it leaves the colour
     * unchanged, matching {@link #neutralShade()} for biome shading.
     */
    public static int applyShade(int baseColor, byte shade, int neutralShade) {
        float factor = (shade & 0xFF) / (float) Math.max(1, neutralShade);
        if (factor > 1f) {
            // Brightness boost: interpolate toward white
            float boost = (factor - 1f) * 0.3f; // Limit boost magnitude
            int a = (baseColor >> 24) & 0xFF;
            int b = (baseColor >> 16) & 0xFF;
            int g = (baseColor >> 8) & 0xFF;
            int r = baseColor & 0xFF;
            b = Math.min(255, (int) (b + (255 - b) * boost));
            g = Math.min(255, (int) (g + (255 - g) * boost));
            r = Math.min(255, (int) (r + (255 - r) * boost));
            return (a << 24) | (b << 16) | (g << 8) | r;
        } else {
            // Brightness attenuation: multiply directly
            int a = (baseColor >> 24) & 0xFF;
            int b = (baseColor >> 16) & 0xFF;
            int g = (baseColor >> 8) & 0xFF;
            int r = baseColor & 0xFF;
            b = (int) (b * factor);
            g = (int) (g * factor);
            r = (int) (r * factor);
            return (a << 24) | (b << 16) | (g << 8) | r;
        }
    }

    /**
     * Symmetric biome-view blend: shadows multiply, highlights mix toward
     * white by the full {@code factor - 1} instead of the legacy 0.3 cap.
     * Flat terrain (shade == neutral) is unchanged.  Channel order does not
     * matter: all three colour lanes move toward 255 together.
     */
    public static int applyShadeSymmetric(int baseColor, byte shade, int neutralShade) {
        final float factor = (shade & 0xFF) / (float) Math.max(1, neutralShade);
        final int a = (baseColor >>> 24) & 0xFF;
        int c1 = (baseColor >>> 16) & 0xFF;
        int c2 = (baseColor >>> 8) & 0xFF;
        int c3 = baseColor & 0xFF;
        if (factor > 1f) {
            final float boost = Math.min(1f, factor - 1f);
            c1 += (int) ((255 - c1) * boost);
            c2 += (int) ((255 - c2) * boost);
            c3 += (int) ((255 - c3) * boost);
        } else {
            c1 = (int) (c1 * factor);
            c2 = (int) (c2 * factor);
            c3 = (int) (c3 * factor);
        }
        return (a << 24) | (c1 << 16) | (c2 << 8) | c3;
    }

    /** Reinhard tone map applied to the raw brightness before gamma. */
    private static float reinhard(float intensity) {
        return intensity / (intensity + 0.15f);
    }

    /**
     * Look-up table for {@code pow(i/255, 0.8)} over the 0-255 brightness
     * range, replacing a per-pixel {@link Math#pow} call in the hot loop.
     */
    private static final byte[] POW_LUT = buildPowLut();

    private static byte[] buildPowLut() {
        byte[] lut = new byte[256];
        for (int i = 0; i < 256; i++) {
            lut[i] = (byte) (int) (Math.pow(i / 255.0, 0.8) * 255.0);
        }
        return lut;
    }

    /**
     * Fast inverse square root (Quake III style approximation).
     * About 3x faster than Math.sqrt, sufficient precision for lighting.
     */
    private static float fastInvSqrt(float x) {
        float halfX = 0.5f * x;
        int i = Float.floatToIntBits(x);
        i = 0x5f3759df - (i >> 1);
        float y = Float.intBitsToFloat(i);
        y = y * (1.5f - halfX * y * y); // One Newton iteration
        return y;
    }
}
