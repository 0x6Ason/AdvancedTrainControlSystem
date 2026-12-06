package dev.advancedtrains.atcs.runtime;

import dev.advancedtrains.atcs.network.BlockPos;
import dev.advancedtrains.atcs.network.Fleet;
import org.jspecify.annotations.Nullable;

/** Creates trains. Implemented by the TrainCarts adapter. */
public interface TrainSpawner {

    /** Takes a train out of the world, for stabling. Returns whether it was. */
    default boolean destroy(TrainHandle train) {
        return false;
    }

    /**
     * @param train   the new train, or {@code null} when nothing was spawned
     * @param problem why nothing was spawned, in plain words; empty on success
     */
    /**
     * @param busy the spawn failed only because another train stands on the track, which soon moves on
     */
    record Result(@Nullable TrainHandle train, String problem, boolean busy) {
        public Result(@Nullable TrainHandle train, String problem) {
            this(train, problem, false);
        }

        public static Result failed(String problem) {
            return new Result(null, problem);
        }

        /** Another train is in the way: worth trying again soon. */
        public static Result busy(String problem) {
            return new Result(null, problem, true);
        }

        public boolean succeeded() {
            return train != null;
        }
    }

    /** Spawns a train on the rail at {@code at}, setting off in {@code direction}. */
    Result spawn(BlockPos at, Fleet.Direction direction, String pattern);
}
