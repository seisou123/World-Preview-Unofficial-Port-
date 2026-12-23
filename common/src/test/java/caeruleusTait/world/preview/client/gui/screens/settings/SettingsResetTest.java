package caeruleusTait.world.preview.client.gui.screens.settings;

import caeruleusTait.world.preview.RenderSettings;
import caeruleusTait.world.preview.WorldPreviewConfig;
import caeruleusTait.world.preview.domain.ui.PageCategory;
import caeruleusTait.world.preview.domain.ui.PageRegistry;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tests page registration and Reset against detached drafts, without building widgets. */
class SettingsResetTest {
    private static final Map<PageCategory, Set<String>> CONFIG_FIELDS_BY_PAGE = Map.of(
            PageCategory.GENERAL, Set.of("showInPauseMenu", "showSeedSearchButton", "showAnalysisButton",
                    "scrollWheelZooms", "openAtPlayer", "showMinimap", "showCoordinates", "showPlayer",
                    "showBiomeCounts", "showControls", "hoverNoiseValues"),
            PageCategory.WORLD, Set.of("searchMinAreaPercent", "searchMaxDistance"),
            PageCategory.MAP_STYLE, Set.of("usePerNoiseTypeGradients", "noiseTerrainOverlay", "noiseIsolines",
                    "noiseIsolineBands", "enableHillshade",
                    "hillshadeAzimuth", "hillshadeAltitude", "hillshadeAmbient", "hillshadeExaggeration",
                    "enableContours", "contourInterval", "contourMinorLines"),
            PageCategory.HEIGHTMAP, Set.of("sampleHeightmap", "surfaceEstimateFill", "surfaceEstimateBiomeView",
                    "heightmapMinY", "heightmapMaxY", "onlySampleInVisualRange", "colorMap"),
            PageCategory.RESOLUTION, Set.of("buildFullVertChunk", "backgroundSampleVertChunk", "sampleStructures",
                    "sampleIntersections", "storeNoiseSamples", "numThreads", "gpuAcceleration", "dragDownsamples",
                    "enablePreload", "preloadOnlyWhenIdle", "preloadRadius", "showFrameTime", "showStatistics"),
            PageCategory.CACHE, Set.of("cachePreviewRuntime", "cacheInGame", "cacheInNew", "enableCompression"));

    private static final List<Field> CONFIG_STATE_FIELDS = Arrays.stream(WorldPreviewConfig.class.getDeclaredFields())
            .filter(field -> !Modifier.isStatic(field.getModifiers()))
            .toList();

    @Test
    void createsPagesInOrder() {
        PageRegistry pages = SettingsScreen.createPages(WorldPreviewConfig.defaults(), RenderSettings.defaults(), null, null);

        assertEquals(List.of(PageCategory.GENERAL, PageCategory.WORLD, PageCategory.MAP_STYLE,
                PageCategory.HEIGHTMAP, PageCategory.RESOLUTION, PageCategory.CACHE), pages.categories());
    }

    @ParameterizedTest
    @EnumSource(PageCategory.class)
    void resetOnlyRestoresSelectedPageFieldsOnSharedDraft(PageCategory category) throws ReflectiveOperationException {
        WorldPreviewConfig defaultConfig = WorldPreviewConfig.defaults();
        RenderSettings defaultRender = RenderSettings.defaults();
        WorldPreviewConfig liveConfig = WorldPreviewConfig.defaults();
        RenderSettings liveRender = RenderSettings.defaults();
        editConfig(liveConfig);
        editRender(liveRender);
        var liveConfigBefore = configState(liveConfig);
        var liveRenderBefore = renderState(liveRender);

        WorldPreviewConfig draftConfig = liveConfig.copy();
        RenderSettings draftRender = liveRender.copy();
        PageRegistry pages = SettingsScreen.createPages(draftConfig, draftRender, null, null);
        // copy() clamps thread count; on one CPU only a raw draft can hold a non-default value.
        if (draftConfig.numThreads() == defaultConfig.numThreads()) {
            Field threads = WorldPreviewConfig.class.getDeclaredField("numThreads");
            threads.setAccessible(true);
            threads.setInt(draftConfig, defaultConfig.numThreads() + 1);
        }
        var draftConfigBefore = configState(draftConfig);
        var draftRenderBefore = renderState(draftRender);
        var page = (AbstractSettingsPage) pages.get(category);
        assertNotNull(page, "Missing settings page for " + category);

        SettingsScreen.resetPage(page);

        assertResetState(category, CONFIG_FIELDS_BY_PAGE.get(category),
                configState(defaultConfig), draftConfigBefore, configState(draftConfig));
        Set<String> renderFields = switch (category) {
            case WORLD -> Set.of("dimension");
            case RESOLUTION -> Set.of("pixelsPerChunk", "samplerType");
            default -> Set.of();
        };
        assertResetState(category, renderFields,
                renderState(defaultRender), draftRenderBefore, renderState(draftRender));
        if (category == PageCategory.WORLD) {
            assertNull(draftRender.dimension, "Reset must leave the default dimension unset");
        }
        assertEquals(liveConfigBefore, configState(liveConfig), category + " changed live config");
        assertEquals(liveRenderBefore, renderState(liveRender), category + " changed live render settings");
    }

    private static void assertResetState(PageCategory category, Set<String> owned,
                                         Map<String, Object> defaults, Map<String, Object> before,
                                         Map<String, Object> after) {
        assertTrue(before.keySet().containsAll(owned), category + " names unknown fields: " + owned);
        before.forEach((field, oldValue) -> {
            Object defaultValue = defaults.get(field);
            assertNotEquals(defaultValue, oldValue, "Fixture did not change " + field);
            assertEquals(owned.contains(field) ? defaultValue : oldValue, after.get(field), category + ": " + field);
        });
    }

    private static void editConfig(WorldPreviewConfig config) throws IllegalAccessException {
        for (Field field : CONFIG_STATE_FIELDS) {
            field.setAccessible(true);
            Object value = field.get(config);
            Object edited;
            if (value instanceof Boolean flag) {
                edited = !flag;
            } else if (value instanceof Integer number) {
                edited = number + 1;
            } else if (value instanceof Long number) {
                edited = number + 1L;
            } else if (value instanceof Float number) {
                edited = number + 0.25f;
            } else if (value instanceof String text) {
                edited = text + "_edited";
            } else if (value instanceof List<?> list) {
                List<Object> entries = new ArrayList<>(list);
                entries.add("42");
                edited = entries;
            } else {
                throw new AssertionError("No non-default fixture for " + field.getName());
            }
            field.set(config, edited);
        }
    }

    private static Map<String, Object> configState(WorldPreviewConfig config) throws IllegalAccessException {
        Map<String, Object> state = new TreeMap<>();
        for (Field field : CONFIG_STATE_FIELDS) {
            field.setAccessible(true);
            Object value = field.get(config);
            state.put(field.getName(), value instanceof List<?> list ? List.copyOf(list) : value);
        }
        return state;
    }

    private static void editRender(RenderSettings render) {
        render.dimension = ResourceLocation.parse("minecraft:the_nether");
        render.setPixelsPerChunk(2);
        render.samplerType = RenderSettings.SamplerType.SINGLE;
        render.setCenter(new BlockPos(100, 70, 200));
        render.centerInitialized = true;
        render.hideAllStructures = true;
        render.mode = RenderSettings.RenderMode.HEIGHTMAP;
        render.lastNoise = RenderSettings.RenderMode.NOISE_HUMIDITY;
    }

    private static Map<String, Object> renderState(RenderSettings render) {
        Map<String, Object> state = new TreeMap<>();
        state.put("dimension", render.dimension);
        state.put("pixelsPerChunk", render.pixelsPerChunk());
        state.put("samplerType", render.samplerType);
        state.put("center", render.center());
        state.put("centerInitialized", render.centerInitialized);
        state.put("hideAllStructures", render.hideAllStructures);
        state.put("mode", render.mode);
        state.put("lastNoise", render.lastNoise);
        return state;
    }

    @Test
    void resetIsNullSafe() {
        SettingsScreen.resetPage(null);
    }

    /** The display fallback keeps a still-valid dimension and mutates nothing. */
    @Test
    void displayDimensionKeepsExplicitValueWithoutMutatingAnything() {
        RenderSettings rs = RenderSettings.defaults();
        rs.dimension = ResourceLocation.parse("minecraft:the_end");
        List<ResourceLocation> keys = List.of(
                ResourceLocation.parse("minecraft:overworld"),
                ResourceLocation.parse("minecraft:the_end"));

        ResourceLocation selected = WorldSettingsPage.displayDimension(rs.dimension, keys);

        assertEquals(ResourceLocation.parse("minecraft:the_end"), selected);
        assertEquals(ResourceLocation.parse("minecraft:the_end"), rs.dimension,
                "the display fallback must not write back into the pending settings");
    }

    /** A null (default) dimension displays the Overworld when it is a level stem. */
    @Test
    void displayDimensionPrefersOverworldForNull() {
        ResourceLocation overworld = ResourceLocation.parse("minecraft:overworld");
        // "minecraft:aaa" would be the first sorted key — the Overworld must win anyway.
        assertEquals(overworld, WorldSettingsPage.displayDimension(null,
                List.of(ResourceLocation.parse("minecraft:aaa"), overworld)));
    }

    /** Without an Overworld stem the display falls back to the first sorted key. */
    @Test
    void displayDimensionFallsBackToFirstSortedKeyWithoutOverworld() {
        assertEquals(ResourceLocation.parse("minecraft:aaa"), WorldSettingsPage.displayDimension(null,
                List.of(ResourceLocation.parse("minecraft:zzz"), ResourceLocation.parse("minecraft:aaa"))));
    }

    /** A stale dimension key (no longer among the stems) displays the fallback. */
    @Test
    void displayDimensionFallsBackWhenCurrentIsUnknown() {
        ResourceLocation overworld = ResourceLocation.parse("minecraft:overworld");

        assertEquals(overworld, WorldSettingsPage.displayDimension(
                ResourceLocation.parse("minecraft:gone"),
                List.of(overworld)));
    }
}
