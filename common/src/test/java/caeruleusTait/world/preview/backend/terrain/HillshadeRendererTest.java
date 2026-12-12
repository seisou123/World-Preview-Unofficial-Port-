package caeruleusTait.world.preview.backend.terrain;

import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Directional regression tests for hillshade lighting.
 * <p>
 * Height field convention: row index = world +Z (south), so a ramp whose heights
 * rise with the row index is a north-facing slope. The documented light convention
 * is azimuth 0 = north, clockwise, default 315 = NW. If the light vector's Z
 * component is mirrored, north- and south-facing slopes swap brightness and the
 * rendered relief reads inverted (ridges as valleys).
 * </p>
 * <p>
 * Heights are short values in world-block units; ramps based above 255 pin the
 * removal of the old byte height field that flattened all high terrain.
 * </p>
 */
class HillshadeRendererTest {

    private static final int W = 64;
    private static final int H = 64;
    private static final int CENTER = (H / 2) * W + (W / 2);

    private short[] flatField() {
        short[] h = new short[W * H];
        Arrays.fill(h, (short) 128);
        return h;
    }

    /** Heights rise toward larger rows (south): the slope faces north. */
    private short[] rampRisingSouth(int base) {
        short[] h = new short[W * H];
        for (int y = 0; y < H; y++) {
            for (int x = 0; x < W; x++) {
                h[y * W + x] = (short) (base + 2 * y);
            }
        }
        return h;
    }

    /** Heights rise toward row 0 (north): the slope faces south. */
    private short[] rampRisingNorth(int base) {
        short[] h = new short[W * H];
        for (int y = 0; y < H; y++) {
            int v = base + 2 * (H - 1 - y);
            for (int x = 0; x < W; x++) {
                h[y * W + x] = (short) v;
            }
        }
        return h;
    }

    private int shadeAtCenter(HillshadeRenderer renderer, short[] field) {
        byte[] shade = renderer.render(field, W, H, 4f);
        return shade[CENTER] & 0xFF;
    }

    @Test
    void flatFieldShadesUniformly() {
        HillshadeRenderer renderer = new HillshadeRenderer(315f, 45f, 0.3f, 1.0f, 0.5f);
        byte[] shade = renderer.render(flatField(), W, H, 4f);
        int first = shade[0] & 0xFF;
        for (int i = 1; i < shade.length; i++) {
            assertTrue(Math.abs((shade[i] & 0xFF) - first) <= 1,
                    "flat field must shade uniformly, saw " + first + " vs " + (shade[i] & 0xFF));
        }
    }

    @Test
    void defaultNorthWestLightIlluminatesNorthFacingSlopes() {
        HillshadeRenderer renderer = new HillshadeRenderer();
        int northFacing = shadeAtCenter(renderer, rampRisingSouth(128));
        int southFacing = shadeAtCenter(renderer, rampRisingNorth(128));
        assertTrue(northFacing - southFacing >= 5,
                "under default NW light the north-facing slope ("
                        + northFacing + ") must be brighter than the south-facing one ("
                        + southFacing + ")");
    }

    @Test
    void azimuthZeroMeansLightFromNorth() {
        HillshadeRenderer renderer = new HillshadeRenderer(0f, 45f, 0.3f, 1.0f, 0.5f);
        int northFacing = shadeAtCenter(renderer, rampRisingSouth(128));
        int southFacing = shadeAtCenter(renderer, rampRisingNorth(128));
        assertTrue(northFacing - southFacing >= 5,
                "azimuth 0 = north light: north-facing slope (" + northFacing
                        + ") must be brighter than south-facing (" + southFacing + ")");
    }

    @Test
    void azimuth180MeansLightFromSouth() {
        HillshadeRenderer renderer = new HillshadeRenderer(180f, 45f, 0.3f, 1.0f, 0.5f);
        int northFacing = shadeAtCenter(renderer, rampRisingSouth(128));
        int southFacing = shadeAtCenter(renderer, rampRisingNorth(128));
        assertTrue(southFacing - northFacing >= 5,
                "azimuth 180 = south light: south-facing slope (" + southFacing
                        + ") must be brighter than north-facing (" + northFacing + ")");
    }

    @Test
    void reliefSurvivesAboveLegacyByteRange() {
        // Terrain between y=300 and y=426: the old byte field clamped all of it flat
        HillshadeRenderer renderer = new HillshadeRenderer(0f, 45f, 0.3f, 1.0f, 0.5f);
        int northFacing = shadeAtCenter(renderer, rampRisingSouth(300));
        int southFacing = shadeAtCenter(renderer, rampRisingNorth(300));
        assertTrue(northFacing - southFacing >= 5,
                "slopes above y=255 must still shade directionally, north-facing ("
                        + northFacing + ") vs south-facing (" + southFacing + ")");
    }

    @Test
    void neutralShadeLeavesColorUnchanged() {
        HillshadeRenderer renderer = new HillshadeRenderer();
        int color = 0xFF3366CC;
        assertEquals(color, HillshadeRenderer.applyShade(
                color, (byte) renderer.neutralShade(), renderer.neutralShade()),
                "flat terrain must keep the biome colour unchanged");
    }

    @Test
    void noDataSentinelLeavesTheNeighbourhoodFlat() {
        HillshadeRenderer renderer = new HillshadeRenderer();
        int flatShade = renderer.render(flatField(), W, H, 4f)[CENTER] & 0xFF;

        // A ridge with one missing cell: the sentinel must not be read as a
        // cliff, so every cell in its 3x3 neighbourhood stays flat.
        short[] withHole = rampRisingSouth(128);
        withHole[CENTER] = Short.MIN_VALUE;
        byte[] shade = renderer.render(withHole, W, H, 4f);
        for (int dy = -1; dy <= 1; dy++) {
            for (int dx = -1; dx <= 1; dx++) {
                int idx = CENTER + dy * W + dx;
                assertTrue(Math.abs((shade[idx] & 0xFF) - flatShade) <= 4,
                        "a cell next to the no-data sentinel must shade flat, saw "
                                + (shade[idx] & 0xFF) + " vs " + flatShade);
            }
        }
    }

    @Test
    void wideRangeRendererWidensLitShadowSpread() {
        HillshadeRenderer mapped = new HillshadeRenderer(315f, 45f, 0.3f, 1.0f, 0.5f);
        HillshadeRenderer wide = new HillshadeRenderer(315f, 45f, 0.3f, 1.0f, 0.5f, false);
        int mappedNorth = shadeAtCenter(mapped, rampRisingSouth(128));
        int mappedSouth = shadeAtCenter(mapped, rampRisingNorth(128));
        int wideNorth = shadeAtCenter(wide, rampRisingSouth(128));
        int wideSouth = shadeAtCenter(wide, rampRisingNorth(128));

        assertTrue(wideNorth - wideSouth > mappedNorth - mappedSouth,
                "removing the Reinhard curve must widen the lit/shadow spread: wide "
                        + wideNorth + "-" + wideSouth + " vs mapped "
                        + mappedNorth + "-" + mappedSouth);
    }

    @Test
    void symmetricShadeMovesLitColourTowardWhiteAndDarkensShadow() {
        HillshadeRenderer renderer = new HillshadeRenderer(315f, 45f, 0.3f, 1.0f, 0.5f, false);
        int neutral = renderer.neutralShade();
        int base = 0xFF3366CC;

        int lit = HillshadeRenderer.applyShadeSymmetric(base, (byte) 255, neutral);
        int shadow = HillshadeRenderer.applyShadeSymmetric(base, (byte) (neutral / 2), neutral);

        assertTrue((lit >>> 16 & 0xFF) > (base >>> 16 & 0xFF), "lit red lane must rise");
        assertTrue((lit >>> 8 & 0xFF) > (base >>> 8 & 0xFF), "lit green lane must rise");
        assertTrue((lit & 0xFF) > (base & 0xFF), "lit blue lane must rise");
        assertTrue((shadow >>> 16 & 0xFF) < (base >>> 16 & 0xFF), "shadow must darken");
        assertTrue((shadow & 0xFF) < (base & 0xFF), "shadow must darken every lane");
    }

    @Test
    void symmetricShadeAtNeutralKeepsColour() {
        HillshadeRenderer renderer = new HillshadeRenderer(315f, 45f, 0.3f, 1.0f, 0.5f, false);
        int base = 0xFF3366CC;
        assertEquals(base, HillshadeRenderer.applyShadeSymmetric(
                base, (byte) renderer.neutralShade(), renderer.neutralShade()),
                "flat terrain must keep the biome colour unchanged");
    }
}
