package caeruleusTait.world.preview.backend.analysis;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.JsonOps;
import com.mojang.serialization.Lifecycle;
import com.mojang.datafixers.util.Pair;
import net.minecraft.SharedConstants;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.LayeredRegistryAccess;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.RegistryDataLoader;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.RegistryLayer;
import net.minecraft.server.packs.VanillaPackResources;
import net.minecraft.server.packs.PackLocationInfo;
import net.minecraft.server.packs.PackResources;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.PathPackResources;
import net.minecraft.server.packs.metadata.MetadataSectionSerializer;
import net.minecraft.server.packs.repository.PackSource;
import net.minecraft.server.packs.repository.ServerPacksSource;
import net.minecraft.server.packs.resources.IoSupplier;
import net.minecraft.server.packs.resources.MultiPackResourceManager;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterList;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.presets.WorldPreset;
import net.minecraft.world.level.levelgen.presets.WorldPresets;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** Uses real resource-loaded vanilla registries; bootstrap/codec failures must fail, not skip. */
class WorldgenContextIdentityTest {
    private static final List<MultiPackResourceManager> openedResources = new ArrayList<>();
    private static LayeredRegistryAccess<RegistryLayer> vanilla;
    private static LayeredRegistryAccess<RegistryLayer> secondVanilla;
    private static ResourceManager vanillaResources;

    @BeforeAll
    static void loadVanilla() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        long started = System.nanoTime();
        vanilla = load(Map.of());
        vanillaResources = openedResources.getLast();
        secondVanilla = load(Map.of());
        System.out.printf("Worldgen identity vanilla fixture: two registry loads %.3f ms%n",
                (System.nanoTime() - started) / 1_000_000.0);
    }

    @AfterAll
    static void closeResources() {
        openedResources.forEach(MultiPackResourceManager::close);
    }

    @Test
    void normalLargeBiomesAndAmplifiedWithTheSameSeedHaveDifferentKeys() {
        WorldIdentity normal = context(vanilla, WorldPresets.NORMAL, emptyResources()).identity();
        WorldIdentity large = context(vanilla, WorldPresets.LARGE_BIOMES, emptyResources()).identity();
        WorldIdentity amplified = context(vanilla, WorldPresets.AMPLIFIED, emptyResources()).identity();
        assertReusable(normal);
        assertReusable(large);
        assertReusable(amplified);
        assertEquals(normal.generatorClass(), large.generatorClass());
        assertEquals(normal.generatorClass(), amplified.generatorClass());
        assertEquals(normal.registryDigest(), large.registryDigest());
        assertEquals(3, Set.of(normal.generationDigest(), large.generationDigest(), amplified.generationDigest()).size());
        assertEquals(3, Set.of(normal.shortKey(), large.shortKey(), amplified.shortKey()).size());
    }

    @Test
    void identicalContentInIndependentlyLoadedRegistriesKeepsTheSameKey() {
        assertNotSame(vanilla.compositeAccess().registryOrThrow(Registries.BIOME),
                secondVanilla.compositeAccess().registryOrThrow(Registries.BIOME));
        WorldIdentity first = context(vanilla, WorldPresets.NORMAL, emptyResources()).identity();
        WorldIdentity second = context(secondVanilla, WorldPresets.NORMAL, emptyResources()).identity();
        assertReusable(first);
        assertReusable(second);
        assertEquals(first, second);
        assertEquals(first.shortKey(), second.shortKey());
    }

    @Test
    void sameBiomeKeysWithChangedLoadedPayloadChangeRegistryRevision() {
        ResourceLocation path = ResourceLocation.parse("minecraft:worldgen/biome/plains.json");
        JsonObject plains = readJson(path);
        plains.addProperty("temperature", 0.421F);
        var changed = load(Map.of(path, plains.toString().getBytes(StandardCharsets.UTF_8)));
        assertEquals(vanilla.compositeAccess().registryOrThrow(Registries.BIOME).keySet(),
                changed.compositeAccess().registryOrThrow(Registries.BIOME).keySet());
        WorldIdentity first = context(vanilla, WorldPresets.NORMAL, emptyResources()).identity();
        WorldIdentity second = context(changed, WorldPresets.NORMAL, emptyResources()).identity();
        assertReusable(first);
        assertReusable(second);
        // Same resources passed to identity: this assertion specifically covers loaded payloads.
        assertEquals(first.dataPacks(), second.dataPacks());
        assertEquals(first.generationDigest(), second.generationDigest());
        assertNotEquals(first.registryDigest(), second.registryDigest());
        assertNotEquals(first.shortKey(), second.shortKey());
    }

    @Test
    void registeredDimensionTypePayloadIsNotOnlyItsHolderKey() {
        ResourceLocation path = ResourceLocation.parse("minecraft:dimension_type/overworld.json");
        JsonObject dimension = readJson(path);
        dimension.addProperty("coordinate_scale", 2.0);
        var changed = load(Map.of(path, dimension.toString().getBytes(StandardCharsets.UTF_8)));
        var first = context(vanilla, WorldPresets.NORMAL, emptyResources()).identity();
        var second = context(changed, WorldPresets.NORMAL, emptyResources()).identity();
        assertReusable(first);
        assertReusable(second);
        assertEquals(first.dimension(), second.dimension());
        assertNotEquals(first.generationDigest(), second.generationDigest());
    }

    @Test
    void directRegistryEncodingIncludesSameKeyDensityPayloadAndIsOrderIndependent() {
        var first = densityRegistry(false, 1F);
        var same = densityRegistry(true, 1F);
        var changed = densityRegistry(false, 2F);
        String firstDigest = registryDigest(first);
        assertEquals(firstDigest, registryDigest(same));
        assertEquals(first.keySet(), changed.keySet());
        assertNotEquals(firstDigest, registryDigest(changed));
    }

    @Test
    void modDynamicRegistryWithoutAdvertisedPayloadCodecFailsClosed() {
        var key = ResourceKey.<String>createRegistryKey(ResourceLocation.parse("identity_test:dynamic"));
        var registry = new MappedRegistry<>(key, Lifecycle.stable());
        Registry.register(registry, "identity_test:entry", "payload");
        registry.freeze();
        assertThrows(IllegalStateException.class, () -> WorldgenContentFingerprint.registries(
                lookups(registry), vanilla.compositeAccess()));
        var dynamic = new RegistryAccess.ImmutableRegistryAccess(List.of(registry)).freeze();
        var layered = vanilla.replaceFrom(RegistryLayer.RELOADABLE, dynamic);
        var first = context(layered, WorldPresets.NORMAL, emptyResources()).identity();
        var second = context(layered, WorldPresets.NORMAL, emptyResources()).identity();
        assertTrue(first.registryDigest().startsWith("unavailable:"));
        assertNotEquals(first.shortKey(), second.shortKey());
    }

    @Test
    void expandedMultiNoiseParametersMatterEvenWhenPresetAndRegistryKeyMatch() throws Exception {
        // The constructor needs a HolderGetter: on older versions a Registry only is one as a lookup.
        var original = new MultiNoiseBiomeSourceParameterList(MultiNoiseBiomeSourceParameterList.Preset.OVERWORLD,
                vanilla.compositeAccess().registryOrThrow(Registries.BIOME).asLookup());
        var modified = new MultiNoiseBiomeSourceParameterList(MultiNoiseBiomeSourceParameterList.Preset.OVERWORLD,
                vanilla.compositeAccess().registryOrThrow(Registries.BIOME).asLookup());
        var ops = RegistryOps.create(JsonOps.INSTANCE, vanilla.compositeAccess());
        // Model a mod's runtime payload replacement, deliberately keeping the official preset.
        var field = MultiNoiseBiomeSourceParameterList.class.getDeclaredField("parameters");
        field.setAccessible(true);
        field.set(modified, new Climate.ParameterList<>(List.of(Pair.of(
                Climate.parameters(0, 0, 0, 0, 0, 0, 0),
                vanilla.compositeAccess().registryOrThrow(Registries.BIOME).asLookup().getOrThrow(Biomes.PLAINS)))));
        assertEquals(WorldgenContentFingerprint.encode(MultiNoiseBiomeSourceParameterList.DIRECT_CODEC, ops, original),
                WorldgenContentFingerprint.encode(MultiNoiseBiomeSourceParameterList.DIRECT_CODEC, ops, modified),
                "vanilla's DIRECT_CODEC only retains the preset name");
        var first = parameterRegistry(original);
        var second = parameterRegistry(modified);
        assertEquals(first.keySet(), second.keySet());
        assertNotEquals(WorldgenContentFingerprint.registries(lookups(first), vanilla.compositeAccess()),
                WorldgenContentFingerprint.registries(lookups(second), vanilla.compositeAccess()));
    }

    @Test
    void advertisedModRegistryUsesDirectPayloadCodecAndRejectsPartialResults() {
        var key = ResourceKey.<String>createRegistryKey(ResourceLocation.parse("identity_test:advertised"));
        var first = stringRegistry(key, "payload-a");
        var second = stringRegistry(key, "payload-b");
        var catalogue = List.<RegistryDataLoader.RegistryData<?>>of(
                new RegistryDataLoader.RegistryData<>(key, Codec.STRING, false));
        assertNotEquals(WorldgenContentFingerprint.registries(lookups(first), vanilla.compositeAccess(), catalogue),
                WorldgenContentFingerprint.registries(lookups(second), vanilla.compositeAccess(), catalogue));
        Codec<String> partial = Codec.STRING.flatComapMap(value -> value,
                value -> DataResult.error(() -> "partial payload", value));
        var broken = List.<RegistryDataLoader.RegistryData<?>>of(
                new RegistryDataLoader.RegistryData<>(key, partial, false));
        assertThrows(IllegalStateException.class,
                () -> WorldgenContentFingerprint.registries(lookups(first), vanilla.compositeAccess(), broken));
    }

    @Test
    void publicCatalogueModelDistinguishesServerPayloadFromLossyNetworkEncoding() {
        // Model the public catalogue contract independently of loader transforms. Real
        // Fabric unsynced registration is exercised by its loader-specific headless test;
        // actual registerSynced mutation of vanilla final fields requires a running loader.
        var key = ResourceKey.<String>createRegistryKey(ResourceLocation.parse("identity_test:server_payload"));
        var first = stringRegistry(key, "payload-a");
        var second = stringRegistry(key, "payload-b");
        var server = WorldgenContentFingerprint.loaderRegistryCodecs(ServerPayloadCatalogue.class);
        var network = WorldgenContentFingerprint.loaderRegistryCodecs(LossyNetworkCatalogue.class);
        assertNotEquals(WorldgenContentFingerprint.registries(lookups(first), vanilla.compositeAccess(), server),
                WorldgenContentFingerprint.registries(lookups(second), vanilla.compositeAccess(), server));
        assertEquals(WorldgenContentFingerprint.registries(lookups(first), vanilla.compositeAccess(), network),
                WorldgenContentFingerprint.registries(lookups(second), vanilla.compositeAccess(), network),
                "network codec deliberately hides payload differences and is not a cache revision");
    }

    @Test
    void loaderCatalogueFailuresAreNotSilentlyTreatedAsAnAbsentLoader() {
        assertThrows(IllegalStateException.class,
                () -> WorldgenContentFingerprint.loaderRegistryCodecs(MissingCatalogue.class));
        assertThrows(IllegalStateException.class,
                () -> WorldgenContentFingerprint.loaderRegistryCodecs(ThrowingCatalogue.class));
        assertThrows(IllegalStateException.class,
                () -> WorldgenContentFingerprint.loaderRegistryCodecs(InvalidCatalogue.class));
    }

    @Test
    void samePackAndResourceIdsWithChangedPayloadCannotReuseCache() {
        AtomicInteger reads = new AtomicInteger();
        var first = context(vanilla, WorldPresets.NORMAL, resources("same-pack", "{\"revision\":1}", reads)).identity();
        var second = context(vanilla, WorldPresets.NORMAL, resources("same-pack", "{\"revision\":2}", reads)).identity();
        var same = context(vanilla, WorldPresets.NORMAL, resources("same-pack", "{\"revision\":1}", reads)).identity();
        assertReusable(first);
        assertReusable(second);
        assertEquals(first.registryDigest(), second.registryDigest());
        assertNotEquals(first.dataPacks(), second.dataPacks());
        assertNotEquals(first.shortKey(), second.shortKey());
        assertEquals(first, same);
    }

    @Test
    void resourcePriorityAndMergedLowerPriorityContentsBothMatter() throws IOException {
        AtomicInteger reads = new AtomicInteger();
        MemoryPack low = pack("low", "old", reads);
        MemoryPack high = pack("high", "winner", reads);
        String first = WorldgenContentFingerprint.resources(resourceManager(low, high));
        String reversed = WorldgenContentFingerprint.resources(resourceManager(high, low));
        String changedLow = WorldgenContentFingerprint.resources(
                resourceManager(pack("low", "new", reads), high));
        assertNotEquals(first, reversed);
        assertNotEquals(first, changedLow, "merged tag/injector inputs must include lower stack layers");
        assertEquals(6, reads.get());
    }

    @Test
    void identityAndFingerprintSnapshotContentOnlyOnceEvenUnderConcurrentAccess() throws Exception {
        AtomicInteger reads = new AtomicInteger();
        AtomicInteger managers = new AtomicInteger();
        ResourceManager resources = resources("same-pack", "payload", reads);
        WorldgenContext context = context(vanilla, WorldPresets.NORMAL, () -> {
            managers.incrementAndGet();
            return resources;
        });
        try (var executor = Executors.newFixedThreadPool(6)) {
            List<java.util.concurrent.Callable<WorldIdentity>> calls = new ArrayList<>();
            for (int i = 0; i < 24; ++i) calls.add(() -> {
                assertEquals(context.fingerprint(), context.identity().shortKey());
                return context.identity();
            });
            for (var result : executor.invokeAll(calls)) assertSame(context.identity(), result.get());
        }
        assertReusable(context.identity());
        assertSame(context.fingerprint(), context.fingerprint());
        assertEquals(1, managers.get());
        assertEquals(1, reads.get());
    }

    @Test
    void unreadableOrMissingResourcesGiveStablePerContextButNonReusableKeys() {
        AtomicInteger opens = new AtomicInteger();
        MemoryPack broken = new MemoryPack("broken", Map.of(resourcePath(), () -> {
            opens.incrementAndGet();
            throw new IOException("identity test read failure");
        }));
        ResourceManager resources = resourceManager(broken);
        var first = context(vanilla, WorldPresets.NORMAL, resources);
        var second = context(vanilla, WorldPresets.NORMAL, resources);
        assertNotEquals(first.fingerprint(), second.fingerprint());
        assertSame(first.identity(), first.identity());
        assertTrue(first.identity().dataPacks().startsWith("unavailable:"));
        assertEquals(2, opens.get(), "failed reads are not retried per identity/fingerprint call");
        var missingA = context(vanilla, WorldPresets.NORMAL, () -> null);
        var missingB = context(vanilla, WorldPresets.NORMAL, () -> null);
        assertNotEquals(missingA.fingerprint(), missingB.fingerprint());
    }

    @Test
    void unindexableCustomPackKeepsContextUsableWithANonReusableKey(@TempDir Path root) {
        var custom = new PathPackResources(new PackLocationInfo("custom-pack", Component.empty(),
                PackSource.WORLD, Optional.empty()), root) {};
        var resources = resourceManager(custom);
        var first = context(vanilla, WorldPresets.NORMAL, resources);
        var second = context(vanilla, WorldPresets.NORMAL, resources);
        assertTrue(first.identity().dataPacks().startsWith("unavailable:"));
        assertNotEquals(first.fingerprint(), second.fingerprint());
        assertSame(first.identity(), first.identity());
    }

    @Test
    void codecFailureDoesNotCollapseToACommonFallbackKey() {
        LevelStem normal = stem(vanilla, WorldPresets.NORMAL);
        // Legacy RegistryFileCodec inlines values when the registry owner is absent.
        // A second real load supplies different owners, so the original generator's holders fail to encode.
        var foreignOps = RegistryOps.create(JsonOps.INSTANCE, secondVanilla.compositeAccess());
        assertTrue(ChunkGenerator.CODEC.encodeStart(foreignOps, normal.generator()).error().isPresent(),
                "The vanilla generator codec must reject holders from a different registry load");
        var first = new WorldgenContext(new WorldOptions(42L, true, false), normal, secondVanilla,
                WorldDataConfiguration.DEFAULT, Proxy.NO_PROXY, null, null, WorldgenContextIdentityTest::emptyResources);
        var second = new WorldgenContext(new WorldOptions(42L, true, false), normal, secondVanilla,
                WorldDataConfiguration.DEFAULT, Proxy.NO_PROXY, null, null, WorldgenContextIdentityTest::emptyResources);
        var firstIdentity = first.identity();
        var secondIdentity = second.identity();
        assertTrue(firstIdentity.generationDigest().startsWith("unavailable:"));
        assertTrue(secondIdentity.generationDigest().startsWith("unavailable:"));
        assertNotEquals(firstIdentity.generationDigest(), secondIdentity.generationDigest());
        String firstFingerprint = first.fingerprint();
        assertNotEquals(firstFingerprint, second.fingerprint());
        assertSame(firstIdentity, first.identity());
        assertEquals(firstFingerprint, first.fingerprint());
    }

    @Test
    void firstAndCachedSnapshotCostsAreMeasuredAgainstRealVanillaData() throws IOException {
        // Independently enumerate and drain the real manager before timing. This validates
        // coverage and byte totals, but deliberately makes this a warm, not cold-disk, timing.
        var expectedStacks = realVanillaStacks();
        long expectedFiles = expectedStacks.values().stream().mapToLong(List::size).sum();
        long expectedBytes = 0;
        assertFalse(expectedStacks.isEmpty(), "real vanilla server data must be present");
        for (String path : new String[] {"worldgen/biome/", "structure/", "tags/", "recipe/", "advancement/"}) {
            assertTrue(expectedStacks.keySet().stream().anyMatch(id -> id.getPath().startsWith(path)),
                    "complete vanilla data coverage must include " + path);
        }
        for (var stack : expectedStacks.values()) {
            for (Resource resource : stack) {
                try (InputStream input = resource.open()) {
                    expectedBytes += input.transferTo(OutputStream.nullOutputStream());
                }
            }
        }
        assertTrue(expectedBytes > 0, "real resource payload bytes must be present");

        CountingResources resources = new CountingResources(vanillaResources);
        long started = System.nanoTime();
        WorldgenContext context = context(vanilla, WorldPresets.NORMAL, resources);
        assertReusable(context.identity());
        long snapshotDone = System.nanoTime();
        ResourceIo snapshotIo = resources.snapshot();
        assertEquals(1, snapshotIo.packListings(), "one ordered pack enumeration per identity");
        assertEquals(0, snapshotIo.stackListings(), "invalid empty-root listings must not be used");
        assertEquals(expectedStacks.size(), snapshotIo.stackReads(), "each complete candidate ID must be resolved through the manager");
        assertEquals(expectedStacks.size(), snapshotIo.paths(), "all actual resource paths must be enumerated");
        assertEquals(expectedFiles, snapshotIo.files(), "all layers of the actual resource stacks must be listed");
        assertEquals(expectedFiles, snapshotIo.opens(), "every listed resource layer must actually be opened");
        assertEquals(snapshotIo.opens(), snapshotIo.closes(), "all opened payload streams must be closed");
        assertEquals(expectedFiles, snapshotIo.eofs(), "all resource layers must be read through EOF");
        assertEquals(expectedBytes, snapshotIo.bytes(), "digest must consume every byte of the real vanilla data");
        long cachedStarted = System.nanoTime();
        for (int i = 0; i < 10_000; ++i) {
            context.identity();
            context.fingerprint();
        }
        long cachedDone = System.nanoTime();
        assertEquals(snapshotIo, resources.snapshot(), "10000 cached lookups must add no listing, open, read or close IO");
        System.out.printf("Worldgen identity real vanilla (warm): first snapshot %.3f ms, 10000 cached lookups %.3f ms; "
                        + "paths=%d files=%d bytes=%d opens=%d closes=%d EOFs=%d%n",
                (snapshotDone - started) / 1_000_000.0, (cachedDone - cachedStarted) / 1_000_000.0,
                snapshotIo.paths(), snapshotIo.files(), snapshotIo.bytes(), snapshotIo.opens(), snapshotIo.closes(),
                snapshotIo.eofs());
    }

    private static Map<ResourceLocation, List<Resource>> realVanillaStacks() throws IOException {
        Map<ResourceLocation, List<Resource>> result = new java.util.TreeMap<>();
        // Independent oracle: walk vanilla's public raw namespace roots, rather than using
        // the production resource-index helper or invalid empty listResourceStacks paths.
        try (var packs = vanillaResources.listPacks()) {
            for (var pack : packs.toList()) {
                var vanillaPack = assertInstanceOf(VanillaPackResources.class, pack);
                for (String namespace : pack.getNamespaces(PackType.SERVER_DATA)) {
                    List<Path> roots = new ArrayList<>();
                    vanillaPack.listRawPaths(PackType.SERVER_DATA,
                            ResourceLocation.fromNamespaceAndPath(namespace, "world_preview_test_oracle"),
                            probe -> roots.add(probe.getParent()));
                    for (Path root : roots) {
                        if (!Files.exists(root)) continue;
                        try (var paths = Files.walk(root)) {
                            for (Path file : paths.filter(Files::isRegularFile).toList()) {
                                ResourceLocation id = ResourceLocation.tryBuild(namespace,
                                        root.relativize(file).toString().replace('\\', '/'));
                                if (id != null) result.put(id, vanillaResources.getResourceStack(id));
                            }
                        }
                    }
                }
            }
        }
        return result;
    }

    private static LayeredRegistryAccess<RegistryLayer> load(Map<ResourceLocation, byte[]> overrides) {
        List<PackResources> packs = new ArrayList<>();
        packs.add(ServerPacksSource.createVanillaPackSource());
        if (!overrides.isEmpty()) {
            Map<ResourceLocation, IoSupplier<InputStream>> files = overrides.entrySet().stream().collect(Collectors.toMap(
                    Map.Entry::getKey, entry -> () -> new ByteArrayInputStream(entry.getValue())));
            packs.add(new MemoryPack("identity-test-override", files));
        }
        var resources = new MultiPackResourceManager(PackType.SERVER_DATA, packs);
        openedResources.add(resources);
        var layered = RegistryLayer.createRegistryAccess();
        var staticAccess = layered.compositeAccess();
        // No public static-tag update helper exists on this version; RegistryDataLoader binds
        // the tags of every dynamic registry it loads, which is all this fixture needs.
        var loaded = RegistryDataLoader.load(resources, staticAccess, RegistryDataLoader.WORLDGEN_REGISTRIES);
        return layered.replaceFrom(RegistryLayer.WORLDGEN, loaded);
    }

    private static JsonObject readJson(ResourceLocation path) {
        try (var reader = vanillaResources.getResource(path).orElseThrow().openAsReader()) {
            return JsonParser.parseReader(reader).getAsJsonObject();
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private static LevelStem stem(LayeredRegistryAccess<RegistryLayer> registries, ResourceKey<WorldPreset> preset) {
        return registries.compositeAccess().registryOrThrow(Registries.WORLD_PRESET).getHolderOrThrow(preset)
                .value().overworld().orElseThrow();
    }

    private static WorldgenContext context(LayeredRegistryAccess<RegistryLayer> registries,
                                           ResourceKey<WorldPreset> preset, ResourceManager resources) {
        return context(registries, preset, () -> resources);
    }

    private static WorldgenContext context(LayeredRegistryAccess<RegistryLayer> registries,
                                           ResourceKey<WorldPreset> preset, Supplier<? extends ResourceManager> resources) {
        return new WorldgenContext(new WorldOptions(42L, true, false), stem(registries, preset), registries,
                WorldDataConfiguration.DEFAULT, Proxy.NO_PROXY, null, null, resources);
    }

    private static void assertReusable(WorldIdentity identity) {
        assertFalse(identity.generationDigest().startsWith("unavailable:"), "generator/dimension codec must succeed");
        assertFalse(identity.registryDigest().startsWith("unavailable:"), "all vanilla registry payloads must encode");
        assertFalse(identity.dataPacks().startsWith("unavailable:"), "resource snapshot must succeed");
    }

    private static Registry<DensityFunction> densityRegistry(boolean reverse, float firstValue) {
        var registry = new MappedRegistry<>(Registries.DENSITY_FUNCTION, Lifecycle.stable());
        String[] names = reverse ? new String[] {"b", "a"} : new String[] {"a", "b"};
        for (String name : names) Registry.register(registry, "identity_test:" + name,
                DensityFunctions.constant(name.equals("a") ? firstValue : 3F));
        return registry.freeze();
    }

    private static Registry<MultiNoiseBiomeSourceParameterList> parameterRegistry(MultiNoiseBiomeSourceParameterList value) {
        var registry = new MappedRegistry<>(Registries.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST, Lifecycle.stable());
        Registry.register(registry, "identity_test:parameters", value);
        return registry.freeze();
    }

    private static Registry<String> stringRegistry(ResourceKey<Registry<String>> key, String payload) {
        var registry = new MappedRegistry<>(key, Lifecycle.stable());
        Registry.register(registry, "identity_test:entry", payload);
        return registry.freeze();
    }

    private static <T> List<HolderLookup.RegistryLookup<?>> lookups(Registry<T> registry) {
        return List.of(registry.asLookup());
    }

    public static final class ServerPayloadCatalogue {
        public static List<RegistryDataLoader.RegistryData<?>> getDynamicRegistries() {
            return payloadCatalogue(Codec.STRING);
        }
    }
    public static final class LossyNetworkCatalogue {
        public static List<RegistryDataLoader.RegistryData<?>> getDynamicRegistries() {
            return payloadCatalogue(com.mojang.serialization.MapCodec.unit("network-placeholder").codec());
        }
    }
    private static List<RegistryDataLoader.RegistryData<?>> payloadCatalogue(Codec<String> codec) {
        var key = ResourceKey.<String>createRegistryKey(ResourceLocation.parse("identity_test:server_payload"));
        return List.of(new RegistryDataLoader.RegistryData<>(key, codec, false));
    }

    public static final class MissingCatalogue {}
    public static final class ThrowingCatalogue {
        public static Object getDynamicRegistries() { throw new IllegalStateException("test catalogue failure"); }
    }
    public static final class InvalidCatalogue {
        public static Object getDynamicRegistries() { return List.of("not registry data"); }
    }

    private static String registryDigest(Registry<DensityFunction> registry) {
        HolderLookup.Provider provider = HolderLookup.Provider.create(java.util.stream.Stream.of(registry.asLookup()));
        return WorldgenContentFingerprint.registries(lookups(registry), provider);
    }

    private static ResourceManager emptyResources() {
        return resourceManager();
    }

    private static ResourceManager resources(String pack, String payload, AtomicInteger reads) {
        return resourceManager(pack(pack, payload, reads));
    }

    private static MemoryPack pack(String pack, String payload, AtomicInteger reads) {
        return new MemoryPack(pack, Map.of(resourcePath(), () -> {
            reads.incrementAndGet();
            return new ByteArrayInputStream(payload.getBytes(StandardCharsets.UTF_8));
        }));
    }

    private static ResourceLocation resourcePath() {
        return ResourceLocation.parse("identity_test:custom_worldgen/config.json");
    }

    private static ResourceManager resourceManager(PackResources... packs) {
        var result = new MultiPackResourceManager(PackType.SERVER_DATA, List.of(packs));
        openedResources.add(result);
        return result;
    }

    private record ResourceIo(long packListings, long stackListings, long stackReads, long paths, long files,
                              long opens, long reads, long bytes, long eofs, long closes) {}

    /** Borrow the real manager; wrap only returned resource streams, not its data or priority. */
    private static final class CountingResources implements WorldgenResourceIndex.ManagerDelegate {
        private final ResourceManager delegate;
        private long packListings;
        private long stackListings;
        private long stackReads;
        private long paths;
        private long files;
        private long opens;
        private long reads;
        private long bytes;
        private long eofs;
        private long closes;

        private CountingResources(ResourceManager delegate) { this.delegate = delegate; }

        ResourceIo snapshot() {
            return new ResourceIo(packListings, stackListings, stackReads, paths, files, opens, reads, bytes, eofs, closes);
        }

        private Resource counted(Resource resource) {
            return new Resource(resource.source(), () -> {
                InputStream original = resource.open();
                ++opens;
                return new FilterInputStream(original) {
                    private boolean eof;
                    private boolean closed;

                    private void recordRead(int count) {
                        ++reads;
                        if (count >= 0) bytes += count;
                        else if (!eof) {
                            eof = true;
                            ++eofs;
                        }
                    }

                    @Override public int read() throws IOException {
                        int value = in.read();
                        recordRead(value < 0 ? -1 : 1);
                        return value;
                    }

                    @Override public int read(byte[] buffer, int offset, int length) throws IOException {
                        int count = in.read(buffer, offset, length);
                        recordRead(count);
                        return count;
                    }

                    @Override public void close() throws IOException {
                        if (!closed) {
                            closed = true;
                            in.close();
                            ++closes;
                        }
                    }
                };
            }, resource::metadata);
        }

        @Override public ResourceManager indexedDelegate() { return delegate; }
        @Override public Set<String> getNamespaces() { return delegate.getNamespaces(); }
        @Override public Optional<Resource> getResource(ResourceLocation id) {
            return delegate.getResource(id).map(this::counted);
        }
        @Override public List<Resource> getResourceStack(ResourceLocation id) {
            ++stackReads;
            var stack = delegate.getResourceStack(id);
            if (!stack.isEmpty()) ++paths;
            files += stack.size();
            return stack.stream().map(this::counted).toList();
        }
        @Override public Map<ResourceLocation, Resource> listResources(String path, Predicate<ResourceLocation> selector) {
            return delegate.listResources(path, selector).entrySet().stream().collect(Collectors.toMap(
                    Map.Entry::getKey, entry -> counted(entry.getValue())));
        }
        @Override public Map<ResourceLocation, List<Resource>> listResourceStacks(String path, Predicate<ResourceLocation> selector) {
            ++stackListings;
            var result = delegate.listResourceStacks(path, selector);
            paths += result.size();
            files += result.values().stream().mapToLong(List::size).sum();
            return result.entrySet().stream().collect(Collectors.toMap(Map.Entry::getKey,
                    entry -> entry.getValue().stream().map(this::counted).toList()));
        }
        @Override public Stream<PackResources> listPacks() {
            ++packListings;
            return delegate.listPacks();
        }
    }

    private record MemoryPack(String packId, Map<ResourceLocation, IoSupplier<InputStream>> files)
            implements WorldgenResourceIndex.CompletePack {
        @Override public Set<ResourceLocation> completeServerDataIds() { return files.keySet(); }
        @Override public PackLocationInfo location() {
            return new PackLocationInfo(packId, Component.literal(packId), PackSource.WORLD, Optional.empty());
        }
        @Override public IoSupplier<InputStream> getRootResource(String... path) { return null; }
        @Override public <T> T getMetadataSection(MetadataSectionSerializer<T> type) { return null; }
        @Override public IoSupplier<InputStream> getResource(PackType type, ResourceLocation id) { return files.get(id); }
        @Override public Set<String> getNamespaces(PackType type) {
            return files.keySet().stream().map(ResourceLocation::getNamespace).collect(Collectors.toSet());
        }
        @Override public void listResources(PackType type, String namespace, String path, ResourceOutput output) {
            files.forEach((id, supplier) -> {
                if (id.getNamespace().equals(namespace) && (path.isEmpty() || id.getPath().startsWith(path + "/"))) {
                    output.accept(id, supplier);
                }
            });
        }
        @Override public void close() {}
    }

}
