// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker;

import net.minecraft.util.KeyDispatchDataCodec;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.levelgen.DensityFunction;

/** Reuses the six raw climate values only for this request's exact block point. */
final class SinglePointClimateSampler {
    private SinglePointClimateSampler() {}

    static Climate.Sampler memoize(Climate.Sampler original,
                                  DensityFunction.SinglePointContext point,
                                  double temperature, double humidity, double continentalness,
                                  double erosion, double depth, double weirdness) {
        return new Climate.Sampler(
                new PointFunction(original.temperature(), point, temperature),
                new PointFunction(original.humidity(), point, humidity),
                new PointFunction(original.continentalness(), point, continentalness),
                new PointFunction(original.erosion(), point, erosion),
                new PointFunction(original.depth(), point, depth),
                new PointFunction(original.weirdness(), point, weirdness),
                original.spawnTarget());
    }

    private record PointFunction(DensityFunction original,
                                 DensityFunction.SinglePointContext point,
                                 double value) implements DensityFunction.SimpleFunction {
        @Override
        public double compute(FunctionContext context) {
            // Custom contexts may carry a Blender or other evaluation state.
            // In particular, never round raw blockY to the biome's quartY here.
            if (context instanceof SinglePointContext
                    && context.blockX() == point.blockX()
                    && context.blockY() == point.blockY()
                    && context.blockZ() == point.blockZ()) {
                return value;
            }
            return original.compute(context);
        }

        @Override
        public void fillArray(double[] values, ContextProvider provider) {
            original.fillArray(values, provider);
        }

        @Override
        public DensityFunction mapAll(Visitor visitor) {
            // A transformed function must not retain a value from the old graph.
            return original.mapAll(visitor);
        }

        @Override
        public double minValue() {
            return original.minValue();
        }

        @Override
        public double maxValue() {
            return original.maxValue();
        }

        @Override
        public KeyDispatchDataCodec<? extends DensityFunction> codec() {
            return original.codec();
        }
    }
}
