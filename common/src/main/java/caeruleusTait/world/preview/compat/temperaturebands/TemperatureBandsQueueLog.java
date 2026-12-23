package caeruleusTait.world.preview.compat.temperaturebands;

import org.slf4j.Logger;

/** Carries the original log through a synchronous legacy call on the queue thread. */
public record TemperatureBandsQueueLog(Logger logger, String message, Object[] arguments) {
    private static final ThreadLocal<TemperatureBandsQueueLog> CURRENT = new ThreadLocal<>();

    public static TemperatureBandsQueueLog current() {
        return CURRENT.get();
    }

    public int units() {
        return (Integer) arguments[0];
    }

    public int retainedBatches() {
        return (Integer) arguments[2];
    }

    public TemperatureBandsQueueLog push() {
        var previous = CURRENT.get();
        CURRENT.set(this);
        return previous;
    }

    public static void restore(TemperatureBandsQueueLog previous) {
        if (previous == null) CURRENT.remove();
        else CURRENT.set(previous);
    }
}
