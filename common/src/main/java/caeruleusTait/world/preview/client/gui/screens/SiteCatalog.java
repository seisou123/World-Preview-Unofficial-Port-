package caeruleusTait.world.preview.client.gui.screens;

import caeruleusTait.world.preview.backend.export.TerrainCategory;
import caeruleusTait.world.preview.backend.export.TerrainClassifier;
import caeruleusTait.world.preview.backend.storage.SiteQuery;

import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Resolve registry names on the client thread; the worker only needs numeric IDs. */
final class SiteCatalog {
    private static final Set<String> VILLAGES = Set.of("minecraft:village_plains", "minecraft:village_desert",
            "minecraft:village_savanna", "minecraft:village_snowy", "minecraft:village_taiga");
    private final Map<Short, SiteOptions.Biome> land = new HashMap<>();
    private final Set<Short> water = new HashSet<>();
    private final Set<Short> villages = new HashSet<>();

    SiteCatalog(PreviewContainer container) {
        var data = container.previewData();
        if (data == null) return;
        for (var biome : data.biomeId2BiomeData()) {
            if (biome == null || biome.tag() == null) continue;
            var entry = container.biome4Id(biome.id());
            if (entry == null) continue;
            short id = (short) biome.id();
            var category = TerrainClassifier.classify(entry.entry());
            if (category == TerrainCategory.OCEAN || category == TerrainCategory.DEEP_OCEAN || category == TerrainCategory.RIVER)
                water.add(id);
            else land.put(id, new SiteOptions.Biome(biome.tag().toString(), entry.name()));
        }
        for (var structure : data.structId2StructData()) {
            if (structure != null && structure.tag() != null && VILLAGES.contains(structure.tag().toString()))
                villages.add((short) structure.id());
        }
    }

    List<SiteOptions.Biome> choices() {
        return land.values().stream().sorted(Comparator.comparing(SiteOptions.Biome::name)
                .thenComparing(SiteOptions.Biome::key)).toList();
    }

    SiteOptions.Biome biome(short id) { return land.get(id); }

    SiteQuery.Criteria resolve(SiteOptions options) {
        short id = -1;
        if (!options.biomeKey().isEmpty()) {
            for (var entry : land.entrySet()) {
                if (entry.getValue().key().equals(options.biomeKey())) { id = entry.getKey(); break; }
            }
            if (id < 0) return null; // Never silently broaden a filter after a registry change.
        }
        return new SiteQuery.Criteria(options.relief(), options.water(), options.village(), id,
                options.nearest(), land.keySet(), water, villages);
    }
}
