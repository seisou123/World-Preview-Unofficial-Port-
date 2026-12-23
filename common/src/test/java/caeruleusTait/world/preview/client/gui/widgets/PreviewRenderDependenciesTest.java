package caeruleusTait.world.preview.client.gui.widgets;

import caeruleusTait.world.preview.RenderSettings;
import caeruleusTait.world.preview.WorldPreviewConfig;
import caeruleusTait.world.preview.backend.WorkManager;
import caeruleusTait.world.preview.backend.storage.PreviewSection;
import caeruleusTait.world.preview.backend.storage.PreviewStorage;
import caeruleusTait.world.preview.client.gui.PreviewDisplayDataProvider;
import caeruleusTait.world.preview.domain.preview.accuracy.ViewportMapping;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Real headless raster passes: no Minecraft instance, window, GPU or worker pool. */
class PreviewRenderDependenciesTest {
    @BeforeAll
    static void bootstrap() {
        // The peaks and valleys fallback calls NoiseRouterData directly.
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void dependencySnapshotCoversDataHeightAndStructuresButNotOtherSections() {
        Section data = new Section((short) 0);
        Section heights = new Section((short) 70);
        Section structures = new Section((short) 0);
        List<PreviewRenderEngine.RenderHelper> helpers = helpers(data, heights, structures);
        PreviewRenderEngine.DependencyVersions versions = new PreviewRenderEngine.DependencyVersions();
        assertTrue(versions.changed(helpers));
        versions.capture(helpers);
        assertFalse(versions.changed(helpers));
        new Section((short) 0).bumpWriteVersion();
        assertFalse(versions.changed(helpers));
        for (Section changed : new Section[]{data, heights, structures}) {
            changed.bumpWriteVersion();
            assertTrue(versions.changed(helpers));
            versions.capture(helpers);
            assertFalse(versions.changed(helpers));
        }
        assertTrue(versions.changed(helpers(data, new Section((short) 70), structures)),
                "section identity is part of the dependency");
    }

    @Test
    void concurrentPublicationRemainsPendingWhenTheStartSnapshotCommits() {
        Section data = new Section((short) 0);
        Section heights = new Section((short) 70);
        Section structures = new Section((short) 0);
        List<PreviewRenderEngine.RenderHelper> helpers = helpers(data, heights, structures);
        for (Section changed : new Section[]{data, heights, structures}) {
            PreviewRenderEngine.DependencyVersions pending = new PreviewRenderEngine.DependencyVersions();
            PreviewRenderEngine.DependencyVersions committed = new PreviewRenderEngine.DependencyVersions();
            pending.capture(helpers);
            changed.bumpWriteVersion();
            committed.copyFrom(pending);
            assertTrue(committed.changed(helpers), "do not record end-of-render versions");
        }
    }

    @Test
    void unchangedOrStructureOnlyPassDoesNotReadPixelsOrUploadEvenWithShading() throws Exception {
        for (int mode = 0; mode < 4; mode++) {
            try (Fixture fixture = new Fixture()) {
                if (mode == 1) {
                    fixture.host.settings.mode = RenderSettings.RenderMode.HEIGHTMAP;
                    fixture.host.config.enableHillshade = true;
                } else if (mode >= 2) {
                    fixture.host.config.biomeTerrainShading = mode == 2;
                    fixture.host.config.biomeTerrainPalette = mode == 3;
                    fixture.host.config.sampleHeightmap = true;
                }
                fixture.paint();
                assertTrue(fixture.engine.textureChanged());
                int[] expected = pixels(fixture.image);
                fixture.data.reads = 0;
                fixture.heights.reads = 0;
                assertFalse(fixture.engine.renderStateChanged());
                assertFalse(fixture.engine.visibleDependenciesChanged(fixture.helpers));
                fixture.paint();
                assertFalse(fixture.engine.textureChanged());
                fixture.structures.bumpWriteVersion();
                assertTrue(fixture.engine.visibleDependenciesChanged(fixture.helpers));
                fixture.paint();
                assertFalse(fixture.engine.textureChanged(), "structure-only mode=" + mode);
                assertEquals(0, fixture.data.reads);
                assertEquals(0, fixture.heights.reads);
                assertArrayEquals(expected, pixels(fixture.image));
            }
        }
    }

    @Test
    void heightOnlyNoiseUpdateRepaintsTheOverlay() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.host.settings.mode = RenderSettings.RenderMode.NOISE_TEMPERATURE;
            fixture.host.config.noiseTerrainOverlay = true;
            fixture.paint();
            int[] before = pixels(fixture.image);
            fixture.heights.fill((short) 20);
            assertTrue(fixture.engine.visibleDependenciesChanged(fixture.helpers));
            fixture.paint();
            assertTrue(fixture.engine.textureChanged());
            assertFalse(Arrays.equals(before, pixels(fixture.image)), "water tint must reach unchanged noise cells");
            assertFalse(fixture.engine.visibleDependenciesChanged(fixture.helpers));
        }
    }

    @Test
    void heightPublicationInsideAPaintIsReplayedWithoutAnotherGlobalWrite() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.host.settings.mode = RenderSettings.RenderMode.NOISE_TEMPERATURE;
            fixture.host.config.noiseTerrainOverlay = true;
            fixture.paint();
            fixture.data.fill((short) 1000);
            fixture.data.onRead = () -> fixture.heights.fill((short) 20);
            fixture.paint();
            assertTrue(fixture.engine.visibleDependenciesChanged(fixture.helpers));
            fixture.paint();
            assertTrue(fixture.engine.textureChanged());
            assertFalse(fixture.engine.visibleDependenciesChanged(fixture.helpers));
        }
    }

    @Test
    void viewportSettingsHighlightAndExplicitInvalidationForceFreshPixels() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.paint();
            fixture.host.settings.setCenter(new BlockPos(16, 64, 0));
            assertTrue(fixture.engine.renderStateChanged());
            fixture.paint();
            fixture.host.texWidth = 7;
            assertTrue(fixture.engine.renderStateChanged());
            fixture.host.texWidth = 8;
            fixture.host.settings.setPixelsPerChunk(8);
            assertTrue(fixture.engine.renderStateChanged());
            fixture.host.settings.setPixelsPerChunk(4);
            fixture.host.config.noiseIsolines = true;
            assertTrue(fixture.engine.renderStateChanged());
            fixture.paint();
            fixture.host.selected = 1;
            assertTrue(fixture.engine.renderStateChanged());
            fixture.paint();
            fixture.host.config.hillshadeAzimuth = 90;
            assertTrue(fixture.engine.renderStateChanged());
            fixture.paint();
            fixture.host.config.colorMap = "world_preview:changed";
            assertTrue(fixture.engine.renderStateChanged());
            fixture.paint();
            fixture.engine.invalidateRasterCache();
            assertTrue(fixture.engine.renderStateChanged());
            fixture.paint();
            assertTrue(fixture.engine.textureChanged());
        }
    }

    @Test
    void partialCountsSurviveStructurePassAndOneFullPassNormalizesThem() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.paint();
            fixture.data.fill((short) 1);
            fixture.paint();
            assertTrue(fixture.engine.partialRasterUsed());
            long[] counts = (long[]) field(fixture.engine, "workingVisibleBiomes");
            assertArrayEquals(new long[]{64, 0}, counts);
            fixture.structures.bumpWriteVersion();
            fixture.paint();
            assertTrue(fixture.engine.partialRasterUsed(), "structure pass must preserve pending final recount");
            fixture.engine.requestFullRaster();
            assertTrue(fixture.engine.renderStateChanged());
            fixture.paint();
            assertArrayEquals(new long[]{0, 64}, counts);
            assertFalse(fixture.engine.partialRasterUsed());
            assertFalse(fixture.engine.renderStateChanged());
        }
    }

    @Test
    void structureOnlyPassRefreshesCountsAndHoverWithoutAccumulatingCachedFrames() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.host.config.sampleStructures = true;
            fixture.paint();
            fixture.structures.addStructure(new PreviewSection.PreviewStruct(new BlockPos(0, 64, 0),
                    (short) 0, new BoundingBox(0, 60, 0, 4, 70, 4)));
            fixture.structures.bumpWriteVersion();
            fixture.engine.captureRenderDependencies(fixture.helpers);
            fixture.engine.beginRaster(fixture.helpers);
            fixture.engine.updateTexture(fixture.helpers);
            fixture.engine.renderStructures(fixture.helpers, null, true);
            fixture.engine.finishRaster();
            fixture.engine.biomesChanged();
            assertFalse(fixture.engine.textureChanged());
            assertEquals(1, fixture.engine.visibleStructures().get((short) 0));
            assertEquals(new BlockPos(0, 64, 0), fixture.host.hoverInspector.nearestStructureCenter((short) 0, BlockPos.ZERO));
            fixture.engine.renderStructures(fixture.helpers, null, false);
            fixture.engine.renderStructures(fixture.helpers, null, false);
            assertEquals(1L, ((long[]) field(fixture.engine, "workingVisibleStructures"))[0]);
            fixture.host.settings.hideAllStructures = true;
            assertTrue(fixture.engine.renderStateChanged());
            fixture.host.hoverInspector.clearGridEntries();
            fixture.engine.captureRenderDependencies(fixture.helpers);
            fixture.engine.beginRaster(fixture.helpers);
            fixture.engine.updateTexture(fixture.helpers);
            fixture.engine.renderStructures(fixture.helpers, null, true);
            fixture.engine.finishRaster();
            fixture.engine.biomesChanged();
            assertFalse(fixture.engine.textureChanged());
            assertEquals(1, fixture.engine.visibleStructures().get((short) 0), "hidden types are still counted");
            assertNull(fixture.host.hoverInspector.nearestStructureCenter((short) 0, BlockPos.ZERO));
        }
    }

    @Test
    void allModesOnlyDeferBiomeCountsAndUnchangedPassNeverUploads() throws Exception {
        for (RenderSettings.RenderMode mode : RenderSettings.RenderMode.values()) {
            try (Fixture fixture = new Fixture()) {
                fixture.host.settings.mode = mode;
                fixture.host.config.enableHillshade = false;
                fixture.host.config.enableContours = false;
                fixture.host.config.biomeTerrainShading = false;
                fixture.host.config.biomeTerrainPalette = false;
                fixture.paint();
                fixture.data.fill((short) 1);
                fixture.paint();
                assertFalse(fixture.lastFull, "incremental mode=" + mode);
                assertEquals(mode == RenderSettings.RenderMode.BIOMES,
                        fixture.engine.partialRasterUsed(), "recount debt mode=" + mode);
                assertEquals(2, fixture.engine.uploads);
                int[] expected = pixels(fixture.image);
                fixture.data.reads = 0;
                fixture.heights.reads = 0;
                fixture.paint();
                assertFalse(fixture.engine.textureChanged(), "unchanged mode=" + mode);
                assertEquals(2, fixture.engine.uploads, "no extra upload mode=" + mode);
                assertEquals(0, fixture.data.reads);
                assertEquals(0, fixture.heights.reads);
                assertArrayEquals(expected, pixels(fixture.image));
                assertFalse(fixture.engine.visibleDependenciesChanged(fixture.helpers));
                assertFalse(fixture.engine.renderStateChanged());
            }
        }
    }

    @Test
    void heightAndBiomePostProcessingStillRequireFullPassOnPixelChanges() throws Exception {
        for (int variant = 0; variant < 4; variant++) {
            try (Fixture fixture = new Fixture()) {
                fixture.host.settings.mode = variant < 2
                        ? RenderSettings.RenderMode.HEIGHTMAP : RenderSettings.RenderMode.BIOMES;
                fixture.host.config.enableHillshade = variant == 0;
                fixture.host.config.enableContours = variant == 1;
                fixture.host.config.biomeTerrainShading = variant == 2;
                fixture.host.config.biomeTerrainPalette = variant == 3;
                fixture.host.config.sampleHeightmap = true;
                fixture.paint();
                if (variant < 2) fixture.data.fill((short) 80);
                else fixture.heights.fill((short) 80);
                fixture.paint();
                assertTrue(fixture.lastFull, "post-process variant=" + variant);
                assertFalse(fixture.engine.partialRasterUsed());
                assertEquals(2, fixture.engine.uploads);
                fixture.paint();
                assertEquals(2, fixture.engine.uploads);
            }
        }
    }

    @Test
    void failedUploadInvalidatesAndRethrowsThenRetriesWithoutAnotherWriteInEveryMode() throws Exception {
        for (RenderSettings.RenderMode mode : RenderSettings.RenderMode.values()) {
            for (boolean initial : new boolean[]{true, false}) {
                for (boolean error : new boolean[]{false, true}) {
                    try (Fixture fixture = new Fixture()) {
                        fixture.host.settings.mode = mode;
                        fixture.host.config.enableHillshade = false;
                        fixture.host.config.enableContours = false;
                        if (!initial) fixture.paint();
                        fixture.data.fill((short) 1);
                        fixture.raster();
                        assertTrue(fixture.engine.textureChanged());
                        assertEquals(initial, fixture.lastFull);
                        int[] expected = pixels(fixture.image);
                        Throwable failure = error ? new AssertionError("upload failed")
                                : new IllegalStateException("upload failed");
                        fixture.engine.uploadFailure = failure;
                        Throwable thrown;
                        if (error) {
                            thrown = assertThrows(AssertionError.class, fixture.engine::uploadMainTextureOrInvalidate);
                        } else {
                            thrown = assertThrows(IllegalStateException.class, fixture.engine::uploadMainTextureOrInvalidate);
                        }
                        assertSame(failure, thrown);
                        // The caller unwinds before finishRaster/markRendered.
                        assertNull(field(fixture.engine, "lastRasterSignature"));
                        assertTrue(fixture.engine.renderStateChanged());
                        assertTrue(fixture.engine.visibleDependenciesChanged(fixture.helpers));
                        long version = fixture.data.writeVersion();
                        fixture.data.reads = 0;
                        fixture.engine.uploadFailure = null;
                        fixture.paint();
                        assertEquals(version, fixture.data.writeVersion(), "retry needs no new publication");
                        assertTrue(fixture.lastFull);
                        assertTrue(fixture.data.reads > 0);
                        assertArrayEquals(expected, pixels(fixture.image));
                        assertEquals(initial ? 2 : 3, fixture.engine.uploads, "failed upload must actually retry");
                        assertFalse(fixture.engine.renderStateChanged());
                        assertFalse(fixture.engine.visibleDependenciesChanged(fixture.helpers));
                        int uploads = fixture.engine.uploads;
                        fixture.paint();
                        assertEquals(uploads, fixture.engine.uploads, "successful retry returns to idle");
                    }
                }
            }
        }
    }

    @Test
    void sameSizeImageReplacementInvalidatesPaintedVersions() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.paint();
            int[] expected = pixels(fixture.image);
            // This is the CPU-only lifecycle boundary used by createDisplayTextures:
            // release the old image, attach a black replacement of exactly the same size.
            fixture.engine.closeDisplayTextures();
            fixture.image = new NativeImage(8, 8, true);
            fixture.image.fillRect(0, 0, 8, 8, 0xFF000000);
            set(fixture.engine, "previewImg", fixture.image);
            assertTrue(fixture.engine.renderStateChanged());
            fixture.data.reads = 0;
            fixture.paint();
            assertTrue(fixture.lastFull);
            assertTrue(fixture.data.reads > 0);
            assertArrayEquals(expected, pixels(fixture.image));
        }
    }

    @Test
    void generatedHelpersFollowStorageAndYButHeightAndStructuresStayAtZero() throws Exception {
        try (Fixture fixture = new Fixture()) {
            Field storageField = WorkManager.class.getDeclaredField("previewStorage");
            storageField.setAccessible(true);
            PreviewStorage storage = new PreviewStorage(-64, 320);
            storageField.set(fixture.host.manager, storage);
            fixture.host.config.noiseTerrainOverlay = true;
            fixture.host.config.biomeTerrainShading = true;
            fixture.host.config.sampleHeightmap = true;
            for (RenderSettings.RenderMode mode : RenderSettings.RenderMode.values()) {
                fixture.host.settings.mode = mode;
                fixture.host.settings.setCenter(new BlockPos(0, 64, 0));
                fixture.paint();
                List<PreviewRenderEngine.RenderHelper> at64 = fixture.engine.generateRenderData();
                fixture.engine.captureRenderDependencies(at64);
                fixture.engine.beginRaster(at64);
                fixture.engine.updateTexture(at64);
                fixture.engine.uploadMainTextureOrInvalidate();
                fixture.engine.finishRaster();
                fixture.host.settings.setCenter(new BlockPos(0, 72, 0));
                assertTrue(fixture.engine.renderStateChanged(), "Y switch mode=" + mode);
                List<PreviewRenderEngine.RenderHelper> at72 = fixture.engine.generateRenderData();
                assertEquals(at64.size(), at72.size());
                for (int i = 0; i < at64.size(); i++) {
                    if (mode.useY) assertNotSame(at64.get(i).dataSection(), at72.get(i).dataSection());
                    else assertSame(at64.get(i).dataSection(), at72.get(i).dataSection());
                    assertSame(at64.get(i).heightSection(), at72.get(i).heightSection());
                    assertSame(at64.get(i).structureSection(), at72.get(i).structureSection());
                }
                // Rebuild at the original Y: equal counters/settings cannot hide a new storage.
                fixture.host.settings.setCenter(new BlockPos(0, 64, 0));
                assertFalse(fixture.engine.renderStateChanged());
                storageField.set(fixture.host.manager, new PreviewStorage(-64, 320));
                assertTrue(fixture.engine.renderStateChanged(), "storage rebuild mode=" + mode);
                List<PreviewRenderEngine.RenderHelper> rebuilt = fixture.engine.generateRenderData();
                assertNotSame(at64.get(0).dataSection(), rebuilt.get(0).dataSection());
                assertTrue(fixture.engine.visibleDependenciesChanged(rebuilt));
                fixture.engine.captureRenderDependencies(rebuilt);
                assertTrue(fixture.engine.beginRaster(rebuilt), "rebuilt storage must repaint mode=" + mode);
                fixture.engine.updateTexture(rebuilt);
                assertTrue(fixture.engine.textureChanged());
                fixture.engine.uploadMainTextureOrInvalidate();
                fixture.engine.finishRaster();
                assertFalse(fixture.engine.visibleDependenciesChanged(rebuilt));
                storageField.set(fixture.host.manager, storage);
            }
        }
    }

    @Test
    void idleBiomeRecountReadsOnceWithoutRasterUploadOrLosingStructures() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.host.config.sampleStructures = true;
            fixture.paint();
            fixture.data.fill((short) 1);
            fixture.raster();
            fixture.engine.uploadMainTextureOrInvalidate();
            fixture.structures.addStructure(new PreviewSection.PreviewStruct(new BlockPos(0, 64, 0),
                    (short) 0, new BoundingBox(0, 60, 0, 4, 70, 4)));
            fixture.structures.bumpWriteVersion();
            fixture.engine.renderStructures(fixture.helpers, null, true);
            fixture.engine.finishRaster();
            // Publish the late structure through its ordinary overlay-only pass.
            fixture.raster();
            assertFalse(fixture.engine.textureChanged());
            fixture.host.hoverInspector.clearGridEntries();
            fixture.engine.renderStructures(fixture.helpers, null, true);
            fixture.engine.finishRaster();
            fixture.engine.biomesChanged();
            assertEquals(1L, fixture.engine.visibleStructures().get((short) 0));
            assertTrue(fixture.engine.partialRasterUsed());
            assertArrayEquals(new long[]{64, 0}, (long[]) field(fixture.engine, "workingVisibleBiomes"));
            int[] expectedPixels = pixels(fixture.image);
            int uploads = fixture.engine.uploads;
            int publications = fixture.host.biomePublications;
            assertEquals(2, uploads, "only the initial and changed-pixel passes uploaded");
            fixture.data.reads = 0;
            fixture.heights.reads = 0;
            long version = fixture.data.writeVersion();
            assertTrue(fixture.engine.recountBiomesIfUnchanged(fixture.helpers));
            fixture.engine.biomesChanged();
            assertEquals(64, fixture.data.reads, "8x8 count-only scan reads each biome once");
            assertEquals(0, fixture.heights.reads, "recount never shades or reads heights");
            assertEquals(uploads, fixture.engine.uploads, "recount must not upload");
            assertArrayEquals(expectedPixels, pixels(fixture.image));
            assertEquals(version, fixture.data.writeVersion(), "no new publication was needed");
            assertArrayEquals(new long[]{0, 64}, fixture.host.publishedBiomes);
            assertEquals(publications + 1, fixture.host.biomePublications);
            assertEquals(1L, ((long[]) field(fixture.engine, "workingVisibleStructures"))[0]);
            assertEquals(1L, fixture.engine.visibleStructures().get((short) 0));
            assertEquals(new BlockPos(0, 64, 0),
                    fixture.host.hoverInspector.nearestStructureCenter((short) 0, BlockPos.ZERO));
            assertFalse(fixture.engine.partialRasterUsed());
            assertFalse(fixture.engine.renderStateChanged());
            assertFalse(fixture.engine.visibleDependenciesChanged(fixture.helpers));
            PreviewRenderThrottle throttle = new PreviewRenderThrottle();
            throttle.markTextureUploaded();
            throttle.markRendered(fixture.host.center(), 17);
            assertFalse(throttle.shouldRerender(false, true, 17, fixture.host.center(), true,
                    fixture.engine.visibleDependenciesChanged(fixture.helpers), fixture.engine.renderStateChanged()),
                    "count settlement must not request another heavy pass");
            fixture.data.reads = 0;
            assertFalse(fixture.engine.recountBiomesIfUnchanged(fixture.helpers));
            assertEquals(0, fixture.data.reads, "debt is settled exactly once");
            fixture.paint();
            assertEquals(0, fixture.data.reads);
            assertEquals(uploads, fixture.engine.uploads);
            assertArrayEquals(expectedPixels, pixels(fixture.image));
        }
    }

    @Test
    void recountUsesRasterWindowStrideAndIgnoresUnknownOrInvalidBiomeIds() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.host.settings.setPixelsPerChunk(2); // quartStride=2
            List<PreviewRenderEngine.RenderHelper> clipped = List.of(new PreviewRenderEngine.RenderHelper(
                    fixture.data, fixture.structures, null,
                    new PreviewSection.AccessData(3, 5, 8, 10, false, false), 1, 2));
            fixture.engine.captureRenderDependencies(clipped);
            fixture.engine.beginRaster(clipped);
            fixture.engine.updateTexture(clipped);
            fixture.engine.uploadMainTextureOrInvalidate();
            fixture.engine.finishRaster();
            fixture.data.fill((short) 1);
            fixture.data.set(3, 5, Short.MIN_VALUE);
            fixture.data.set(5, 7, (short) -1);
            fixture.data.set(7, 9, (short) 2); // palette has only ids 0 and 1
            fixture.engine.captureRenderDependencies(clipped);
            assertFalse(fixture.engine.beginRaster(clipped));
            fixture.engine.updateTexture(clipped);
            fixture.engine.uploadMainTextureOrInvalidate();
            fixture.engine.finishRaster();
            int[] expected = pixels(fixture.image);
            int uploads = fixture.engine.uploads;
            fixture.data.reads = 0;
            assertTrue(fixture.engine.recountBiomesIfUnchanged(clipped));
            assertEquals(9, fixture.data.reads, "ceil(5/2) squared samples, not full sections");
            assertArrayEquals(new long[]{0, 6}, (long[]) field(fixture.engine, "workingVisibleBiomes"));
            assertEquals(uploads, fixture.engine.uploads);
            assertArrayEquals(expected, pixels(fixture.image));
        }
    }

    @Test
    void recountNeverAcknowledgesPublicationDuringItsScan() throws Exception {
        for (int channel = 0; channel < 3; channel++) {
            try (Fixture fixture = new Fixture()) {
                fixture.paint();
                fixture.data.fill((short) 1);
                fixture.paint();
                Section changed = channel == 0 ? fixture.data : channel == 1 ? fixture.heights : fixture.structures;
                long[] previous = ((long[]) field(fixture.engine, "workingVisibleBiomes")).clone();
                fixture.data.onRead = () -> changed.fill((short) 0);
                int uploads = fixture.engine.uploads;
                int[] expected = pixels(fixture.image);
                assertFalse(fixture.engine.recountBiomesIfUnchanged(fixture.helpers));
                assertTrue(fixture.engine.partialRasterUsed(), "racing scan retains count debt");
                assertTrue(fixture.engine.visibleDependenciesChanged(fixture.helpers));
                assertArrayEquals(previous, (long[]) field(fixture.engine, "workingVisibleBiomes"));
                assertArrayEquals(expected, pixels(fixture.image));
                assertEquals(uploads, fixture.engine.uploads);
                fixture.paint(); // replay without another global publication
                assertFalse(fixture.engine.visibleDependenciesChanged(fixture.helpers));
                assertTrue(fixture.engine.recountBiomesIfUnchanged(fixture.helpers));
                assertArrayEquals(channel == 0 ? new long[]{64, 0} : new long[]{0, 64},
                        (long[]) field(fixture.engine, "workingVisibleBiomes"));
            }
        }
    }

    @Test
    void recountRefusesChangedTargetsDependenciesForcedRasterAndFailedUpload() throws Exception {
        for (int change = 0; change < 9; change++) {
            try (Fixture fixture = new Fixture()) {
                fixture.paint();
                fixture.data.fill((short) 1);
                fixture.paint();
                assertTrue(fixture.engine.partialRasterUsed());
                switch (change) {
                    case 0 -> fixture.host.settings.setCenter(new BlockPos(0, 72, 0));
                    case 1 -> fixture.host.selected = 1;
                    case 2 -> fixture.host.settings.mode = RenderSettings.RenderMode.HEIGHTMAP;
                    case 3 -> fixture.host.config.biomeTerrainShading = true;
                    case 4 -> fixture.structures.bumpWriteVersion();
                    case 5 -> fixture.heights.bumpWriteVersion();
                    case 6 -> fixture.engine.requestFullRaster();
                    case 7 -> {
                        fixture.data.fill((short) 0);
                        fixture.raster();
                        fixture.engine.uploadFailure = new IllegalStateException("upload failed");
                        assertThrows(IllegalStateException.class, fixture.engine::uploadMainTextureOrInvalidate);
                        fixture.engine.uploadFailure = null;
                    }
                    case 8 -> fixture.host.settings.hideAllStructures = true;
                }
                fixture.data.reads = 0;
                int uploads = fixture.engine.uploads;
                assertFalse(fixture.engine.recountBiomesIfUnchanged(fixture.helpers), "change=" + change);
                assertEquals(0, fixture.data.reads);
                assertEquals(uploads, fixture.engine.uploads);
                assertTrue(fixture.engine.renderStateChanged()
                        || fixture.engine.visibleDependenciesChanged(fixture.helpers));
                fixture.paint();
                if (change == 6 || change == 7) assertTrue(fixture.lastFull);
            }
        }
    }

    private static List<PreviewRenderEngine.RenderHelper> helpers(Section data, Section heights, Section structures) {
        return List.of(new PreviewRenderEngine.RenderHelper(data, structures, heights,
                new PreviewSection.AccessData(0, 0, 8, 8, false, false), 0, 0));
    }

    private static int[] pixels(NativeImage image) {
        int[] out = new int[image.getWidth() * image.getHeight()];
        for (int y = 0; y < image.getHeight(); y++) {
            for (int x = 0; x < image.getWidth(); x++) out[y * image.getWidth() + x] = image.getPixel(x, y);
        }
        return out;
    }

    private static Object field(Object object, String name) throws Exception {
        Field field = PreviewRenderEngine.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(object);
    }

    private static void set(Object object, String name, Object value) throws Exception {
        Field field = PreviewRenderEngine.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(object, value);
    }

    private static final class Fixture implements AutoCloseable {
        final TestDisplay host;
        final TestEngine engine;
        NativeImage image = new NativeImage(8, 8, true);
        boolean lastFull;
        final Section data = new Section((short) 0);
        final Section heights = new Section((short) 90);
        final Section structures = new Section((short) 0);
        final List<PreviewRenderEngine.RenderHelper> helpers = helpers(data, heights, structures);

        Fixture() throws Exception {
            Field unsafeField = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
            unsafeField.setAccessible(true);
            sun.misc.Unsafe unsafe = (sun.misc.Unsafe) unsafeField.get(null);
            host = (TestDisplay) unsafe.allocateInstance(TestDisplay.class);
            host.settings = new RenderSettings();
            host.settings.setCenter(new BlockPos(0, 64, 0));
            host.config = new WorldPreviewConfig();
            host.texWidth = 8;
            host.manager = new WorkManager(host.settings, host.config);
            host.provider = (PreviewDisplayDataProvider) Proxy.newProxyInstance(
                    PreviewDisplayDataProvider.class.getClassLoader(), new Class<?>[]{PreviewDisplayDataProvider.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "yMin" -> -64;
                        case "yMax" -> 320;
                        case "onVisibleBiomesChanged" -> {
                            var counts = (it.unimi.dsi.fastutil.shorts.Short2LongMap) args[0];
                            host.publishedBiomes = new long[]{counts.get((short) 0), counts.get((short) 1)};
                            host.biomePublications++;
                            yield null;
                        }
                        default -> null;
                    });
            Field hoverField = PreviewDisplay.class.getDeclaredField("hoverInspector");
            hoverField.setAccessible(true);
            hoverField.set(host, new HoverInspector(host));
            host.hoverInspector.resizeGrid(8, 8);
            host.selected = -1;
            engine = new TestEngine(host);
            set(engine, "previewImg", image);
            set(engine, "workingVisibleBiomes", new long[2]);
            set(engine, "workingVisibleStructures", new long[2]);
            set(engine, "colorMap", new int[]{0xFF123456, 0xFFABCDEF});
            set(engine, "colorMapGrayScale", new int[]{0xFF333333, 0xFFBBBBBB});
            set(engine, "cavesMap", new boolean[2]);
            set(engine, "structureIcons", new PreviewRenderEngine.IconData[]{new PreviewRenderEngine.IconData(image, null)});
            set(engine, "structureItems", new ItemStack[1]);
            set(engine, "structureRenderInfoMap", new PreviewDisplayDataProvider.StructureRenderInfo[]{() -> true});
            int[] palette = new int[1024];
            for (int i = 0; i < palette.length; i++) palette[i] = 0xFF000000 | (i * 17 & 0xFFFFFF);
            for (String name : new String[]{"noiseColorMapTemperature", "noiseColorMapHumidity",
                    "noiseColorMapContinentalness", "noiseColorMapErosion", "noiseColorMapDepth",
                    "noiseColorMapWeirdness", "noiseColorMapPeaksAndValleys"}) {
                set(engine, name, palette);
            }
            set(engine, "heightColorMap", palette);
        }

        void raster() {
            engine.captureRenderDependencies(helpers);
            lastFull = engine.beginRaster(helpers);
            engine.updateTexture(helpers);
        }

        void paint() {
            raster();
            if (engine.textureChanged()) engine.uploadMainTextureOrInvalidate();
            engine.finishRaster();
        }

        @Override
        public void close() throws Exception {
            set(engine, "structureIcons", new PreviewRenderEngine.IconData[0]);
            engine.close();
        }
    }

    private static final class TestEngine extends PreviewRenderEngine {
        final TestDisplay host;
        int uploads;
        Throwable uploadFailure;

        TestEngine(TestDisplay host) { super(host); this.host = host; }

        @Override ViewportMapping currentMapping() {
            return new ViewportMapping(0, 64, 0, 8, 8, host.settings.toScaleSpec(), 1);
        }

        @Override void uploadMainTexture() {
            uploads++;
            if (uploadFailure instanceof RuntimeException failure) throw failure;
            if (uploadFailure instanceof Error failure) throw failure;
        }
    }

    private static class TestDisplay extends PreviewDisplay {
        RenderSettings settings;
        WorldPreviewConfig config;
        WorkManager manager;
        PreviewDisplayDataProvider provider;
        short selected = -1;
        int texWidth;
        int biomePublications;
        long[] publishedBiomes;

        private TestDisplay() { super(null, null, null); }
        @Override RenderSettings renderSettings() { return settings; }
        @Override double scaleBlockPos() { return settings.toScaleSpec().blockScale(); }
        @Override WorldPreviewConfig config() { return config; }
        @Override WorkManager workManager() { return manager; }
        @Override PreviewDisplayDataProvider dataProvider() { return provider; }
        @Override short selectedBiomeId() { return selected; }
        @Override boolean highlightCaves() { return false; }
        @Override public BlockPos center() { return settings.center(); }
        @Override public int getTexWidth() { return texWidth; }
        @Override public int getTexHeight() { return 8; }
    }

    private static final class Section extends PreviewSection {
        final short[] values = new short[SIZE * SIZE];
        int reads;
        Runnable onRead;
        final java.util.ArrayList<PreviewStruct> structures = new java.util.ArrayList<>();
        Section(short value) { super(0, 0); Arrays.fill(values, value); }
        void fill(short value) { Arrays.fill(values, value); bumpWriteVersion(); }
        @Override public int size() { return SIZE; }
        @Override public short get(int x, int z) {
            reads++;
            if (onRead != null) {
                Runnable callback = onRead;
                onRead = null;
                callback.run();
            }
            return values[x * SIZE + z];
        }
        @Override public void set(int x, int z, short value) { values[x * SIZE + z] = value; }
        @Override public List<PreviewStruct> structures() { return structures; }
        @Override public void addStructure(PreviewStruct value) { structures.add(value); }
    }
}
