package caeruleusTait.world.preview.testing;

import net.minecraft.SharedConstants;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;

/** Real stone and air stacks for headless icon tests that only inspect stack emptiness. */
public final class VanillaItemStackFixture {
    private VanillaItemStackFixture() {}

    public static void bootstrapStoneAndAir() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        bindIfPending(Items.STONE);
        bindIfPending(Items.AIR);
    }

    private static void bindIfPending(Item item) {
        // Do not run every vanilla component initializer without the loader's live registry context.
        // These fixtures never read component values, and an existing component map is left intact.
        var holder = item.builtInRegistryHolder();
        if (!holder.areComponentsBound()) holder.bindComponents(DataComponentMap.EMPTY);
    }
}
