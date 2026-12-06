// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.compat;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.JsonOps;
import com.mojang.serialization.Lifecycle;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.WritableRegistry;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterList;
import net.minecraft.world.level.dimension.LevelStem;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Optional compatibility with Lithostitched's biome injectors on the
 * create-world preview.
 *
 * <p>Lithostitched applies its worldgen modifiers and biome injectors only
 * when a server starts ({@code IntegratedServer.initServer} calls
 * {@code LithostitchedInternalHooks.onServerAboutToStart}). The create-world
 * preview builds a datapack sandbox without ever starting a server, so mods
 * that register biome injectors through Lithostitched (e.g. Regions
 * Unexplored) are absent from that preview while the in-game preview shows
 * them normally.
 *
 * <p>This version of Lithostitched only exposes
 * {@code applyBiomeInjectors(MinecraftServer)}, so the injection runs against
 * the dummy server the preview already builds for mod compatibility. The
 * sandbox dimensions are decoded into fresh copies per preview setup first
 * ({@link #copyDimensions}); the dummy server then receives exactly those
 * copies through its layered registry access, and mutating them cannot stack
 * injectors across seed changes.
 *
 * <p>Everything here is reflective so the mod has no compile-time dependency
 * on Lithostitched. The helper degrades to a no-op when the mod is absent or
 * its internal API changes.
 */
public final class LithostitchedCompat {

    private static final Logger LOGGER = LoggerFactory.getLogger("WorldPreview/LithostitchedCompat");

    private static final String BIOME_INJECTOR_MANAGER = "dev.worldgen.lithostitched.impl.worldgen.biomeinjector.internal.BiomeInjectorManager";
    private static final String INTERNAL_HOOKS = "dev.worldgen.lithostitched.impl.LithostitchedInternalHooks";
    private static final String REGISTRIES = "dev.worldgen.lithostitched.api.registry.LithostitchedRegistries";
    private static final String FAST_NOISE_CONFIG = "dev.worldgen.lithostitched.api.worldgen.densityfunction.fastnoise.FastNoiseConfig";

    private static final Object LOCK = new Object();
    private static final AtomicBoolean WARNED = new AtomicBoolean(false);
    private static final AtomicBoolean LOGGED_APPLIED = new AtomicBoolean(false);

    private static volatile boolean resolved;
    private static volatile boolean available;
    private static Method applyServerMethod;
    private static Method applyServerWithRegistriesMethod;
    private static Method applyRegistryMethod;
    private static Field worldSeedField;
    private static Object fastNoiseConfigKey;
    private static Method fastNoiseBindMethod;

    private LithostitchedCompat() {
    }

    /**
     * Returns a registry of fresh {@link LevelStem} copies with all
     * {@code multi_noise} preset references expanded to inline parameter lists,
     * or {@code null} when Lithostitched is unavailable or copying failed.
     *
     * <p>Inlining is required because the injectors mutate the parameter list
     * in place; a preset reference would point at the shared registry entry and
     * accumulate injected points across seed changes.
     */
    public static @Nullable Registry<LevelStem> copyDimensions(RegistryAccess registries,
                                                               Registry<LevelStem> bakedDimensions) {
        if (!resolve()) {
            return null;
        }
        try {
            final RegistryOps<JsonElement> ops = RegistryOps.create(JsonOps.INSTANCE, registries);
            final Map<ResourceKey<LevelStem>, LevelStem> copies = new LinkedHashMap<>();
            for (var holder : bakedDimensions.listElements().toList()) {
                final LevelStem copy = copyAndInline(holder.value(), ops, registries);
                if (copy == null) {
                    warnOnce("Could not copy level stem " + holder.key().identifier() + " for Lithostitched injection; preview falls back to vanilla dimensions", null);
                    return null;
                }
                copies.put(holder.key(), copy);
            }

            final WritableRegistry<LevelStem> result = new MappedRegistry<>(Registries.LEVEL_STEM, Lifecycle.stable());
            copies.forEach((key, stem) -> result.register(key, stem, RegistrationInfo.BUILT_IN));
            result.freeze();
            return result;
        } catch (Throwable t) {
            warnOnce("Lithostitched preview dimension copy failed; preview falls back to vanilla dimensions", t);
            return null;
        }
    }

    /**
     * Replays Lithostitched's seed-dependent biome injection on the preview's
     * dummy server. Must be called after the dummy server (and its world stem)
     * exists and before its {@code ServerLevel} / random state are built.
     */
    public static void applyServerBiomeInjectors(MinecraftServer server, long seed) {
        if (!resolve()) {
            return;
        }
        try {
            final RegistryAccess registries = server.registryAccess();
            bindSeed(registries, seed);
            if (applyServerMethod != null) {
                applyServerMethod.invoke(null, server);
            } else if (applyServerWithRegistriesMethod != null) {
                applyServerWithRegistriesMethod.invoke(
                        null, server, registries, registries.lookupOrThrow(Registries.LEVEL_STEM), seed);
            } else {
                applyRegistryMethod.invoke(null, registries, registries.lookupOrThrow(Registries.LEVEL_STEM), seed);
            }
            if (LOGGED_APPLIED.compareAndSet(false, true)) {
                LOGGER.info("Lithostitched biome injection active for the create-world preview (seed {})", seed);
            }
        } catch (Throwable t) {
            warnOnce("Lithostitched preview injection failed; preview falls back to vanilla dimensions", t);
        }
    }

    private static boolean resolve() {
        if (resolved) {
            return available;
        }
        synchronized (LOCK) {
            if (resolved) {
                return available;
            }
            try {
                final ClassLoader loader = LithostitchedCompat.class.getClassLoader();
                final Class<?> manager = Class.forName(BIOME_INJECTOR_MANAGER, false, loader);
                try {
                    applyServerMethod = manager.getMethod("applyBiomeInjectors", MinecraftServer.class);
                } catch (NoSuchMethodException ignored) {
                }
                try {
                    applyServerWithRegistriesMethod = manager.getMethod(
                            "applyBiomeInjectors", MinecraftServer.class, RegistryAccess.class, Registry.class, long.class);
                } catch (NoSuchMethodException ignored) {
                }
                try {
                    applyRegistryMethod = manager.getMethod(
                            "applyBiomeInjectors", RegistryAccess.class, Registry.class, long.class);
                } catch (NoSuchMethodException ignored) {
                }
                if (applyServerMethod == null && applyServerWithRegistriesMethod == null && applyRegistryMethod == null) {
                    available = false;
                    warnOnce("Lithostitched is present but has no supported biome injector entry point", null);
                    return available;
                }

                try {
                    final Class<?> hooks = Class.forName(INTERNAL_HOOKS, false, loader);
                    worldSeedField = hooks.getField("WORLD_SEED");
                } catch (ClassNotFoundException | NoSuchFieldException ignored) {
                    // Older Lithostitched builds do not expose the world seed.
                }

                final Class<?> registriesClass = Class.forName(REGISTRIES, false, loader);
                fastNoiseConfigKey = registriesClass.getField("FAST_NOISE_CONFIG").get(null);

                final Class<?> fastNoiseClass = Class.forName(FAST_NOISE_CONFIG, false, loader);
                fastNoiseBindMethod = fastNoiseClass.getMethod("bind", long.class);

                available = true;
            } catch (ClassNotFoundException e) {
                // Lithostitched is not installed: this is the normal case.
                available = false;
            } catch (Throwable t) {
                available = false;
                warnOnce("Lithostitched is present but its preview hook could not be resolved", t);
            } finally {
                resolved = true;
            }
        }
        return available;
    }

    /**
     * Encodes a stem, expands any {@code multi_noise} preset reference into an
     * inline parameter list, and decodes the result.
     */
    private static @Nullable LevelStem copyAndInline(LevelStem stem,
                                                     RegistryOps<JsonElement> ops,
                                                     RegistryAccess registries) {
        final DataResult<JsonElement> encoded = LevelStem.CODEC.encodeStart(ops, stem);
        final JsonElement json = encoded.result().orElse(null);
        if (json == null) {
            return null;
        }
        inlinePresets(json, ops, registries);
        return LevelStem.CODEC.parse(ops, json).result().orElse(null);
    }

    private static void inlinePresets(JsonElement element,
                                      RegistryOps<JsonElement> ops,
                                      RegistryAccess registries) {
        if (element instanceof JsonObject object) {
            final JsonElement type = object.get("type");
            final JsonElement preset = object.get("preset");
            if (type != null && preset != null && !object.has("biomes")
                    && type.isJsonPrimitive() && preset.isJsonPrimitive()
                    && "minecraft:multi_noise".equals(type.getAsString())) {
                final Identifier presetId = Identifier.tryParse(preset.getAsString());
                if (presetId != null) {
                    final MultiNoiseBiomeSourceParameterList parameterList = registries
                            .lookupOrThrow(Registries.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST)
                            .getValue(presetId);
                    if (parameterList != null) {
                        final JsonElement direct = MultiNoiseBiomeSource.DIRECT_CODEC.codec()
                                .encodeStart(ops, parameterList.parameters())
                                .result().orElse(null);
                        if (direct instanceof JsonObject directObject && directObject.has("biomes")) {
                            object.remove("preset");
                            object.add("biomes", directObject.get("biomes"));
                        }
                    }
                }
            }
            // Copy the entries first: the mutation above may change the object.
            for (Map.Entry<String, JsonElement> entry : new ArrayList<>(object.entrySet())) {
                inlinePresets(entry.getValue(), ops, registries);
            }
        } else if (element instanceof JsonArray array) {
            for (JsonElement child : array) {
                inlinePresets(child, ops, registries);
            }
        }
    }

    private static void bindSeed(RegistryAccess registries, long seed) throws ReflectiveOperationException {
        if (worldSeedField != null) {
            worldSeedField.setLong(null, seed);
        }
        if (fastNoiseConfigKey != null && fastNoiseBindMethod != null) {
            @SuppressWarnings("unchecked")
            final ResourceKey<Registry<Object>> key = (ResourceKey<Registry<Object>>) fastNoiseConfigKey;
            final Registry<Object> registry = registries.lookup(key).orElse(null);
            if (registry != null) {
                final List<Object> configs = new ArrayList<>();
                registry.forEach(configs::add);
                for (Object config : configs) {
                    fastNoiseBindMethod.invoke(config, seed);
                }
            }
        }
    }

    private static void warnOnce(String message, @Nullable Throwable error) {
        if (WARNED.compareAndSet(false, true)) {
            if (error == null) {
                LOGGER.warn(message);
            } else {
                LOGGER.warn(message, error);
            }
        }
    }
}