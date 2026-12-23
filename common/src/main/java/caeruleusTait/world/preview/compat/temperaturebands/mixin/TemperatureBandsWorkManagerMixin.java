package caeruleusTait.world.preview.compat.temperaturebands.mixin;

import caeruleusTait.world.preview.backend.WorkManager;
import caeruleusTait.world.preview.compat.temperaturebands.TemperatureBandsQueueLog;
import net.minecraft.core.BlockPos;
import org.slf4j.Logger;
import org.spongepowered.asm.mixin.Mixin;

// Merge below Temperature Bands' priority so its injection may target the added method.
@Mixin(value = WorkManager.class, priority = 900, remap = false)
abstract class TemperatureBandsWorkManagerMixin {
    private void worldPreview$temperatureBands$log(Logger logger, String message, Object[] args) {
        var previous = new TemperatureBandsQueueLog(logger, message, args).push();
        try {
            // A direct call leaves no lambda descriptor that refers to the mixin class after merging.
            queueRangeReal(null, null, 0L);
        } finally {
            TemperatureBandsQueueLog.restore(previous);
        }
    }

    // The old arguments are only part of the selector. The real queue still receives its QueuePass.
    private void queueRangeReal(BlockPos topLeft, BlockPos bottomRight, long epoch) {
        var log = TemperatureBandsQueueLog.current();
        // Temperature Bands 3.0.2 captures these int locals by name at Logger.info.
        int units = log.units();
        int retainedBatches = log.retainedBatches();
        log.logger().info(log.message(), log.arguments());
    }
}
