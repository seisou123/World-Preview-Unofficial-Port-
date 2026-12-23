package caeruleusTait.world.preview.backend.analysis;

import caeruleusTait.world.preview.backend.worker.gpu.GpuClimateSampler26;
import caeruleusTait.world.preview.backend.worker.gpu.GpuPolicy;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.core.Registry;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.biome.NoiseBiomeResolver;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.StructurePlacement;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;

/**
 * Lightweight per-seed sampler backing the seed search service.
 * <p>
 * Biome checks go straight through {@link NoiseBiomeResolver#getNoiseBiome} with a
 * per-seed {@link RandomState} (no dummy server, no chunks). Structure checks
 * replicate the core of the vanilla /locate pipeline without a level:
 * {@link ChunkGeneratorStructureState} placement math finds candidate chunks
 * ({@link RandomSpreadStructurePlacement#getPotentialStructureChunk}) and
 * {@link Structure#findValidGenerationPoint} verifies that the structure would
 * actually generate there (biome + terrain conditions).
 * </p>
 * <p>
 * Structures using concentric-ring placement (strongholds) are excluded from
 * probing: their ring positions are far too expensive to recompute per
 * candidate seed. Their criteria simply never match.
 * </p>
 */
public final class LightweightSeedSampler implements SeedSearchService.BiomeSampler, SeedSearchService.StructureProbe {

    /** Safety cap on locate rings regardless of the requested distance. */
    private static final int MAX_RING_RADIUS = 64;

    private final BiomeSource biomeSource;
    private final ChunkGenerator chunkGenerator;
    private final RegistryAccessBundle registries;
    private final RandomState randomState;
    private final long seed;
    private final LevelHeightAccessor heightAccessor;
    @Nullable private final StructureTemplateManager templateManager;

    /** Climate sampler for biome checks + GenerationContext, bound to a caching context. */
    private final Climate.Sampler climateSampler;
    /** Cached only for the immutable vanilla source; wrappers retain their resolver lifecycle. */
    private final @Nullable NoiseBiomeResolver biomeResolver;

    /** Per-seed structure state: computes placement grids lazily and caches them. */
    private ChunkGeneratorStructureState structureState;

    private @Nullable GpuClimateSampler26 gpuClimate;
    private boolean gpuClimateTried;
    private volatile boolean closed;
    /** Explicit benchmark scope only; default seed-search workers never install a session. */
    private static final ThreadLocal<GpuClimateSampler26.Session> GPU_SESSION = new ThreadLocal<>();

    static AutoCloseable useGpuSession(GpuClimateSampler26.Session session) {
        var previous = GPU_SESSION.get();
        GPU_SESSION.set(session);
        return () -> {
            if (previous == null) GPU_SESSION.remove(); else GPU_SESSION.set(previous);
        };
    }

    /** Memoized possible-biome holders for the single-pass holder sampling path. */
    @Nullable
    private Collection<Holder<Biome>> possibleBiomesCache;

    /** Memoized structure holders resolved from identifiers. */
    private final Map<Identifier, Holder<Structure>> holderCache = new HashMap<>();

    /**
     * @param registries bundle of the registries needed for structure probing
     */
    public LightweightSeedSampler(
            BiomeSource biomeSource,
            ChunkGenerator chunkGenerator,
            RegistryAccessBundle registries,
            RandomState randomState,
            long seed,
            LevelHeightAccessor heightAccessor,
            @Nullable StructureTemplateManager templateManager
    ) {
        this.biomeSource = biomeSource;
        this.chunkGenerator = chunkGenerator;
        this.registries = registries;
        this.randomState = randomState;
        this.seed = seed;
        this.heightAccessor = heightAccessor;
        this.templateManager = templateManager;
        this.climateSampler = randomState.createClimateSampler(SamplerContext.builder().enableCaches().build());
        this.biomeResolver = biomeSource.getClass() == MultiNoiseBiomeSource.class
                ? biomeSource.createResolver(climateSampler)
                : null;
    }

    @Override
    public boolean supportsHolderSampling() {
        return true;
    }

    @Override
    public Holder<Biome> biomeHolderAt(int x, int y, int z) {
        return biomeResolver().getNoiseBiome(
                QuartPos.fromBlock(x),
                QuartPos.fromBlock(y),
                QuartPos.fromBlock(z)
        );
    }

    @Override
    public Collection<Holder<Biome>> possibleBiomes() {
        if (possibleBiomesCache == null) {
            List<Holder<Biome>> list = new ArrayList<>();
            biomeSource.possibleBiomes().forEach(list::add);
            possibleBiomesCache = list;
        }
        return possibleBiomesCache;
    }

    /** The default CPU resolver consumes integer coordinates without materializing the viewport. */
    @Override
    public @Nullable Holder<Biome>[] biomeHoldersOnGrid(SeedSearchGrid points, BooleanSupplier cancelled) {
        return null;
    }

    /** Batch only the exact vanilla source; wrappers retain their resolver. */
    @Override
    public @Nullable Holder<Biome>[] biomeHoldersAt(BlockPos[] points, BooleanSupplier cancelled) {
        // Complete per-candidate measurements lost to the cached CPU resolver
        // at every tested size (16/256/768/4096), even with a reused device.
        // Do not build a graph/device or infer a win at an unmeasured size.
        return null;
    }

    /** Explicit parity/benchmark seam; not selected by seed-search workers. */
    @SuppressWarnings("unchecked")
    @Nullable Holder<Biome>[] biomeHoldersAtUnselected(BlockPos[] points, BooleanSupplier cancelled) {
        if (!GpuPolicy.enabled() || closed || cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()
                || points == null || points.length == 0 || biomeSource.getClass() != MultiNoiseBiomeSource.class
                || chunkGenerator.getClass() != NoiseBasedChunkGenerator.class) return null;
        final GpuClimateSampler26 sampler = gpuClimateSampler();
        if (sampler == null) return null;
        final Holder<Biome>[] results = new Holder[points.length];
        final MultiNoiseBiomeSource source = (MultiNoiseBiomeSource) biomeSource;
        for (int offset = 0; offset < points.length; offset += GpuClimateSampler26.MAX_POINTS) {
            if (cancelled.getAsBoolean() || closed || !GpuPolicy.enabled() || Thread.currentThread().isInterrupted()) return null;
            final int count = Math.min(points.length - offset, GpuClimateSampler26.MAX_POINTS);
            final double[] packed = new double[count * 3];
            int p = 0;
            for (int i = 0; i < count; i++) {
                var pos = points[offset + i];
                if (pos == null) return null;
                packed[p++] = QuartPos.toBlock(QuartPos.fromBlock(pos.getX()));
                packed[p++] = QuartPos.toBlock(QuartPos.fromBlock(pos.getY()));
                packed[p++] = QuartPos.toBlock(QuartPos.fromBlock(pos.getZ()));
            }
            final float[] climate = sampler.trySample(packed, count, cancelled);
            if (climate == null) return null;
            for (int i = 0; i < count; i++) {
                if ((i & 63) == 0 && (cancelled.getAsBoolean() || closed || !GpuPolicy.enabled())) return null;
                int c = i * GpuClimateSampler26.CHANNELS;
                results[offset + i] = source.getNoiseBiome(Climate.target(climate[c], climate[c + 1],
                        climate[c + 2], climate[c + 3], climate[c + 4], climate[c + 5]));
            }
        }
        return cancelled.getAsBoolean() || closed || !GpuPolicy.enabled() ? null : results;
    }

    private synchronized @Nullable GpuClimateSampler26 gpuClimateSampler() {
        return gpuClimateSampler(() -> {
            final var router = ((NoiseBasedChunkGenerator) chunkGenerator).generatorSettings().value().noiseRouter();
            var session = GPU_SESSION.get();
            return session == null ? GpuClimateSampler26.tryCreate(randomState, router)
                    : GpuClimateSampler26.tryCreate(session, randomState, router);
        });
    }

    /** Preserve the creation outcome instead of inferring it from the current policy value. */
    synchronized @Nullable GpuClimateSampler26 gpuClimateSampler(
            java.util.function.Supplier<GpuClimateSampler26.Creation> factory) {
        if (closed || !GpuPolicy.enabled()) return null;
        if (!gpuClimateTried) {
            final GpuClimateSampler26.Creation result = factory.get();
            gpuClimate = result.sampler();
            gpuClimateTried = result.attempted();
        }
        return gpuClimate;
    }

    private NoiseBiomeResolver biomeResolver() {
        return biomeResolver != null ? biomeResolver : biomeSource.createResolver(climateSampler);
    }

    @Override
    public boolean sampleContains(int x, int y, int z, Identifier targetBiome) {
        var biomeHolder = biomeResolver().getNoiseBiome(
                QuartPos.fromBlock(x),
                QuartPos.fromBlock(y),
                QuartPos.fromBlock(z)
        );
        return biomeHolder.unwrapKey()
                .map(key -> key.identifier().equals(targetBiome))
                .orElse(false);
    }

    @Override
    public boolean sampleContainsAny(int x, int y, int z, Set<Identifier> biomes) {
        // One noise lookup per point for the whole group instead of one per
        // group member (the interface default calls sampleContains k times,
        // each triggering a full getNoiseBiome evaluation).
        var biomeHolder = biomeResolver().getNoiseBiome(
                QuartPos.fromBlock(x),
                QuartPos.fromBlock(y),
                QuartPos.fromBlock(z)
        );
        return biomeHolder.unwrapKey()
                .map(key -> biomes.contains(key.identifier()))
                .orElse(false);
    }

    @Override
    @Nullable
    public Identifier biomeAt(int x, int y, int z) {
        // Mirrors sampleContains() but returns the biome identifier instead of
        // comparing against a target; null when the key cannot be resolved.
        return biomeResolver().getNoiseBiome(
                QuartPos.fromBlock(x),
                QuartPos.fromBlock(y),
                QuartPos.fromBlock(z)
        ).unwrapKey()
                .map(key -> key.identifier())
                .orElse(null);
    }

    @Override
    @Nullable
    public BlockPos nearestStructure(Set<Identifier> structures, BlockPos anchor, int maxDistanceBlocks) {
        return nearestStructure(structures, anchor, maxDistanceBlocks, () -> false);
    }

    @Override
    @Nullable
    public BlockPos nearestStructure(Set<Identifier> structures, BlockPos anchor, int maxDistanceBlocks,
                                     BooleanSupplier cancelled) {
        checkCancelled(cancelled);
        if (templateManager == null) {
            return null;
        }

        // Group the requested structures by their random-spread placement so
        // each placement grid is only scanned once per ring.
        Map<RandomSpreadStructurePlacement, Set<Holder<Structure>>> byPlacement = new HashMap<>();
        for (Identifier id : structures) {
            Holder<Structure> holder = resolveHolder(id);
            if (holder == null) {
                continue;
            }
            for (StructurePlacement placement : structureState().getPlacementsForStructure(holder)) {
                if (placement instanceof RandomSpreadStructurePlacement spread) {
                    byPlacement.computeIfAbsent(spread, p -> new HashSet<>()).add(holder);
                }
            }
        }
        checkCancelled(cancelled);
        if (byPlacement.isEmpty()) {
            return null;
        }

        return scanPlacementsWithState(byPlacement, seed, anchor, maxDistanceBlocks, cancelled, structureState(),
                (holder, chunkPos) -> isValidAt(holder.value(), chunkPos));
    }

    /**
     * Placement-only traversal, shared with headless correctness/performance
     * fixtures. Keeps ring, placement, n/o and holder order unchanged: this
     * probe returns the first in-range valid candidate in that order.
     */
    @Nullable
    static <T> BlockPos scanPlacements(Map<RandomSpreadStructurePlacement, Set<T>> byPlacement,
                                      long seed, BlockPos anchor, int maxDistanceBlocks,
                                      BooleanSupplier cancelled, BiPredicate<T, ChunkPos> validAt) {
        return scanPlacements(byPlacement, seed, anchor, maxDistanceBlocks, cancelled,
                (placement, pos) -> true, validAt);
    }

    /** Production/headless seam: delegate placement, frequency and exclusion-zone
     * decisions to vanilla with the candidate seed's real structure state. The
     * traversal-only overload above intentionally has no worldgen-state policy. */
    @Nullable
    static <T> BlockPos scanPlacementsWithState(Map<RandomSpreadStructurePlacement, Set<T>> byPlacement,
                                               long seed, BlockPos anchor, int maxDistanceBlocks,
                                               BooleanSupplier cancelled, ChunkGeneratorStructureState state,
                                               BiPredicate<T, ChunkPos> validAt) {
        java.util.Objects.requireNonNull(state, "state");
        return scanPlacements(byPlacement, seed, anchor, maxDistanceBlocks, cancelled,
                (placement, pos) -> placement.isStructureChunk(state, pos.x(), pos.z()), validAt);
    }

    @Nullable
    private static <T> BlockPos scanPlacements(Map<RandomSpreadStructurePlacement, Set<T>> byPlacement,
                                              long seed, BlockPos anchor, int maxDistanceBlocks,
                                              BooleanSupplier cancelled,
                                              BiPredicate<RandomSpreadStructurePlacement, ChunkPos> allowedAt,
                                              BiPredicate<T, ChunkPos> validAt) {
        checkCancelled(cancelled);
        int maxRings = 0;
        for (RandomSpreadStructurePlacement placement : byPlacement.keySet()) {
            int spacing = Math.max(1, placement.spacing());
            maxRings = Math.max(maxRings, (int) Math.ceil(maxDistanceBlocks / (16.0 * spacing)));
        }
        maxRings = Math.min(maxRings, MAX_RING_RADIUS);

        int anchorChunkX = SectionPos.blockToSectionCoord(anchor.getX());
        int anchorChunkZ = SectionPos.blockToSectionCoord(anchor.getZ());
        long maxDistanceSq = (long) maxDistanceBlocks * maxDistanceBlocks;

        for (int ring = 0; ring <= maxRings; ring++) {
            for (Map.Entry<RandomSpreadStructurePlacement, Set<T>> entry : byPlacement.entrySet()) {
                RandomSpreadStructurePlacement placement = entry.getKey();
                int spacing = Math.max(1, placement.spacing());
                for (int n = -ring; n <= ring; n++) {
                    // The first/last n rows visit every o. Interior rows visit
                    // only their two endpoints, in the same order as the old
                    // square loop with its border filter. ring=0 visits once.
                    int oStep = n == -ring || n == ring ? 1 : ring * 2;
                    for (int o = -ring; o <= ring; o += oStep) {
                        checkCancelled(cancelled);
                        ChunkPos chunkPos = placement.getPotentialStructureChunk(
                                seed, anchorChunkX + spacing * n, anchorChunkZ + spacing * o);
                        // Locate position depends only on the placement and
                        // chunk. No structure in this cell can return a hit
                        // outside the radius, so skip worldgen validation.
                        BlockPos locatePos = placement.getLocatePos(chunkPos);
                        long dx = (long) locatePos.getX() - anchor.getX();
                        long dz = (long) locatePos.getZ() - anchor.getZ();
                        if (Math.abs(dx) > maxDistanceBlocks || Math.abs(dz) > maxDistanceBlocks
                                || dx * dx + dz * dz > maxDistanceSq) {
                            continue;
                        }
                        // A potential grid chunk is not necessarily a placed
                        // structure: vanilla additionally applies frequency and
                        // inter-set exclusion zones before generation. Evaluate
                        // the gate once per placement/candidate, never once per
                        // holder and never by duplicating its random formula.
                        checkCancelled(cancelled);
                        final boolean allowed = allowedAt.test(placement, chunkPos);
                        checkCancelled(cancelled);
                        if (!allowed) continue;
                        for (T holder : entry.getValue()) {
                            checkCancelled(cancelled);
                            boolean valid = validAt.test(holder, chunkPos);
                            // A cancellation during validation must not be
                            // published as either a hit or a definite miss.
                            checkCancelled(cancelled);
                            if (valid) {
                                return locatePos;
                            }
                        }
                    }
                }
            }
        }
        checkCancelled(cancelled);
        return null;
    }

    private static void checkCancelled(BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) {
            throw new CancellationException("structure probe cancelled");
        }
    }

    @Override
    public void close() {
        final GpuClimateSampler26 sampler;
        synchronized (this) {
            if (closed) return;
            closed = true;
            sampler = gpuClimate;
            gpuClimate = null;
        }
        if (sampler != null) sampler.close();
    }

    private boolean isValidAt(Structure structure, ChunkPos chunkPos) {
        var context = new Structure.GenerationContext(
                registries.registryAccess(),
                chunkGenerator,
                biomeSource,
                climateSampler,
                randomState,
                templateManager,
                seed,
                chunkPos,
                heightAccessor,
                holder -> structure.biomes().contains(holder)
        );
        return structure.findValidGenerationPoint(context).isPresent();
    }

    private ChunkGeneratorStructureState structureState() {
        var state = structureState;
        if (state == null) {
            state = ChunkGeneratorStructureState.createForNormal(
                    randomState, seed, chunkGenerator.getOrigin(randomState), biomeSource, registries.structureSetLookup());
            structureState = state;
        }
        return state;
    }

    @Nullable
    private Holder<Structure> resolveHolder(Identifier id) {
        Holder<Structure> cached = holderCache.get(id);
        if (cached != null) {
            return cached;
        }
        var key = ResourceKey.create(Registries.STRUCTURE, id);
        return registries.structureLookup().get(key)
                .map(reference -> {
                    holderCache.put(id, reference);
                    return reference;
                })
                .orElse(null);
    }

    /**
     * The registry bundle the sampler needs. Wrapping them in one record keeps
     * the constructor signature manageable; all lookups are read-only views of
     * the worldgen registry access for the dimension being searched.
     */
    public record RegistryAccessBundle(
            net.minecraft.core.RegistryAccess registryAccess,
            net.minecraft.core.HolderLookup.RegistryLookup<Structure> structureLookup,
            net.minecraft.core.HolderLookup.RegistryLookup<net.minecraft.world.level.levelgen.structure.StructureSet> structureSetLookup
    ) {
        public RegistryAccessBundle {
            java.util.Objects.requireNonNull(registryAccess, "registryAccess");
            java.util.Objects.requireNonNull(structureLookup, "structureLookup");
            java.util.Objects.requireNonNull(structureSetLookup, "structureSetLookup");
        }
    }
}
