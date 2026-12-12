package caeruleusTait.world.preview.compat;

import caeruleusTait.world.preview.backend.WorkManager;
import com.electronwill.nightconfig.core.CommentedConfig;
import net.neoforged.fml.config.IConfigSpec;
import net.neoforged.neoforge.common.ModConfigSpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class PreviewConfigValueTest {
    @AfterEach
    void clearSetupFlag() {
        WorkManager.PREVIEW_GENERATION.remove();
    }

    @Test
    void unloadedConfigStillThrowsOutsidePreviewSetup() {
        ModConfigSpec.Builder builder = new ModConfigSpec.Builder();
        ModConfigSpec.IntValue substeps = builder.defineInRange("substeps", 4, 1, 16);
        ModConfigSpec spec = builder.build();

        assertFalse(spec.isLoaded());
        assertThrows(IllegalStateException.class, substeps::getAsInt);
    }

    @Test
    void setupReadsDefaultsWithoutLoadingOrCachingThem() {
        ModConfigSpec.Builder builder = new ModConfigSpec.Builder();
        ModConfigSpec.IntValue substeps = builder.defineInRange("substeps", 4, 1, 16);
        ModConfigSpec.BooleanValue enabled = builder.define("enabled", true);
        ModConfigSpec.DoubleValue scale = builder.defineInRange("scale", 0.5, 0.0, 1.0);
        ModConfigSpec.ConfigValue<List<? extends String>> names = builder.defineListAllowEmpty(
                "names", List.of("preview"), value -> value instanceof String);
        ModConfigSpec spec = builder.build();

        WorkManager.PREVIEW_GENERATION.set(true);
        assertEquals(4, substeps.getAsInt());
        assertTrue(enabled.getAsBoolean());
        assertEquals(0.5, scale.getAsDouble());
        assertEquals(List.of("preview"), names.get());
        assertFalse(spec.isLoaded());

        WorkManager.PREVIEW_GENERATION.remove();
        assertThrows(IllegalStateException.class, substeps::getAsInt);
        assertThrows(IllegalStateException.class, enabled::getAsBoolean);
        assertThrows(IllegalStateException.class, scale::getAsDouble);
        assertThrows(IllegalStateException.class, names::get);
    }

    @Test
    void loadedConfigKeepsConfiguredValuesDuringSetup() {
        ModConfigSpec.Builder builder = new ModConfigSpec.Builder();
        ModConfigSpec.IntValue substeps = builder.defineInRange("substeps", 4, 1, 16);
        ModConfigSpec spec = builder.build();
        load(spec, substeps, 11);

        WorkManager.PREVIEW_GENERATION.set(true);
        assertEquals(11, substeps.getAsInt());
        WorkManager.PREVIEW_GENERATION.remove();
        assertEquals(11, substeps.getAsInt());
    }

    @Test
    void realConfigCanLoadAfterPreviewUsedDefaults() {
        ModConfigSpec.Builder builder = new ModConfigSpec.Builder();
        ModConfigSpec.IntValue substeps = builder.defineInRange("substeps", 4, 1, 16);
        ModConfigSpec spec = builder.build();

        WorkManager.PREVIEW_GENERATION.set(true);
        assertEquals(4, substeps.getAsInt());
        WorkManager.PREVIEW_GENERATION.remove();
        load(spec, substeps, 13);
        assertEquals(13, substeps.getAsInt());
    }

    @Test
    void setupDefaultsDoNotApplyToOtherThreads() throws Exception {
        ModConfigSpec.Builder builder = new ModConfigSpec.Builder();
        ModConfigSpec.IntValue substeps = builder.defineInRange("substeps", 4, 1, 16);
        builder.build();

        WorkManager.PREVIEW_GENERATION.set(true);
        assertEquals(4, substeps.getAsInt());
        CompletableFuture<Void> unrelatedRead = CompletableFuture.runAsync(() ->
                assertThrows(IllegalStateException.class, substeps::getAsInt));
        unrelatedRead.get(5, TimeUnit.SECONDS);
        assertEquals(4, substeps.getAsInt());
    }

    @Test
    void unbuiltSpecsStillThrowDuringSetup() {
        ModConfigSpec.Builder builder = new ModConfigSpec.Builder();
        ModConfigSpec.IntValue substeps = builder.defineInRange("substeps", 4, 1, 16);

        WorkManager.PREVIEW_GENERATION.set(true);
        assertThrows(NullPointerException.class, substeps::getAsInt);
    }

    private static void load(ModConfigSpec spec, ModConfigSpec.ConfigValue<?> value, Object configured) {
        CommentedConfig config = CommentedConfig.inMemory();
        config.set(value.getPath(), configured);
        spec.correct(config);
        // NeoForge seals ILoadedConfig; use its own in-memory implementation.
        try {
            var constructor = Class.forName("net.neoforged.fml.config.LoadedConfig")
                    .getDeclaredConstructor(CommentedConfig.class, java.nio.file.Path.class,
                            net.neoforged.fml.config.ModConfig.class);
            constructor.setAccessible(true);
            spec.acceptConfig((IConfigSpec.ILoadedConfig) constructor.newInstance(config, null, null));
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }
}
