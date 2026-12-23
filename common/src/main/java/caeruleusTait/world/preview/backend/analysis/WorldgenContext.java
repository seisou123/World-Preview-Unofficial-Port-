package caeruleusTait.world.preview.backend.analysis;

import caeruleusTait.world.preview.WorldPreview;
import caeruleusTait.world.preview.backend.worker.SampleUtils;
import caeruleusTait.world.preview.backend.runtime.PreviewRuntimeInputs;
import caeruleusTait.world.preview.backend.runtime.PreviewRuntimeCache;
import caeruleusTait.world.preview.backend.runtime.UserPackSnapshot;
import caeruleusTait.world.preview.backend.worker.gpu.GpuPolicy;
import caeruleusTait.world.preview.compat.ChunkGeneratorAdapter;
import net.minecraft.core.LayeredRegistryAccess;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.RegistryLayer;
import net.minecraft.server.packs.resources.CloseableResourceManager;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.levelgen.WorldOptions;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.net.Proxy;
import java.nio.file.Path;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

public final class WorldgenContext implements AutoCloseable {
    private final WorldOptions worldOptions;
    private final LevelStem levelStem;
    private final DimensionType dimensionType;
    private final ChunkGenerator chunkGenerator;
    private final LayeredRegistryAccess<RegistryLayer> registryAccess;
    private final WorldDataConfiguration worldDataConfiguration;
    private final Proxy proxy;
    private final Path tempDataPackDir;
    private final MinecraftServer server;
    private PreviewRuntimeInputs runtimeInputs;
    private UserPackSnapshot.Lease runtimeInputsLease;
    private volatile boolean contextClosed;
    private volatile SampleUtils sampleUtils;
    private volatile boolean ownsSampleUtils = true;
    private volatile ChunkGeneratorAdapter chunkGeneratorAdapter;
    private volatile WorldIdentity identity;
    private volatile String fingerprint;
    private final Supplier<? extends ResourceManager> identityResources;
    private final String nonReusableRevision = "unavailable:" + UUID.randomUUID();

    public WorldgenContext(
            WorldOptions worldOptions,
            LevelStem levelStem,
            LayeredRegistryAccess<RegistryLayer> registryAccess,
            WorldDataConfiguration worldDataConfiguration,
            Proxy proxy,
            @Nullable Path tempDataPackDir,
            @Nullable MinecraftServer server
    ) {
        this(worldOptions, levelStem, registryAccess, worldDataConfiguration, proxy, tempDataPackDir, server, null);
    }

    /** Borrowed resource source; useful when registries exist before a sampler/server is constructed. */
    WorldgenContext(
            WorldOptions worldOptions,
            LevelStem levelStem,
            LayeredRegistryAccess<RegistryLayer> registryAccess,
            WorldDataConfiguration worldDataConfiguration,
            Proxy proxy,
            @Nullable Path tempDataPackDir,
            @Nullable MinecraftServer server,
            @Nullable Supplier<? extends ResourceManager> identityResources
    ) {
        this(worldOptions, levelStem, registryAccess, worldDataConfiguration, proxy, tempDataPackDir, server,
                identityResources, null);
    }

    /** Compatibility overload: existing public and identity-resource constructors keep their contracts. */
    public WorldgenContext(
            WorldOptions worldOptions, LevelStem levelStem, LayeredRegistryAccess<RegistryLayer> registryAccess,
            WorldDataConfiguration worldDataConfiguration, Proxy proxy, @Nullable Path tempDataPackDir,
            @Nullable MinecraftServer server, @Nullable Supplier<? extends ResourceManager> identityResources,
            @Nullable PreviewRuntimeInputs runtimeInputs
    ) {
        this.worldOptions = Objects.requireNonNull(worldOptions, "worldOptions");
        this.levelStem = Objects.requireNonNull(levelStem, "levelStem");
        this.registryAccess = Objects.requireNonNull(registryAccess, "registryAccess");
        this.worldDataConfiguration = Objects.requireNonNull(worldDataConfiguration, "worldDataConfiguration");
        this.proxy = Objects.requireNonNull(proxy, "proxy");
        this.tempDataPackDir = tempDataPackDir;
        this.server = server;
        this.runtimeInputs = runtimeInputs;
        this.identityResources = identityResources != null ? identityResources
                : () -> this.server != null ? this.server.getResourceManager() : resourceManager();
        this.dimensionType = levelStem.type().value();
        this.chunkGenerator = levelStem.generator();
        this.runtimeInputsLease = runtimeInputs == null ? null : runtimeInputs.retain();
    }

    public SampleUtils createSampleUtils() throws IOException {
        return createSampleUtilsForSetup(null);
    }

    /** Only the live setup passes a publication transaction; derived samplers do not inherit it. */
    public SampleUtils createSampleUtilsForSetup(@Nullable PreviewRuntimeCache.Setup runtimeSetup) throws IOException {
        if (contextClosed) throw new IOException("Worldgen context is closed");
        SampleUtils su = sampleUtils;
        if (su != null) return su;
        synchronized (this) {
            if (contextClosed) throw new IOException("Worldgen context is closed");
            su = sampleUtils;
            if (su != null) return su;
            sampleUtils = su = createSampleUtils(worldOptions, runtimeSetup);
            // SampleUtils has finished mod injection and made its resource manager available.
            // Snapshot once during setup, before the live preview's render-thread cache lookup.
            identity();
            return su;
        }
    }

    public SampleUtils createSampleUtils(long seed) throws IOException {
        return createSampleUtils(worldOptions.withSeed(java.util.OptionalLong.of(seed)), null);
    }

    private SampleUtils createSampleUtils(WorldOptions options, @Nullable PreviewRuntimeCache.Setup runtimeSetup) throws IOException {
        // Analysis, seed search and structure probes build their samplers here,
        // outside WorkManager; push the live "GPU acceleration" setting before
        // any scanner can be created.
        final WorldPreview preview = WorldPreview.get();
        if (preview != null && preview.cfg() != null) {
            GpuPolicy.configure(preview.cfg().gpuAcceleration);
        }
        LevelHeightAccessor height = LevelHeightAccessor.create(dimensionType.minY(), dimensionType.height());
        PreviewRuntimeInputs inputs;
        UserPackSnapshot.Lease building;
        synchronized (this) {
            inputs = runtimeInputs();
            building = inputs == null ? null : inputs.retain();
        }
        try (building) {
            return SampleUtils.createForWorldgen(
                    server, chunkGenerator.getBiomeSource(), chunkGenerator, registryAccess, options,
                    levelStem, height, worldDataConfiguration, proxy, tempDataPackDir, inputs, runtimeSetup);
        }
    }

    synchronized PreviewRuntimeInputs runtimeInputs() throws IOException {
        if (contextClosed) throw new IOException("Worldgen context is closed");
        if (server != null) return null;
        if (runtimeInputs == null) {
            UserPackSnapshot snapshot = UserPackSnapshot.capture(tempDataPackDir);
            runtimeInputs = new PreviewRuntimeInputs(snapshot);
            runtimeInputsLease = runtimeInputs.retain();
            snapshot.close(); // context lease now owns the compatibility-path snapshot
        }
        return runtimeInputs;
    }

    public synchronized WorldgenContext createSeedContext(long seed, LevelStem seedLevelStem) {
        PreviewRuntimeInputs inherited;
        try { inherited = runtimeInputs(); }
        catch (IOException e) { throw new java.io.UncheckedIOException(e); }
        return new WorldgenContext(
                worldOptions.withSeed(java.util.OptionalLong.of(seed)),
                Objects.requireNonNull(seedLevelStem, "seedLevelStem"),
                registryAccess,
                worldDataConfiguration,
                proxy,
                tempDataPackDir,
                server,
                identityResources,
                inherited
        );
    }

    public SeedContextCache<WorldgenContext> createSeedContextCache() {
        return new SeedContextCache<>(seed -> createSeedContext(seed, levelStem));
    }

    public SeedContextCache<SampleUtils> createSampleUtilsCache() {
        return new SeedContextCache<>(seed -> {
            try {
                return createSampleUtils(seed);
            } catch (IOException error) {
                throw new IllegalStateException("unable to create sampler for seed " + seed, error);
            }
        });
    }

    public long seed() {
        return worldOptions.seed();
    }

    public String dimension() {
        return levelStem.type().unwrapKey().map(key -> key.identifier().toString()).orElse("unknown");
    }

    public String fingerprint() {
        // Lineage key for in-memory result checks (search viewport, waypoints).
        // The full world identity's short key covers datapacks, the registry
        // digest and compat configuration, so results produced under a
        // different datapack or mod layout are rejected instead of silently
        // reused; the value is never persisted, so the format change is safe.
        String key = fingerprint;
        if (key == null) {
            synchronized (this) {
                key = fingerprint;
                if (key == null) fingerprint = key = identity().shortKey();
            }
        }
        return key;
    }

    /**
     * Full identity of this world generation configuration (seed, dimension,
     * encoded generator/dimension configuration, loaded dynamic registry payloads,
     * ordered datapack contents and compat configuration). Computed once after
     * sampler setup, or lazily on first use when there is no sampler. Failed
     * snapshots remain context-local safe misses, including on subsequent calls.
     */
    public WorldIdentity identity() {
        WorldIdentity id = identity;
        if (id == null) {
            synchronized (this) {
                id = identity;
                if (id == null) {
                    identity = id = computeIdentity();
                }
            }
        }
        return id;
    }

    private WorldIdentity computeIdentity() {
        final long started = System.nanoTime();
        long generationDone = started;
        long registriesDone = started;
        String generationDigest = nonReusableRevision;
        String registryDigest = nonReusableRevision;
        String dataPacks = nonReusableRevision;
        try {
            var composite = registryAccess.compositeAccess();
            generationDigest = WorldgenContentFingerprint.generation(levelStem, worldOptions, composite);
            generationDone = System.nanoTime();
            registryDigest = WorldgenContentFingerprint.registries(
                    registryAccess.getAccessFrom(RegistryLayer.WORLDGEN), composite);
            registriesDone = System.nanoTime();
            ResourceManager resources = Objects.requireNonNull(identityResources.get(),
                    "Worldgen identity requires the loaded server-data resources");
            dataPacks = WorldgenContentFingerprint.dataPacks(worldDataConfiguration, resources, composite);
        } catch (Exception | LinkageError e) {
            // A missing codec, partial encoding, unavailable manager or unreadable file must
            // never turn multiple contexts into the same generic \"none\" cache identity.
            org.slf4j.LoggerFactory.getLogger(WorldgenContext.class).warn(
                    "Worldgen cache identity is context-local because its content snapshot failed", e);
        } finally {
            long finished = System.nanoTime();
            org.slf4j.LoggerFactory.getLogger(WorldgenContext.class).debug(
                    "Worldgen identity snapshot: generator={}ms, registries={}ms, resources={}ms, total={}ms",
                    (generationDone - started) / 1_000_000.0,
                    (registriesDone - generationDone) / 1_000_000.0,
                    (finished - registriesDone) / 1_000_000.0, (finished - started) / 1_000_000.0);
        }
        String compatProfile;
        try {
            caeruleusTait.world.preview.WorldPreview preview = caeruleusTait.world.preview.WorldPreview.get();
            caeruleusTait.world.preview.WorldPreviewConfig cfg = preview != null ? preview.cfg() : null;
            compatProfile = cfg == null ? "n/a"
                    : (cfg.autoDetectMods ? "auto" : "manual")
                        + "|" + cfg.activeCompatProfile
                        + "|" + (cfg.disabledCompatMods == null ? "" :
                            cfg.disabledCompatMods.stream().sorted().reduce((a, b) -> a + "," + b).orElse(""));
        } catch (Exception | LinkageError e) {
            compatProfile = nonReusableRevision;
        }
        return WorldIdentity.of(
                seed(),
                dimension(),
                levelStem.generator().getClass().getName(),
                dataPacks,
                registryDigest,
                compatProfile,
                generationDigest
        );
    }

    public WorldOptions worldOptions() {
        return worldOptions;
    }

    public LevelStem levelStem() {
        return levelStem;
    }

    public DimensionType dimensionType() {
        return dimensionType;
    }

    public ChunkGenerator chunkGenerator() {
        return chunkGenerator;
    }

    public BiomeSource biomeSource() {
        // Read through the generator: Lithostitched wraps the source during the
        // preview's dummy-server setup, after this context was constructed.
        return chunkGenerator.getBiomeSource();
    }

    public LayeredRegistryAccess<RegistryLayer> registryAccess() {
        return registryAccess;
    }

    public WorldDataConfiguration worldDataConfiguration() {
        return worldDataConfiguration;
    }

    public Proxy proxy() {
        return proxy;
    }

    public @Nullable Path tempDataPackDir() {
        return tempDataPackDir;
    }

    public @Nullable MinecraftServer server() {
        return server;
    }

    public @Nullable CloseableResourceManager resourceManager() {
        return sampleUtils == null ? null : sampleUtils.resourceManager();
    }

    /**
     * Returns the chunk generator adapter selected for this context's chunk generator.
     * The adapter is lazily initialized on first access.
     *
     * @return the ChunkGeneratorAdapter
     */
    public ChunkGeneratorAdapter chunkGeneratorAdapter() {
        ChunkGeneratorAdapter adapter = chunkGeneratorAdapter;
        if (adapter == null) {
            synchronized (this) {
                adapter = chunkGeneratorAdapter;
                if (adapter == null) {
                    adapter = chunkGeneratorAdapter =
                            caeruleusTait.world.preview.compat.ModCompatRegistry.getInstance()
                                    .selectAdapter(chunkGenerator, this);
                }
            }
        }
        return adapter;
    }

    /**
     * Sets the chunk generator adapter explicitly. Used when the adapter is
     * selected outside this context (e.g., in SampleUtils.createForWorldgen).
     *
     * @param adapter the adapter to set
     */
    public void setChunkGeneratorAdapter(ChunkGeneratorAdapter adapter) {
        this.chunkGeneratorAdapter = adapter;
    }

    /**
     * Relinquishes ownership of the lazily-created {@link SampleUtils} so that
     * {@link #close()} will not close it. Callers that take responsibility for
     * closing the sampler themselves (e.g. {@code WorkManager} for the shared
     * live-preview sampler) should invoke this after obtaining the sampler.
     */
    public void disownSampleUtils() {
        ownsSampleUtils = false;
    }

    @Override
    public synchronized void close() throws Exception {
        if (contextClosed) return;
        contextClosed = true;
        try {
            if (ownsSampleUtils && sampleUtils != null) {
                sampleUtils.close();
                sampleUtils = null;
            }
        } finally {
            if (runtimeInputsLease != null) {
                runtimeInputsLease.close();
                runtimeInputsLease = null;
            }
        }
    }
}
