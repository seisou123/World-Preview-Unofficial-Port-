package caeruleusTait.world.preview.backend.analysis;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.core.Registry;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.levelgen.RandomState;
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
 * Biome checks go straight through {@link BiomeSource#getNoiseBiome} with a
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

    /** Per-seed structure state: computes placement grids lazily and caches them. */
    private ChunkGeneratorStructureState structureState;

    /** Memoized possible-biome holders for the single-pass holder sampling path. */
    @Nullable
    private Collection<Holder<Biome>> possibleBiomesCache;

    /** Memoized structure holders resolved from identifiers. */
    private final Map<ResourceLocation, Holder<Structure>> holderCache = new HashMap<>();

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
    }

    @Override
    public boolean supportsHolderSampling() {
        return true;
    }

    @Override
    public Holder<Biome> biomeHolderAt(int x, int y, int z) {
        return biomeSource.getNoiseBiome(
                QuartPos.fromBlock(x),
                QuartPos.fromBlock(y),
                QuartPos.fromBlock(z),
                randomState.sampler()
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

    @Override
    public boolean sampleContains(int x, int y, int z, ResourceLocation targetBiome) {
        var biomeHolder = biomeSource.getNoiseBiome(
                QuartPos.fromBlock(x),
                QuartPos.fromBlock(y),
                QuartPos.fromBlock(z),
                randomState.sampler()
        );
        return biomeHolder.unwrapKey()
                .map(key -> key.location().equals(targetBiome))
                .orElse(false);
    }

    @Override
    public boolean sampleContainsAny(int x, int y, int z, Set<ResourceLocation> biomes) {
        // One noise lookup per point for the whole group instead of one per
        // group member (the interface default calls sampleContains k times,
        // each triggering a full getNoiseBiome evaluation).
        var biomeHolder = biomeSource.getNoiseBiome(
                QuartPos.fromBlock(x),
                QuartPos.fromBlock(y),
                QuartPos.fromBlock(z),
                randomState.sampler()
        );
        return biomeHolder.unwrapKey()
                .map(key -> biomes.contains(key.location()))
                .orElse(false);
    }

    @Override
    @Nullable
    public ResourceLocation biomeAt(int x, int y, int z) {
        // Mirrors sampleContains() but returns the biome identifier instead of
        // comparing against a target; null when the key cannot be resolved.
        return biomeSource.getNoiseBiome(
                QuartPos.fromBlock(x),
                QuartPos.fromBlock(y),
                QuartPos.fromBlock(z),
                randomState.sampler()
        ).unwrapKey()
                .map(key -> key.location())
                .orElse(null);
    }

    @Override
    @Nullable
    public BlockPos nearestStructure(Set<ResourceLocation> structures, BlockPos anchor, int maxDistanceBlocks) {
        return nearestStructure(structures, anchor, maxDistanceBlocks, () -> false);
    }

    @Override
    @Nullable
    public BlockPos nearestStructure(Set<ResourceLocation> structures, BlockPos anchor, int maxDistanceBlocks,
                                     BooleanSupplier cancelled) {
        checkCancelled(cancelled);
        if (templateManager == null) {
            return null;
        }

        // Group the requested structures by their random-spread placement so
        // each placement grid is only scanned once per ring.
        Map<RandomSpreadStructurePlacement, Set<Holder<Structure>>> byPlacement = new HashMap<>();
        for (ResourceLocation id : structures) {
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
                (placement, pos) -> placement.isStructureChunk(state, pos.x, pos.z), validAt);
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
        // RandomState and structure state need no explicit cleanup.
    }

    private boolean isValidAt(Structure structure, ChunkPos chunkPos) {
        var context = new Structure.GenerationContext(
                registries.registryAccess(),
                chunkGenerator,
                biomeSource,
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
                    randomState, seed, biomeSource, registries.structureSetLookup());
            structureState = state;
        }
        return state;
    }

    @Nullable
    private Holder<Structure> resolveHolder(ResourceLocation id) {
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
