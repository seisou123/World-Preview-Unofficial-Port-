package caeruleusTait.world.preview.client.gui.screens;

import net.minecraft.world.level.levelgen.WorldOptions;

import java.util.function.Consumer;

/** Render-thread state shared by create-world preloading and tab activation. */
final class PreviewWarmup {
    private boolean activated;
    private String automaticSeed;
    private Object preparedOptions;
    private Object preparedStructure;

    WorldOptions prepare(WorldOptions options, String seed, Object structure) {
        // Before the first click, preview the same seed we will put in the edit box,
        // without changing a world the user may create without ever opening the map.
        if (!activated && seed.isEmpty()) {
            if (automaticSeed == null) automaticSeed = PreviewContainer.randomSeedText();
            options = options.withSeed(WorldOptions.parseSeed(automaticSeed));
        } else {
            automaticSeed = null;
        }
        preparedOptions = PreviewContainer.setupWorldOptionsToken(options);
        preparedStructure = structure;
        return options;
    }

    void activate(String seed, Consumer<String> applySeed) {
        activated = true;
        if (seed.isEmpty()) {
            applySeed.accept(automaticSeed != null ? automaticSeed : PreviewContainer.randomSeedText());
        }
        automaticSeed = null;
    }

    boolean matches(WorldOptions options, Object structure) {
        return structure != null && structure.equals(preparedStructure)
                && PreviewContainer.setupWorldOptionsToken(options).equals(preparedOptions);
    }
}
