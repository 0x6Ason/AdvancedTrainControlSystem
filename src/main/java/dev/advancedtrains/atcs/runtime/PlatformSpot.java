package dev.advancedtrains.atcs.runtime;

import org.jspecify.annotations.Nullable;

/**
 * Finds the platform beside a standing cart, for a rider who is put off: where TrainCarts sets them down is on
 * the rails, in the way of the train. Platforms are one block higher than the rails beside them, or else level.
 */
final class PlatformSpot {
    /** How far from the rail a platform may begin, in blocks. */
    private static final int REACH = 5;
    /** Cells of the nine around a spot that must be floor as well: a parapet or a kerb is no platform. */
    private static final int FLOOR = 5;

    /** Whether a player can stand with their feet in a block. */
    interface Standable {
        boolean at(int x, int y, int z);
    }

    record Spot(int x, int y, int z) {
    }

    private PlatformSpot() {
    }

    /** The nearest place on a platform beside the rail at these coordinates; null when there is none. */
    static @Nullable Spot beside(int railX, int railY, int railZ, Standable standable) {
        Spot raised = nearest(railX, railY + 1, railZ, 0, standable);
        // Level with the rails, the cell beside them is still the way of the train.
        return raised != null ? raised : nearest(railX, railY, railZ, 2, standable);
    }

    private static @Nullable Spot nearest(int railX, int y, int railZ, int away, Standable standable) {
        Spot best = null;
        int nearest = Integer.MAX_VALUE;
        for (int dx = -REACH; dx <= REACH; dx++) {
            for (int dz = -REACH; dz <= REACH; dz++) {
                int distance = dx * dx + dz * dz;
                if (distance < nearest && Math.max(Math.abs(dx), Math.abs(dz)) >= away
                        && standable.at(railX + dx, y, railZ + dz) && floor(railX + dx, y, railZ + dz, standable)) {
                    nearest = distance;
                    best = new Spot(railX + dx, y, railZ + dz);
                }
            }
        }
        return best;
    }

    private static boolean floor(int x, int y, int z, Standable standable) {
        int cells = 0;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (standable.at(x + dx, y, z + dz)) {
                    cells++;
                }
            }
        }
        return cells >= FLOOR;
    }
}
