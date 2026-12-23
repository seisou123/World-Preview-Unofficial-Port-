// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker;

import caeruleusTait.world.preview.WorldPreview;
import caeruleusTait.world.preview.WorldPreviewConfig;
import caeruleusTait.world.preview.backend.PreviewSetupProgress;
import caeruleusTait.world.preview.backend.WorkManager;
import caeruleusTait.world.preview.backend.runtime.PreviewRuntimeCache;
import caeruleusTait.world.preview.backend.runtime.PreviewRuntimeInputs;
import caeruleusTait.world.preview.backend.runtime.UserPackSnapshot;
import caeruleusTait.world.preview.backend.storage.PreviewLevel;
import caeruleusTait.world.preview.backend.stubs.DummyMinecraftServer;
import caeruleusTait.world.preview.backend.stubs.DummyServerLevelData;
import caeruleusTait.world.preview.backend.worker.gpu.GpuClimateSampler26;
import caeruleusTait.world.preview.backend.worker.gpu.GpuHeightScan26;
import caeruleusTait.world.preview.backend.worker.gpu.GpuPolicy;
import caeruleusTait.world.preview.backend.stubs.EmptyAquifer;
import caeruleusTait.world.preview.backend.stubs.IntersectionAquifer;
import caeruleusTait.world.preview.compat.LithostitchedCompat;
import caeruleusTait.world.preview.compat.ModCompatRegistry;
import caeruleusTait.world.preview.mixin.MinecraftServerAccessor;
import caeruleusTait.world.preview.mixin.NoiseBasedChunkGeneratorAccessor;
import com.mojang.datafixers.DataFixer;
import com.mojang.datafixers.util.Pair;
import com.mojang.serialization.Lifecycle;
import net.minecraft.util.Util;
import net.minecraft.core.*;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.Identifier;
import net.minecraft.server.*;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.progress.LevelLoadListener;
import net.minecraft.server.packs.repository.PackRepository;
import net.minecraft.server.packs.resources.CloseableResourceManager;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.world.Difficulty;
import net.minecraft.world.level.*;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.biome.NoiseBiomeResolver;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.flag.FeatureFlags;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.levelgen.*;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensitySamplerSet;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.material.rule.BlockRule;
import net.minecraft.world.level.levelgen.material.rule.MaterialRule;
import net.minecraft.world.level.levelgen.material.rule.SequenceRule;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureCheck;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import net.minecraft.world.level.storage.DerivedLevelData;
import net.minecraft.world.level.storage.LevelStorageSource;
import net.minecraft.world.level.storage.LevelDataAndDimensions;
import net.minecraft.world.level.storage.PrimaryLevelData;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.File;
import java.io.IOException;
import java.net.Proxy;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static caeruleusTait.world.preview.WorldPreview.LOGGER;
import static net.minecraft.core.registries.Registries.LEVEL_STEM;

public class SampleUtils implements AutoCloseable {
    private static final long EXECUTOR_SHUTDOWN_SECONDS = 5;
    private static final String C2ME_MOD_ID = "c2me";
    private static final String C2ME_CHUNK_SYSTEM_MOD_ID = "c2me-rewrites-chunk-system";
    static final int MIN_CLIMATE_BATCH_POINTS = 768;

    private final Path tempDir;
    private final DataFixer dataFixer;
    private final LevelStorageSource.LevelStorageAccess levelStorageAccess;
    private final LevelHeightAccessor levelHeightAccessor;
    private final CloseableResourceManager resourceManager;
    private final BiomeSource biomeSource;
    private final RandomState randomState;
    /** Shared immutable fallback for unsupported graphs and calls outside a preview batch. */
    private final Climate.Sampler climateSampler;
    private volatile Boolean batchClimateSupported;
    private final ChunkGenerator chunkGenerator;
    private final RegistryAccess registryAccess;
    private final ChunkGeneratorStructureState chunkGeneratorStructureState;
    private final StructureCheck structureCheck;
    private final StructureManager structureManager;
    private final StructureTemplateManager structureTemplateManager;
    private final PreviewLevel previewLevel;
    private final Registry<Structure> structureRegistry;
    private final ResourceKey<Level> dimension;
    private final NoiseGeneratorSettings noiseGeneratorSettings;
    private final MinecraftServer minecraftServer;
    private final ServerLevel serverLevel;
    /** First dummy ServerLevel created only to fire constructor mixins; closed in close(). */
    private final ServerLevel mixinBootstrapLevel;
    private final WorldPreviewConfig cfg;
    /** Lazily created GPU height scanner; null when unavailable. */
    private GpuHeightScan26 gpuHeightScan;
    private boolean gpuHeightScanTried;
    /** Executors created by this SampleUtils (dummy-server path); shut down in close(). */
    private final List<ExecutorService> ownedExecutors = new ArrayList<>();
    /**
     * When true, close() must close resourceManager/levelStorageAccess when they
     * are not owned by {@link PreviewRuntimeCache} (dummy path).  The real
     * server path borrows the running server's resources and never closes them.
     */
    private final boolean ownsResourceManager;
    /**
     * Cached dummy runtime borrowed from {@link PreviewRuntimeCache}.  Its
     * resource manager, level storage and temp world are owned by the cache and
     * stay open across setups, so close() must leave them alone.
     */
    private final @Nullable PreviewRuntimeCache.Entry borrowedRuntime;
    /**
     * Live thread owning the dummy preview server and both temporary levels when
     * an installed mod (currently C2ME's chunk system) enforces its server main
     * thread identity. Null on the normal path and on the real-server path.
     */
    private final @Nullable DummyServerLifecycle dummyServerLifecycle;
    private final java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean();
    /** Mod compatibility adapter selected for this chunk generator. */
    private final caeruleusTait.world.preview.compat.ChunkGeneratorAdapter chunkGeneratorAdapter;
    /** Infrastructure abstraction layer for chunk generation. */
    private final caeruleusTait.world.preview.infra.minecraft.MinecraftChunkGenerator minecraftChunkGenerator;

    public static SampleUtils createForWorldgen(
            @Nullable MinecraftServer server,
            BiomeSource biomeSource,
            ChunkGenerator chunkGenerator,
            LayeredRegistryAccess<RegistryLayer> layeredRegistryAccess,
            WorldOptions worldOptions,
            LevelStem levelStem,
            LevelHeightAccessor levelHeightAccessor,
            WorldDataConfiguration worldDataConfiguration,
            Proxy proxy,
            @Nullable Path tempDataPackDir
    ) throws IOException {
        return createForWorldgen(server, biomeSource, chunkGenerator, layeredRegistryAccess, worldOptions,
                levelStem, levelHeightAccessor, worldDataConfiguration, proxy, tempDataPackDir, null);
    }

    public static SampleUtils createForWorldgen(@Nullable MinecraftServer server, BiomeSource biomeSource,
            ChunkGenerator chunkGenerator, LayeredRegistryAccess<RegistryLayer> layeredRegistryAccess,
            WorldOptions worldOptions, LevelStem levelStem, LevelHeightAccessor levelHeightAccessor,
            WorldDataConfiguration worldDataConfiguration, Proxy proxy, @Nullable Path tempDataPackDir,
            @Nullable PreviewRuntimeInputs runtimeInputs) throws IOException {
        return createForWorldgen(server, biomeSource, chunkGenerator, layeredRegistryAccess, worldOptions,
                levelStem, levelHeightAccessor, worldDataConfiguration, proxy, tempDataPackDir, runtimeInputs, null);
    }

    public static SampleUtils createForWorldgen(@Nullable MinecraftServer server, BiomeSource biomeSource,
            ChunkGenerator chunkGenerator, LayeredRegistryAccess<RegistryLayer> layeredRegistryAccess,
            WorldOptions worldOptions, LevelStem levelStem, LevelHeightAccessor levelHeightAccessor,
            WorldDataConfiguration worldDataConfiguration, Proxy proxy, @Nullable Path tempDataPackDir,
            @Nullable PreviewRuntimeInputs runtimeInputs, @Nullable PreviewRuntimeCache.Setup runtimeSetup) throws IOException {
        // Select the appropriate chunk generator adapter via mod compatibility registry
        caeruleusTait.world.preview.compat.ChunkGeneratorAdapter adapter =
                selectAdapter(chunkGenerator, null);

        if (server == null) {
            return new SampleUtils(
                    biomeSource,
                    chunkGenerator,
                    layeredRegistryAccess,
                    worldOptions,
                    levelStem,
                    levelHeightAccessor,
                    worldDataConfiguration,
                    proxy,
                    tempDataPackDir,
                    adapter,
                    runtimeInputs,
                    runtimeSetup
            );
        }
        return new SampleUtils(server, biomeSource, chunkGenerator, worldOptions, levelStem, levelHeightAccessor, adapter);
    }

    /**
     * Selects the appropriate ChunkGeneratorAdapter for the given chunk generator.
     *
     * @param chunkGenerator the chunk generator
     * @param ctx the worldgen context (may be null)
     * @return the selected adapter
     */
    private static caeruleusTait.world.preview.compat.ChunkGeneratorAdapter selectAdapter(
            ChunkGenerator chunkGenerator,
            caeruleusTait.world.preview.backend.analysis.WorldgenContext ctx) {
        return caeruleusTait.world.preview.compat.ModCompatRegistry.getInstance()
                .selectAdapter(chunkGenerator, ctx);
    }

    /**
     * Create SampleUtils with a <b>real</b> Minecraft server
     */
    public SampleUtils(
            @NotNull MinecraftServer server,
            BiomeSource biomeSource,
            ChunkGenerator chunkGenerator,
            WorldOptions worldOptions,
            LevelStem levelStem,
            LevelHeightAccessor levelHeightAccessor,
            caeruleusTait.world.preview.compat.ChunkGeneratorAdapter adapter
    ) throws IOException {
        this(server, biomeSource, chunkGenerator, worldOptions, levelStem, levelHeightAccessor, adapter, null);
    }

    /**
     * Create SampleUtils with a <b>real</b> Minecraft server
     *
     * @param server the real Minecraft server
     * @param biomeSource the biome source
     * @param chunkGenerator the chunk generator
     * @param worldOptions the world options
     * @param levelStem the level stem
     * @param levelHeightAccessor the level height accessor
     * @param adapter the chunk generator adapter
     * @param ctx the worldgen context (may be null for real server)
     */
    private SampleUtils(
            @NotNull MinecraftServer server,
            BiomeSource biomeSource,
            ChunkGenerator chunkGenerator,
            WorldOptions worldOptions,
            LevelStem levelStem,
            LevelHeightAccessor levelHeightAccessor,
            caeruleusTait.world.preview.compat.ChunkGeneratorAdapter adapter,
            caeruleusTait.world.preview.backend.analysis.WorldgenContext ctx
    ) throws IOException {
        WorkManager.PREVIEW_GENERATION.set(true);
        try {
            this.cfg = WorldPreview.get().cfg();
            this.tempDir = null;
            this.ownsResourceManager = false;
            this.borrowedRuntime = null;
            this.minecraftServer = server;
            this.dataFixer = minecraftServer.getFixerUpper();
            this.levelStorageAccess = ((MinecraftServerAccessor) minecraftServer).getStorageSource();

            this.levelHeightAccessor = levelHeightAccessor;
            this.resourceManager = (CloseableResourceManager) minecraftServer.getResourceManager();
            this.biomeSource = biomeSource;
            this.chunkGenerator = chunkGenerator;
            this.registryAccess = minecraftServer.registryAccess();
            this.structureRegistry = this.registryAccess.lookupOrThrow(Registries.STRUCTURE);
            this.structureTemplateManager = minecraftServer.getStructureTemplateManager();
            this.previewLevel = new PreviewLevel(this.registryAccess, this.levelHeightAccessor);

            ResourceKey<LevelStem> levelStemResourceKey = this.registryAccess.lookupOrThrow(LEVEL_STEM)
                    .getResourceKey(levelStem)
                    .orElseThrow();
            dimension = Registries.levelStemToLevel(levelStemResourceKey);
            // Expose this dimension's real level to third-party code that reads
            // the level out of a WorldGenLevel (see PreviewLevel#attachLevel).
            // The lookup may legitimately return null (the preview can point at
            // a dimension the server never loaded); attachLevel(null) then
            // leaves the accessor throwing instead of handing out a wrong level.
            this.previewLevel.attachLevel(minecraftServer.getLevel(dimension));

            randomState = createRandomState(registryAccess, worldOptions.seed(), chunkGenerator, levelHeightAccessor);
            this.climateSampler = randomState.createClimateSampler(SamplerContext.EMPTY_UNCACHED);

            this.structureCheck = new StructureCheck(
                    null,
                    // Should never be required because `tryLoadFromStorage` must not be called
                    this.registryAccess,
                    this.structureTemplateManager,
                    dimension,
                    this.chunkGenerator,
                    this.randomState,
                    this.levelHeightAccessor,
                    chunkGenerator.getBiomeSource(),
                    worldOptions.seed(),
                    dataFixer
            );
            this.structureManager = new StructureManager(previewLevel, worldOptions, structureCheck);
            this.chunkGeneratorStructureState = this.chunkGenerator.createState(
                    this.registryAccess.lookupOrThrow(Registries.STRUCTURE_SET),
                    this.randomState,
                    worldOptions.seed()
            );

            if (chunkGenerator instanceof NoiseBasedChunkGenerator noiseBasedChunkGenerator) {
                noiseGeneratorSettings = noiseBasedChunkGenerator.generatorSettings().value();
            } else {
                noiseGeneratorSettings = null;
            }
            serverLevel = null;
            mixinBootstrapLevel = null;
            dummyServerLifecycle = null;

            // Initialize mod compatibility adapter
            this.chunkGeneratorAdapter = adapter;
            this.minecraftChunkGenerator = new caeruleusTait.world.preview.infra.minecraft.MinecraftChunkGeneratorImpl(
                    adapter, ctx, levelStem);
        } finally {
            WorkManager.PREVIEW_GENERATION.remove();
        }
    }

    /**
     * Create SampleUtils <b>and</b> a fake Minecraft server
     */
    public SampleUtils(
            BiomeSource biomeSource,
            ChunkGenerator chunkGenerator,
            LayeredRegistryAccess<RegistryLayer> layeredRegistryAccess,
            WorldOptions worldOptions,
            LevelStem levelStem,
            LevelHeightAccessor levelHeightAccessor,
            WorldDataConfiguration worldDataConfiguration,
            Proxy proxy,
            @Nullable Path tempDataPackDir,
            caeruleusTait.world.preview.compat.ChunkGeneratorAdapter adapter
    ) throws IOException, RuntimeException {
        this(biomeSource, chunkGenerator, layeredRegistryAccess, worldOptions, levelStem, levelHeightAccessor,
                worldDataConfiguration, proxy, tempDataPackDir, adapter, null, null);
    }

    /**
     * Create SampleUtils <b>and</b> a fake Minecraft server
     *
     * @param biomeSource the biome source
     * @param chunkGenerator the chunk generator
     * @param layeredRegistryAccess the layered registry access
     * @param worldOptions the world options
     * @param levelStem the level stem
     * @param levelHeightAccessor the level height accessor
     * @param worldDataConfiguration the world data configuration
     * @param proxy the proxy
     * @param tempDataPackDir the temp data pack directory
     * @param adapter the chunk generator adapter
     */
    private SampleUtils(
            BiomeSource biomeSource,
            ChunkGenerator chunkGenerator,
            LayeredRegistryAccess<RegistryLayer> layeredRegistryAccess,
            WorldOptions worldOptions,
            LevelStem levelStem,
            LevelHeightAccessor levelHeightAccessor,
            WorldDataConfiguration worldDataConfiguration,
            Proxy proxy,
            @Nullable Path tempDataPackDir,
            caeruleusTait.world.preview.compat.ChunkGeneratorAdapter adapter,
            @Nullable PreviewRuntimeInputs runtimeInputs,
            @Nullable PreviewRuntimeCache.Setup runtimeSetup
    ) throws IOException, RuntimeException {
        WorkManager.PREVIEW_GENERATION.set(true);
        PreviewRuntimeCache.Entry acquired = null;
        ServerLevel bootstrapCreated = null;
        ServerLevel levelCreated = null;
        MinecraftServer createdServer = null;
        DummyServerLifecycle lifecycle = null;
        try {
            this.cfg = WorldPreview.get().cfg();
            this.ownsResourceManager = true;

            this.dataFixer = DataFixers.getDataFixer();
            this.levelHeightAccessor = levelHeightAccessor;

            // The expensive half of the dummy runtime -- datapack copy, pack
            // repository, resource manager and the server resource reload -- is
            // cached by datapack fingerprint.  It depends only on the datapack
            // contents, the pack selection and the feature flags, never on the
            // seed or the dimension, so reopening the preview (or switching
            // seeds) skips the multi-second reload entirely.
            final PreviewRuntimeCache runtimeCache = PreviewRuntimeCache.get();
            final boolean cacheHit;
            try (UserPackSnapshot compatibility = runtimeInputs == null ? UserPackSnapshot.capture(tempDataPackDir) : null) {
                final PreviewRuntimeInputs inputs = runtimeInputs != null ? runtimeInputs : new PreviewRuntimeInputs(compatibility);
                final String runtimeFingerprint = cfg.cachePreviewRuntime
                        ? PreviewRuntimeCache.fingerprintForInputs(inputs, worldDataConfiguration, layeredRegistryAccess)
                        : "uncached:" + java.util.UUID.randomUUID();
                cacheHit = cfg.cachePreviewRuntime && runtimeCache.isCached(runtimeFingerprint);
                PreviewRuntimeCache.EntryBuilder builder = fingerprint -> PreviewRuntimeCache.buildPrepared(
                        fingerprint, inputs, worldDataConfiguration, dataFixer, layeredRegistryAccess);
                acquired = runtimeSetup == null ? runtimeCache.acquireBorrowed(runtimeFingerprint, builder)
                        : runtimeSetup.borrow(runtimeFingerprint, builder, cfg.cachePreviewRuntime);
            }
            final PreviewRuntimeCache.Entry runtime = acquired;
            this.borrowedRuntime = runtime;
            this.tempDir = runtime.tempDir();
            this.levelStorageAccess = runtime.levelStorageAccess();
            this.resourceManager = runtime.resourceManager();
            if (cacheHit) {
                PreviewSetupProgress.stage(PreviewSetupProgress.Stage.CACHED);
            }

            this.chunkGenerator = chunkGenerator;
            this.registryAccess = layeredRegistryAccess.compositeAccess();
            this.structureRegistry = this.registryAccess.lookupOrThrow(Registries.STRUCTURE);
            this.previewLevel = new PreviewLevel(this.registryAccess, this.levelHeightAccessor);

            HolderGetter<Block> holderGetter = this.registryAccess.lookupOrThrow(Registries.BLOCK);
            this.structureTemplateManager = new StructureTemplateManager(
                    resourceManager,
                    levelStorageAccess,
                    dataFixer,
                    holderGetter
            );

            ResourceKey<LevelStem> levelStemResourceKey = this.registryAccess.lookupOrThrow(LEVEL_STEM)
                    .getResourceKey(levelStem)
                    .orElseThrow();
            dimension = Registries.levelStemToLevel(levelStemResourceKey);

            // Some mods listen on the <init> of MinecraftServer
            final LevelSettings levelSettings = new LevelSettings("temp", GameType.CREATIVE, LevelSettings.DifficultySettings.DEFAULT, false, worldDataConfiguration);
            final PrimaryLevelData primaryLevelData = new PrimaryLevelData(levelSettings, PrimaryLevelData.SpecialWorldProperty.NONE, Lifecycle.stable());
            final WorldGenSettings worldGenSettings = WorldGenSettings.of(worldOptions, layeredRegistryAccess.compositeAccess());
            // The loaded server resources come from the cache: identical datapack
            // set means an identical reload result.  Only the world stem and the
            // seed-dependent settings are rebuilt per setup.
            WorldStem worldStem = new WorldStem(resourceManager, runtime.serverResources(), layeredRegistryAccess, new LevelDataAndDimensions.WorldDataAndGenSettings(primaryLevelData, worldGenSettings));

            final LevelLoadListener LevelLoadListener = new LevelLoadListener() {
                @Override
                public void updateFocus(ResourceKey<Level> level, ChunkPos center) {

                }

                @Override
                public void start(Stage stage, int count) {

                }

                @Override
                public void update(Stage stage, int done, int total) {

                }

                @Override
                public void finish(Stage stage) {

                }
            };

            PreviewSetupProgress.stage(PreviewSetupProgress.Stage.RUNTIME);
            // C2ME's chunk system checks Thread.currentThread() against the
            // thread that constructed ServerChunkCache when a level saves or
            // closes. Constructing and closing the dummy server and its two
            // temporary levels on one live lifecycle thread keeps that identity
            // intact while WorkManager.cancel() may be called from the render thread.
            lifecycle = requiresDedicatedDummyServerLifecycle() ? new DummyServerLifecycle() : null;
            this.dummyServerLifecycle = lifecycle;
            final DummyServerLifecycle activeLifecycle = lifecycle;
            if (activeLifecycle != null) {
                final MinecraftServer activeServer = callLifecycleAsPreviewGeneration(activeLifecycle, () -> new DummyMinecraftServer(
                        activeLifecycle.thread(),
                        levelStorageAccess,
                        runtime.packRepository(),
                        worldStem,
                        proxy,
                        dataFixer,
                        new Services(null, null, null, null, null),
                        LevelLoadListener
                ));
                createdServer = activeServer;
                minecraftServer = activeServer;
                runLifecycleAsPreviewGeneration(activeLifecycle, () -> {
                    // All this stuff, just so we can give Forge a fake minecraft server...
                    WorldPreview.get().loaderSpecificSetup(activeServer);
                    // Lithostitched only injects biomes when a server starts. Replay that
                    // step on the dummy server so the create-world preview matches the
                    // real world; the stem registry here contains the fresh copies the
                    // preview tab prepared for this setup, so nothing accumulates.
                    LithostitchedCompat.applyServerBiomeInjectors(activeServer, worldOptions.seed());
                });
            } else {
                minecraftServer = createdServer = new DummyMinecraftServer(
                        new Thread(() -> {}), // Dummy thread is required for the spark mod
                        levelStorageAccess,
                        runtime.packRepository(),
                        worldStem,
                        proxy,
                        dataFixer,
                        new Services(null, null, null, null, null),
                        LevelLoadListener
                );
                // All this stuff, just so we can give Forge a fake minecraft server...
                WorldPreview.get().loaderSpecificSetup(minecraftServer);
                // Lithostitched only injects biomes when a server starts. Replay that
                // step on the dummy server so the create-world preview matches the
                // real world; the stem registry here contains the fresh copies the
                // preview tab prepared for this setup, so nothing accumulates.
                LithostitchedCompat.applyServerBiomeInjectors(minecraftServer, worldOptions.seed());
            }
            this.biomeSource = chunkGenerator.getBiomeSource();

            // Use this (or add an option) to do things "properly"
            // ((DummyMinecraftServer) minecraftServer).createLevels();

            PreviewSetupProgress.stage(PreviewSetupProgress.Stage.WORLD);
            // Now "create" a world, to trigger mixins hooking the ServerLevel constructor.
            // Keep the instance so we can close it and avoid leaking its resources.
            final ServerLevel bootstrapLevel;
            if (activeLifecycle != null) {
                bootstrapLevel = callLifecycleAsPreviewGeneration(activeLifecycle, () -> new ServerLevel(
                        minecraftServer,
                        newOwnedSingleThreadExecutor(),
                        levelStorageAccess,
                        new DerivedLevelData(
                                worldStem.worldDataAndGenSettings().data(),
                                worldStem.worldDataAndGenSettings().data().overworldData()
                        ),
                        dimension,
                        levelStem,
                        List.of(),
                        false // tickTime
                ));
            } else {
                bootstrapLevel = new ServerLevel(
                        minecraftServer,
                        newOwnedSingleThreadExecutor(),
                        levelStorageAccess,
                        new DerivedLevelData(
                                worldStem.worldDataAndGenSettings().data(),
                                worldStem.worldDataAndGenSettings().data().overworldData()
                        ),
                        dimension,
                        levelStem,
                        List.of(),
                        false // tickTime
                );
            }
            mixinBootstrapLevel = bootstrapCreated = bootstrapLevel;

            // Noise / Heightmap stuff -- and random state
            noiseGeneratorSettings = chunkGenerator instanceof NoiseBasedChunkGenerator noiseBasedChunkGenerator
                    ? noiseBasedChunkGenerator.generatorSettings().value() : null;
            randomState = createRandomState(registryAccess, worldOptions.seed(), chunkGenerator, levelHeightAccessor);
            this.climateSampler = randomState.createClimateSampler(SamplerContext.EMPTY_UNCACHED);

            // This needs to happen *after* creating the dummy Minecraft server
            this.structureCheck = new StructureCheck(
                    null, // Should never be required because `tryLoadFromStorage` must not be called
                    this.registryAccess,
                    this.structureTemplateManager,
                    dimension,
                    this.chunkGenerator,
                    this.randomState,
                    this.levelHeightAccessor,
                    chunkGenerator.getBiomeSource(),
                    worldOptions.seed(),
                    dataFixer
            );
            this.structureManager = new StructureManager(this.previewLevel, worldOptions, this.structureCheck);

            this.chunkGeneratorStructureState = this.chunkGenerator.createState(
                    this.registryAccess.lookupOrThrow(Registries.STRUCTURE_SET),
                    this.randomState,
                    worldOptions.seed()
            );

            // Initialize early
            chunkGeneratorStructureState.ensureStructuresGenerated();

            // Create fake , to trigger mixins for some mods...
            final ServerLevel fakeLevel;
            if (activeLifecycle != null) {
                fakeLevel = callLifecycleAsPreviewGeneration(activeLifecycle, () -> new ServerLevel(
                        minecraftServer,
                        newOwnedSingleThreadExecutor(),
                        levelStorageAccess,
                        new DummyServerLevelData(),
                        dimension,
                        levelStem,
                        List.of(),
                        false // tickTime
                ));
            } else {
                fakeLevel = new ServerLevel(
                        minecraftServer,
                        newOwnedSingleThreadExecutor(),
                        levelStorageAccess,
                        new DummyServerLevelData(),
                        dimension,
                        levelStem,
                        List.of(),
                        false // tickTime
                );
            }
            serverLevel = levelCreated = fakeLevel;

            // The fake level is the only ServerLevel this path has, so it is what
            // getLevel() reports to third-party structure code. It is detached in
            // close() before the level is closed.
            this.previewLevel.attachLevel(serverLevel);

            // Initialize mod compatibility adapter
            this.chunkGeneratorAdapter = adapter;
            this.minecraftChunkGenerator = new caeruleusTait.world.preview.infra.minecraft.MinecraftChunkGeneratorImpl(
                    adapter, null, levelStem);
            PreviewSetupProgress.stage(PreviewSetupProgress.Stage.FINISHING);
        } catch (IOException | RuntimeException | Error failed) {
            final MinecraftServer teardownServer = createdServer;
            rollbackFailedDummySetup(
                    lifecycle,
                    levelCreated,
                    bootstrapCreated,
                    ownedExecutors,
                    teardownServer == null ? null : () -> WorldPreview.get().loaderSpecificTeardown(teardownServer),
                    failed
            );
            if (acquired != null) PreviewRuntimeCache.get().releaseBorrowed(acquired);
            throw failed;
        } finally {
            WorkManager.PREVIEW_GENERATION.remove();
        }
    }

    static boolean requiresDedicatedDummyServerLifecycle() {
        // Do not gate on isModEnabled(): disabling a compatibility adapter or
        // auto-detection must not disable C2ME's own server-thread requirement.
        final ModCompatRegistry registry = ModCompatRegistry.getInstance();
        return registry.isModInstalled(C2ME_MOD_ID)
                || registry.isModInstalled(C2ME_CHUNK_SYSTEM_MOD_ID);
    }

    private static <T> T callLifecycleAsPreviewGeneration(DummyServerLifecycle lifecycle,
                                                          java.util.concurrent.Callable<T> action) throws IOException {
        try {
            return lifecycle.callAsPreviewGeneration(action);
        } catch (IOException | RuntimeException | Error e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(e);
        }
    }

    private static void runLifecycleAsPreviewGeneration(DummyServerLifecycle lifecycle,
                                                        DummyServerLifecycle.ThrowingRunnable action) throws IOException {
        try {
            lifecycle.runAsPreviewGeneration(action);
        } catch (IOException | RuntimeException | Error e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(e);
        }
    }

    static void rollbackFailedDummySetup(
            @Nullable DummyServerLifecycle lifecycle,
            @Nullable AutoCloseable levelCreated,
            @Nullable AutoCloseable bootstrapCreated,
            List<ExecutorService> ownedExecutors,
            @Nullable Runnable serverTeardown,
            Throwable failure
    ) {
        final Runnable rollback = () -> {
            ownedExecutors.forEach(ExecutorService::shutdownNow);
            closeFailedLevel(levelCreated, failure);
            closeFailedLevel(bootstrapCreated, failure);
            if (serverTeardown != null) {
                try { serverTeardown.run(); }
                catch (RuntimeException cleanup) { failure.addSuppressed(cleanup); }
            }
        };
        if (lifecycle != null) {
            try {
                lifecycle.runAsPreviewGeneration(rollback::run);
            } catch (Exception | Error cleanup) {
                failure.addSuppressed(cleanup);
            } finally {
                lifecycle.close();
            }
        } else {
            rollback.run();
        }
    }

    private static void closeFailedLevel(@Nullable AutoCloseable level, Throwable failure) {
        if (level == null) return;
        try { level.close(); }
        catch (Exception cleanup) { failure.addSuppressed(cleanup); }
    }

    private ExecutorService newOwnedSingleThreadExecutor() {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        ownedExecutors.add(executor);
        return executor;
    }

    public @Nullable ServerPlayer getPlayers(UUID playerId) {
        if (minecraftServer instanceof DummyMinecraftServer) {
            return null;
        }
        return minecraftServer.getPlayerList().getPlayer(playerId);
    }

    public record BiomeResult(Holder<Biome> biome, short[] noiseResult) {}

    /**
     * Exact climate batch for a vanilla quart lattice. Custom/wrapped biome
     * sources and nonquart points keep doSample(), which may sample biome and
     * raw noise at different positions. No device is touched with policy off.
     */
    public @Nullable BiomeResult[] doSampleAll(List<BlockPos> positions, BooleanSupplier canceled) {
        // The direct dispatcher keeps its minimum size. FullChunkWorkUnit also
        // checks for the batch-local CPU path before collecting vertical layers.
        if (!GpuPolicy.enabled() || positions == null || positions.size() < MIN_CLIMATE_BATCH_POINTS || !hasRawNoiseInfo()) return null;
        return doSampleAllUnselected(positions, canceled);
    }

    /** Explicit parity/benchmark seam, without production performance admission. */
    @Nullable BiomeResult[] doSampleAllUnselected(List<BlockPos> positions, BooleanSupplier canceled) {
        if (!GpuPolicy.enabled() || canceled.getAsBoolean() || Thread.currentThread().isInterrupted()
                || positions == null || positions.isEmpty() || positions.size() > GpuClimateSampler26.MAX_POINTS
                || biomeSource == null || biomeSource.getClass() != MultiNoiseBiomeSource.class
                || chunkGenerator == null || chunkGenerator.getClass() != NoiseBasedChunkGenerator.class) return null;
        final int count = positions.size();
        final double[] packed = new double[count * 3];
        int p = 0;
        for (BlockPos pos : positions) {
            if (pos == null || (pos.getX() & 3) != 0 || (pos.getY() & 3) != 0 || (pos.getZ() & 3) != 0) return null;
            packed[p++] = pos.getX(); packed[p++] = pos.getY(); packed[p++] = pos.getZ();
        }
        final GpuHeightScan26 scanner = gpuHeightScan();
        if (scanner == null || canceled.getAsBoolean() || !GpuPolicy.enabled()) return null;
        final float[] climate = scanner.tryClimateBatch(packed, count, canceled);
        return climate == null ? null : biomeResults((MultiNoiseBiomeSource) biomeSource, climate, count,
                hasRawNoiseInfo(), canceled);
    }

    /** CPU consumer uses the same Climate.target and short encoding as doSample. */
    static @Nullable BiomeResult[] biomeResults(MultiNoiseBiomeSource source, float[] climate,
                                                int count, boolean rawNoise, BooleanSupplier canceled) {
        if (climate == null || count < 0 || climate.length != (long) count * GpuClimateSampler26.CHANNELS) return null;
        final BiomeResult[] results = new BiomeResult[count];
        for (int i = 0; i < count; i++) {
            if ((i & 63) == 0 && (canceled.getAsBoolean() || Thread.currentThread().isInterrupted())) return null;
            int c = i * GpuClimateSampler26.CHANNELS;
            final Holder<Biome> biome = source.getNoiseBiome(Climate.target(climate[c], climate[c + 1],
                    climate[c + 2], climate[c + 3], climate[c + 4], climate[c + 5]));
            final short[] data = rawNoise ? new short[]{doubleToShort(climate[c], 1),
                    doubleToShort(climate[c + 1], 1), doubleToShort(climate[c + 2], 0.5),
                    doubleToShort(climate[c + 3], 1), doubleToShort(climate[c + 4], 0.5),
                    doubleToShort(climate[c + 5], 0.75)} : null;
            results[i] = new BiomeResult(biome, data);
        }
        return canceled.getAsBoolean() || Thread.currentThread().isInterrupted() ? null : results;
    }


    private static short doubleToShort(double val, double factor) {
        // Short.MIN_VALUE is the empty-cell sentinel; clamp noise so real samples never collide with it.
        short encoded = (short) Math.min(Short.MAX_VALUE, Math.max(Short.MIN_VALUE, (long) (val * factor * (double) Short.MAX_VALUE)));
        return encoded == Short.MIN_VALUE ? (short) (Short.MIN_VALUE + 1) : encoded;
    }

    public boolean hasRawNoiseInfo() {
        // The noise sampler exists for every NoiseBasedChunkGenerator; biome
        // lookups go through the actual source (which may be a mod wrapper such
        // as Lithostitched's InjectorBiomeSource), so the raw noise view must
        // not depend on the source being a plain MultiNoiseBiomeSource.
        return cfg.storeNoiseSamples && chunkGenerator instanceof NoiseBasedChunkGenerator;
    }

    @Nullable BatchClimate openBatchClimate() {
        Boolean supported = batchClimateSupported;
        if (supported == null) {
            synchronized (this) {
                supported = batchClimateSupported;
                if (supported == null) {
                    try {
                        supported = randomState != null && BatchClimate.supports(biomeSource, chunkGenerator, noiseGeneratorSettings);
                    } catch (RuntimeException unsupported) {
                        supported = false;
                    }
                    batchClimateSupported = supported;
                }
            }
        }
        return supported ? new BatchClimate(this, randomState) : null;
    }

    public BiomeResult doSample(BlockPos pos) {
        final Climate.Sampler sampler = BatchClimate.sampler(this, pos, climateSampler);
        if (hasRawNoiseInfo()) {
            final int x = pos.getX();
            final int y = pos.getY();
            final int z = pos.getZ();
            final float temperature = sampler.temperature().sampleValue(x, y, z);
            final float humidity = sampler.humidity().sampleValue(x, y, z);
            final float continentalness = sampler.continentalness().sampleValue(x, y, z);
            final float erosion = sampler.erosion().sampleValue(x, y, z);
            final float depth = sampler.depth().sampleValue(x, y, z);
            final float weirdness = sampler.weirdness().sampleValue(x, y, z);

            final short[] noiseData = new short[] {
                    doubleToShort(temperature, 1),
                    doubleToShort(humidity, 1),
                    doubleToShort(continentalness, 0.5),
                    doubleToShort(erosion, 1),
                    doubleToShort(depth, 0.5),
                    doubleToShort(weirdness, 0.75),
            };

            // MultiNoiseBiomeSource's resolver calls Climate.Sampler.sample() again,
            // which recomputes all six channels for the same quart-aligned point.
            // Reuse the values already sampled above when the vanilla source can
            // consume the target directly; wrappers and non-lattice coordinates
            // retain the resolver path for exact compatibility.
            final Holder<Biome> biome;
            if (biomeSource.getClass() == MultiNoiseBiomeSource.class
                    && (x & 3) == 0 && (y & 3) == 0 && (z & 3) == 0) {
                biome = ((MultiNoiseBiomeSource) biomeSource).getNoiseBiome(Climate.target(
                        temperature, humidity, continentalness, erosion, depth, weirdness));
            } else {
                final NoiseBiomeResolver resolver = biomeSource.createResolver(sampler);
                biome = resolver.getNoiseBiome(
                        QuartPos.fromBlock(x), QuartPos.fromBlock(y), QuartPos.fromBlock(z));
            }
            return new BiomeResult(biome, noiseData);

        } else {
            final NoiseBiomeResolver resolver = biomeSource.createResolver(sampler);
            return new BiomeResult(
                    resolver.getNoiseBiome(
                            QuartPos.fromBlock(pos.getX()),
                            QuartPos.fromBlock(pos.getY()),
                            QuartPos.fromBlock(pos.getZ())
                    ),
                    null
            );
        }
    }

    /*
    public ResourceKey<Biome> doSample(BlockPos pos) {
        return biomeSource.getNoiseBiome(
                QuartPos.fromBlock(pos.getX()),
                QuartPos.fromBlock(pos.getY()),
                QuartPos.fromBlock(pos.getZ()),
                randomState.sampler()
        ).unwrapKey().orElseThrow();
    }
     */

    public List<Pair<Identifier, StructureStart>> doStructures(ChunkPos chunkPos) {
        ProtoChunk protoChunk = (ProtoChunk) previewLevel.getChunk(chunkPos.x(), chunkPos.z(), ChunkStatus.FULL, false);
        // 26.4 can place structures asynchronously. Read the starts only once placement finishes.
        Map<Structure, StructureStart> raw = chunkGenerator.createStructures(
                registryAccess, chunkGeneratorStructureState, structureManager, protoChunk, structureTemplateManager, dimension
        ).join().getAllStarts();
        List<Pair<Identifier, StructureStart>> res = new ArrayList<>(raw.size());
        for (Map.Entry<Structure, StructureStart> x : raw.entrySet()) {
            res.add(new Pair<>(structureRegistry.getKey(x.getKey()), x.getValue()));
        }
        return res;
    }

    /** Aquifer + final-density sampler pair bound to one preview region. */
    public record NoiseRegion(Aquifer aquifer, DensitySampler.Bound finalDensity) {}

    /** Lazily built bound for {@link #preliminarySurfaceLevel()}. */
    private DensitySampler.Bound preliminarySurfaceLevelBound;

    /**
     * Bound for the noise router's surface-level density function, built once
     * and cached for the lifetime of this instance.
     * <p>
     * The terrain export uses it to skip the column of air above the terrain
     * instead of scanning the whole world height per pixel. 26.3 renamed the
     * router's {@code preliminarySurfaceLevel} to {@code chunkSurfaceLevel} and
     * exposes it as a plain density function, so it is resolved to a bound here
     * the same way {@code finalDensity} is.
     * <p>
     * Callers must treat the result as an upper bound only and keep a fallback
     * scan above it: this is an estimate, not the real surface.
     *
     * @return the cached bound, or null when it cannot be resolved
     */
    public synchronized @Nullable DensitySampler.Bound preliminarySurfaceLevel() {
        if (preliminarySurfaceLevelBound == null) {
            final DensitySamplerSet samplers = randomState.samplersWithContext(
                    SamplerContext.builder().enableCaches().build());
            preliminarySurfaceLevelBound = samplers.get(
                    noiseGeneratorSettings.noiseRouter().chunkSurfaceLevel());
        }
        return preliminarySurfaceLevelBound;
    }

    /**
     * Builds the sampling region for a numChunks×numChunks chunk area at
     * {@code startChunk}. 26.3 replaced the manual NoiseChunk cell-interpolation
     * traversal with a compiled sampler tree; the returned {@link NoiseRegion}
     * exposes the two pieces the work units need: the cached final-density bound
     * and the (optionally stubbed) aquifer. No beardifier is attached, matching
     * the previous {@code DensityFunctions.BeardifierMarker.INSTANCE} behaviour
     * (an unset {@code Beardifier.CONTEXT_KEY} samples as 0).
     *
     * <p>When {@code keepAquifer} is true the vanilla aquifer samples the whole
     * volume. The intersection preview retains its density-sign interpretation
     * of a null aquifer result instead of rendering aquifer pressure barriers.</p>
     */
    public NoiseRegion getNoiseRegion(ChunkPos startChunk, int numChunks, boolean keepAquifer) {
        final NoiseSettings noiseSettings = noiseGeneratorSettings.noiseSettings();
        final DensityVolume volume = new DensityVolume(
                16 * numChunks, noiseSettings.height(), 16 * numChunks,
                startChunk.getMinBlockX(), noiseSettings.minY(), startChunk.getMinBlockZ());
        final DensitySamplerSet samplers = randomState.samplersWithContext(
                SamplerContext.builder().enableCaches().build());
        final DensitySampler.Bound finalDensity = samplers.get(noiseGeneratorSettings.noiseRouter().finalDensity());
        final Aquifer aquifer;
        if (!keepAquifer) {
            aquifer = new EmptyAquifer();
        } else {
            final Aquifer.FluidPicker fluidPicker =
                    ((NoiseBasedChunkGeneratorAccessor) chunkGenerator).getGlobalFluidPicker().get();
            final Aquifer realAquifer = noiseGeneratorSettings.aquifers().isPresent()
                    ? noiseGeneratorSettings.aquifers().get().create(
                            samplers,
                            randomState.getOrCreateRandomFactory(Identifier.withDefaultNamespace("aquifer")),
                            volume,
                            fluidPicker)
                    : Aquifer.createDisabled(fluidPicker);
            aquifer = new IntersectionAquifer(realAquifer, previewSolidBlock(noiseGeneratorSettings));
        }
        return new NoiseRegion(aquifer, finalDensity);
    }

    public static RandomState createRandomState(RegistryAccess registryAccess, long seed,
                                                ChunkGenerator generator, LevelHeightAccessor heightAccessor) {
        final var noises = registryAccess.lookupOrThrow(Registries.NOISE);
        if (generator instanceof NoiseBasedChunkGenerator) {
            return RandomState.createForGenerator(noises, seed, generator, heightAccessor);
        }
        // The vanilla factory uses an empty noise router for non-noise generators.
        // Keep the preview's existing climate fallback for custom biome sources.
        final NoiseGeneratorSettings fallback = fallbackNoiseSettings(registryAccess);
        final NoiseSettings noise = fallback.noiseSettings();
        return new RandomState(noises, seed, fallback.useLegacyRandomSource(), fallback.noiseRouter(),
                new VerticalAnchor.Context(noise.minY(), noise.height(), fallback.seaLevel()));
    }

    /**
     * Fallback settings for {@link RandomState} when the previewed generator is
     * not noise-based. 26.3 dropped {@code NoiseGeneratorSettings.dummy()}; the
     * vanilla overworld preset from the (always loaded) settings registry is
     * used as the stand-in — it only feeds the climate sampler and the random
     * source algorithm for non-noise generators.
     */
    public static NoiseGeneratorSettings fallbackNoiseSettings(RegistryAccess registryAccess) {
        return registryAccess.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(NoiseGeneratorSettings.OVERWORLD)
                .value();
    }

    /**
     * Base material for density-only previews, without applying surface or ore rules.
     * 26.4 moved the old default block into the material rule: vanilla presets
     * end with an unconditional block. Rules without one use a neutral solid.
     */
    public static BlockState previewSolidBlock(NoiseGeneratorSettings settings) {
        final BlockState base = unconditionalBlock(settings.materialRule().value());
        return base != null ? base : Blocks.STONE.defaultBlockState();
    }

    private static @Nullable BlockState unconditionalBlock(MaterialRule rule) {
        return switch (rule) {
            case BlockRule block -> block.resultState();
            case MaterialRule.HolderHolder reference -> unconditionalBlock(reference.holder().value());
            case SequenceRule sequence -> {
                BlockState base = null;
                for (MaterialRule entry : sequence.sequence()) {
                    base = unconditionalBlock(entry);
                    if (base != null) break;
                }
                yield base;
            }
            default -> null;
        };
    }

    public NoiseGeneratorSettings noiseGeneratorSettings() {
        return noiseGeneratorSettings;
    }

    /**
     * World random state of the previewed dimension.
     *
     * <p>The terrain surface estimate ({@code SurfaceEstimateField}) resolves
     * the router's {@code chunkSurfaceLevel} from it.  It belongs to this
     * instance's worldgen epoch: callers must not cache it across a world or
     * generator switch.</p>
     */
    public RandomState randomState() {
        return randomState;
    }

    /**
     * GPU height scanner for this world, or null when the GPU path is switched
     * off or Vulkan/this graph is not supported. Creation is attempted at most
     * once per SampleUtils instance; a disabled switch does not latch.
     */
    public synchronized @Nullable GpuHeightScan26 gpuHeightScan() {
        return gpuHeightScan(() -> GpuHeightScan26.tryCreate(this));
    }

    /** Factory seam verifies policy-skip/actual-attempt races without a device. */
    synchronized @Nullable GpuHeightScan26 gpuHeightScan(java.util.function.Supplier<GpuHeightScan26.Creation> factory) {
        if (gpuHeightScanTried) return gpuHeightScan;
        if (!GpuPolicy.enabled()) return null;
        final GpuHeightScan26.Creation result = factory.get();
        gpuHeightScan = result.scanner();
        gpuHeightScanTried = result.attempted();
        return gpuHeightScan;
    }

    /** Shared template manager (server-provided or dummy-path instance). */
    public StructureTemplateManager structureTemplateManager() {
        return structureTemplateManager;
    }

    /** Height accessor of the dimension being sampled. */
    public LevelHeightAccessor levelHeightAccessor() {
        return levelHeightAccessor;
    }

    public short doHeightSlow(BlockPos pos) {
        return (short) chunkGenerator.getFirstFreeHeight(
                pos.getX(),
                pos.getZ(),
                Heightmap.Types.OCEAN_FLOOR_WG,
                levelHeightAccessor,
                randomState
        );
    }

    public NoiseColumn doIntersectionsSlow(BlockPos pos) {
        return chunkGenerator.getBaseColumn(pos.getX(), pos.getZ(), levelHeightAccessor, randomState);
    }

    BlockState intersectionBlock(NoiseColumn column, int y) {
        if (levelHeightAccessor.isOutsideBuildHeight(y)) return NoiseColumn.AIR;
        final BlockState block = column.getBlock(y);
        if (block != NoiseColumn.SOLID) return block;
        if (chunkGenerator instanceof FlatLevelSource flat) {
            // FlatLevelSource's base column no longer includes the actual solid states.
            final List<BlockState> layers = flat.settings().getLayers();
            final int index = y - column.minBlockY();
            if (index >= 0 && index < layers.size() && layers.get(index) != null) {
                return layers.get(index);
            }
        }
        return noiseGeneratorSettings == null ? Blocks.STONE.defaultBlockState() : previewSolidBlock(noiseGeneratorSettings);
    }

    @Override
    public void close() throws Exception {
        if (!closed.compareAndSet(false, true)) return;
        Exception closeError = null;
        try {
            if (dummyServerLifecycle != null) {
                try {
                    dummyServerLifecycle.closeWith(this::closeSampler);
                } catch (Exception e) {
                    closeError = e;
                }
            } else {
                try {
                    closeSampler();
                } catch (Exception e) {
                    closeError = e;
                }
            }
        } finally {
            if (borrowedRuntime != null) PreviewRuntimeCache.get().releaseBorrowed(borrowedRuntime);
        }
        if (closeError != null) {
            throw closeError;
        }
    }

    private void closeSampler() throws Exception {
        Exception closeError = null;

        final GpuHeightScan26 gpuScan;
        synchronized (this) {
            // Closing is terminal, including when lazy initialization has not run yet.
            batchClimateSupported = false;
            gpuHeightScanTried = true;
            gpuScan = this.gpuHeightScan;
            this.gpuHeightScan = null;
        }
        if (gpuScan != null) {
            gpuScan.close();
        }

        // Shut down executors we created (dummy-server path).
        for (ExecutorService executor : ownedExecutors) {
            executor.shutdownNow();
        }
        boolean interrupted = false;
        for (ExecutorService executor : ownedExecutors) {
            try {
                if (!executor.awaitTermination(EXECUTOR_SHUTDOWN_SECONDS, TimeUnit.SECONDS)) {
                    LOGGER.warn("SampleUtils owned executor did not terminate within {}s", EXECUTOR_SHUTDOWN_SECONDS);
                }
            } catch (InterruptedException e) {
                interrupted = true;
                LOGGER.warn("Interrupted while awaiting SampleUtils executor termination");
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        ownedExecutors.clear();

        // Stop handing out the level before closing it: a worker still inside
        // createStructures() must not receive a level whose resources are gone.
        this.previewLevel.attachLevel(null);

        try {
            if (serverLevel != null) {
                serverLevel.close();
            }
        } catch (Exception e) {
            closeError = e;
        }

        try {
            if (mixinBootstrapLevel != null) {
                mixinBootstrapLevel.close();
            }
        } catch (Exception e) {
            if (closeError == null) {
                closeError = e;
            } else {
                closeError.addSuppressed(e);
            }
        }

        // The dummy runtime's resource manager, level storage and temp world are
        // owned by PreviewRuntimeCache and stay alive for the next setup.  Only
        // tear them down when this instance does not borrow a cached runtime;
        // the real-server path borrows the running server's resources and must
        // never close them either.
        if (ownsResourceManager && borrowedRuntime == null) {
            if (resourceManager != null) {
                try {
                    resourceManager.close();
                } catch (Exception e) {
                    if (closeError == null) {
                        closeError = e;
                    } else {
                        closeError.addSuppressed(e);
                    }
                }
            }

            // The dummy path creates its own level storage, which opens a
            // session.lock file channel on construction. Leaving it open kept the
            // lock (and therefore the temp world directory) alive for the rest of
            // the process on Windows.
            if (levelStorageAccess != null) {
                try {
                    levelStorageAccess.close();
                } catch (Exception e) {
                    if (closeError == null) {
                        closeError = e;
                    } else {
                        closeError.addSuppressed(e);
                    }
                }
            }
        }

        if (minecraftServer instanceof DummyMinecraftServer) {
            try {
                WorldPreview.get().loaderSpecificTeardown(minecraftServer);
            } catch (Exception e) {
                if (closeError == null) {
                    closeError = e;
                } else {
                    closeError.addSuppressed(e);
                }
            }
        }

        if (ownsResourceManager && borrowedRuntime == null && tempDir != null) {
            deleteDirectoryLegacyIO(tempDir.toFile());
        }

        if (closeError != null) {
            throw closeError;
        }
    }

    // Source https://mkyong.com/java/how-to-delete-directory-in-java/
    public static void deleteDirectoryLegacyIO(File file) {
        if (file == null || !file.exists()) {
            return;
        }
        try {
            Path root = file.toPath();
            if (!Files.exists(root)) {
                return;
            }
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path path, BasicFileAttributes attrs) throws IOException {
                    Files.deleteIfExists(path);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                    if (exc != null) {
                        throw exc;
                    }
                    Files.deleteIfExists(dir);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            LOGGER.warn("Unable to delete file or directory tree: {}", file, e);
        }
    }

    public CloseableResourceManager resourceManager() {
        return resourceManager;
    }

    public RegistryAccess registryAccess() {
        return registryAccess;
    }

    public ResourceKey<Level> dimension() {
        return dimension;
    }

    public caeruleusTait.world.preview.compat.ChunkGeneratorAdapter chunkGeneratorAdapter() {
        return chunkGeneratorAdapter;
    }

    public caeruleusTait.world.preview.infra.minecraft.MinecraftChunkGenerator minecraftChunkGenerator() {
        return minecraftChunkGenerator;
    }
}
