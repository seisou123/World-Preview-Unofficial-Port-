package caeruleusTait.world.preview.backend.analysis;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.serialization.Codec;
import com.mojang.serialization.JsonOps;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.RegistryDataLoader;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterList;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.storage.loot.LootDataType;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/** One-time snapshot of loaded worldgen data, never a per-sample or per-frame operation. */
final class WorldgenContentFingerprint {
    private WorldgenContentFingerprint() {}

    /** Fabric API is not linked into common; its public catalogue is read reflectively. */
    private static final String FABRIC_REGISTRY_API = "net.fabricmc.fabric.api.event.registry.DynamicRegistries";
    private static final String FABRIC_CATALOGUE = "getDynamicRegistries";
    /** Here the loader keeps its own server-side catalogue next to the vanilla lists. */
    private static final String LOADER_REGISTRY_HOOK = "net.neoforged.neoforge.registries.DataPackRegistriesHooks";

    static <T> JsonElement encode(Codec<T> codec, RegistryOps<JsonElement> ops, T value) {
        // Do not accept DataResult's partial value: missing fields must cause a safe miss.
        return codec.encodeStart(ops, value).getOrThrow();
    }

    static String generation(LevelStem stem, WorldOptions options, HolderLookup.Provider registries) {
        RegistryOps<JsonElement> ops = RegistryOps.create(JsonOps.INSTANCE, registries);
        JsonObject generation = new JsonObject();
        generation.add("generator", encode(ChunkGenerator.CODEC, ops, stem.generator()));
        // LevelStem.CODEC alone writes the registered DimensionType key, not its payload.
        generation.add("dimension_type", encode(DimensionType.DIRECT_CODEC, ops, stem.type().value()));
        generation.add("world_options", encode(WorldOptions.CODEC.codec(), ops, options));
        return CanonicalJsonFingerprint.digest(generation);
    }

    static String registries(RegistryAccess dynamic, RegistryAccess composite) {
        return registries(dynamicLookups(dynamic), composite);
    }

    static String registries(List<HolderLookup.RegistryLookup<?>> dynamic, HolderLookup.Provider composite) {
        return registries(dynamic, composite, registryCodecs());
    }

    static String registries(List<HolderLookup.RegistryLookup<?>> dynamic, HolderLookup.Provider composite,
                             List<RegistryDataLoader.RegistryData<?>> catalogue) {
        Map<ResourceKey<? extends net.minecraft.core.Registry<?>>, Codec<?>> codecs = new HashMap<>();
        catalogue.forEach(data -> codecs.put(data.key(), data.elementCodec()));
        RegistryOps<JsonElement> ops = RegistryOps.create(JsonOps.INSTANCE, composite);
        JsonObject result = new JsonObject();
        JsonObject values = new JsonObject();
        for (var registry : dynamic) {
            Codec<?> codec = codecs.get(registry.key());
            if (codec == null) {
                // An unadvertised mod dynamic registry cannot safely be represented by its keys.
                throw new IllegalStateException("No payload codec for " + registry.key().location());
            }
            values.add(registry.key().location().toString(), encodeRegistry(registry, codec, ops));
        }
        result.add("values", values);
        JsonObject tags = new JsonObject();
        // Include static tags too: block/fluid tags can affect surface rules and mod generators.
        for (var registry : tagOwners(composite, dynamic)) {
            JsonObject registryTags = new JsonObject();
            for (var tag : registry.listTags().toList()) {
                JsonArray members = new JsonArray();
                for (var holder : tag) members.add(holderKey(holder));
                registryTags.add(tag.key().location().toString(), members);
            }
            tags.add(registry.key().location().toString(), registryTags);
        }
        result.add("tags", tags);
        return CanonicalJsonFingerprint.digest(result);
    }

    /** 1.21.1 and older expose registries rather than lookups; each registry is its own lookup. */
    private static List<HolderLookup.RegistryLookup<?>> dynamicLookups(RegistryAccess access) {
        List<HolderLookup.RegistryLookup<?>> result = new java.util.ArrayList<>();
        for (var entry : access.registries().toList()) result.add(entry.value().asLookup());
        return result;
    }

    private static List<HolderLookup.RegistryLookup<?>> tagOwners(HolderLookup.Provider composite,
                                                                  List<HolderLookup.RegistryLookup<?>> dynamic) {
        if (!(composite instanceof RegistryAccess access)) return dynamic;
        return dynamicLookups(access);
    }

    private static List<RegistryDataLoader.RegistryData<?>> registryCodecs() {
        // Each loader can extend the server-side catalogue separately from the static vanilla
        // lists. Never substitute a distinct, lossy network catalogue.
        List<RegistryDataLoader.RegistryData<?>> result = new java.util.ArrayList<>();
        Stream.of(RegistryDataLoader.WORLDGEN_REGISTRIES, RegistryDataLoader.DIMENSION_REGISTRIES)
                .flatMap(List::stream).forEach(result::add);
        LootDataType.values().forEach(type -> result.add(reloadableRegistryData(type)));
        Class<?> fabric = optionalClass(FABRIC_REGISTRY_API);
        if (fabric != null) result.addAll(loaderRegistryCodecs(fabric, FABRIC_CATALOGUE));
        Class<?> hook = optionalClass(LOADER_REGISTRY_HOOK);
        if (hook != null) result.addAll(loaderRegistryCodecs(hook, "getDataPackRegistries"));
        return result;
    }

    private static <T> RegistryDataLoader.RegistryData<T> reloadableRegistryData(LootDataType<T> type) {
        return new RegistryDataLoader.RegistryData<>(type.registryKey(), type.codec(), false);
    }

    private static Class<?> optionalClass(String name) {
        try {
            return Class.forName(name, false, WorldgenContentFingerprint.class.getClassLoader());
        } catch (ClassNotFoundException absent) {
            return null;
        }
    }

    static List<RegistryDataLoader.RegistryData<?>> loaderRegistryCodecs(Class<?> api) {
        return loaderRegistryCodecs(api, FABRIC_CATALOGUE);
    }

    private static List<RegistryDataLoader.RegistryData<?>> loaderRegistryCodecs(Class<?> api, String method) {
        final Object catalogue;
        try {
            catalogue = api.getMethod(method).invoke(null);
        } catch (InvocationTargetException e) {
            throw new IllegalStateException("Dynamic registry catalogue failed", e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Dynamic registry catalogue API is unavailable", e);
        } catch (LinkageError e) {
            // A loader class that cannot initialise is a failed catalogue, not an absent one.
            throw new IllegalStateException("Dynamic registry catalogue could not be initialised", e);
        }
        if (!(catalogue instanceof List<?> list)) {
            throw new IllegalStateException("Dynamic registry catalogue is not a list");
        }
        List<RegistryDataLoader.RegistryData<?>> result = new java.util.ArrayList<>();
        for (Object entry : list) {
            if (!(entry instanceof RegistryDataLoader.RegistryData<?> data)) {
                throw new IllegalStateException("Dynamic registry catalogue contains an invalid entry");
            }
            result.add(data);
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private static <T> JsonObject encodeRegistry(HolderLookup.RegistryLookup<T> registry, Codec<?> rawCodec,
                                                 RegistryOps<JsonElement> ops) {
        // RegistryDataLoader associates each codec with exactly this registry key.
        Codec<T> codec = (Codec<T>) rawCodec;
        JsonObject entries = new JsonObject();
        for (var holder : registry.listElements().toList()) {
            // Encode the value with the element codec, NOT the holder/by-name codec. References
            // may remain as keys because every referenced dynamic entry is encoded separately.
            JsonObject payload = new JsonObject();
            payload.add("configured", encode(codec, ops, holder.value()));
            if (holder.value() instanceof MultiNoiseBiomeSourceParameterList parameters) {
                // Its DIRECT_CODEC still writes only the preset name. Mods may replace the
                // expanded parameter payload without changing that name or registry key.
                payload.add("parameters", encode(MultiNoiseBiomeSource.DIRECT_CODEC.codec(), ops,
                        parameters.parameters()));
            }
            entries.add(holder.key().location().toString(), payload);
        }
        return entries;
    }

    private static String holderKey(Holder<?> holder) {
        return holder.unwrapKey().orElseThrow(() -> new IllegalStateException("Unregistered tag member"))
                .location().toString();
    }

    static String dataPacks(WorldDataConfiguration config, ResourceManager resources,
                            HolderLookup.Provider registries) throws IOException {
        JsonObject result = new JsonObject();
        result.add("configuration", encode(WorldDataConfiguration.CODEC,
                RegistryOps.create(JsonOps.INSTANCE, registries), config));
        result.addProperty("resources", resources(resources));
        return CanonicalJsonFingerprint.digest(result);
    }

    static String resources(ResourceManager resources) throws IOException {
        WorldgenResourceIndex.requireAuthoritativeManager(resources);
        JsonObject result = new JsonObject();
        JsonArray packs = new JsonArray();
        final List<net.minecraft.server.packs.PackResources> loadedPacks;
        try (var stream = resources.listPacks()) {
            loadedPacks = stream.toList();
        }
        loadedPacks.forEach(pack -> packs.add(pack.packId()));
        result.add("packs_low_to_high", packs);
        JsonObject files = new JsonObject();
        // Discover every candidate from complete pack indexes. Empty-root manager listings
        // silently omit vanilla/path resources; known directory/zip adapters avoid that API.
        // Resolve each ID through the manager so filters and overlays remain authoritative.
        for (var id : WorldgenResourceIndex.ids(loadedPacks)) {
            var layers = resources.getResourceStack(id);
            if (layers.isEmpty()) continue; // Filtered out by higher-priority pack metadata.
            JsonArray stack = new JsonArray();
            for (Resource resource : layers) {
                JsonObject layer = new JsonObject();
                layer.addProperty("pack", resource.sourcePackId());
                try (var input = resource.open()) {
                    layer.addProperty("content", CanonicalJsonFingerprint.digest(input));
                }
                stack.add(layer);
            }
            files.add(id.toString(), stack);
        }
        result.add("files", files);
        return CanonicalJsonFingerprint.digest(result);
    }
}
