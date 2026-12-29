package dev.advancedtrains.atcs.runtime;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class PlatformSpotTest {
    /** Rails along x at y 64, z 0; the platform is what the cross-section says, one block up. */
    private static PlatformSpot.Standable across(int from, int to) {
        return (x, y, z) -> y == 65 && z >= from && z <= to;
    }

    @Test
    void theEdgeOfThePlatformBesideTheCart() {
        assertEquals(new PlatformSpot.Spot(10, 65, 2), PlatformSpot.beside(10, 64, 0, across(2, 9)));
        assertEquals(new PlatformSpot.Spot(10, 65, -2), PlatformSpot.beside(10, 64, 0, across(-6, -2)));
    }

    @Test
    void aParapetIsNoPlatform() {
        assertNull(PlatformSpot.beside(10, 64, 0, across(-2, -2)));
        assertEquals(new PlatformSpot.Spot(10, 65, 3),
                PlatformSpot.beside(10, 64, 0, (x, y, z) -> y == 65 && (z == -2 || z >= 3 && z < 8)));
    }

    @Test
    void aPlatformLevelWithTheRails() {
        assertEquals(new PlatformSpot.Spot(10, 64, 2), PlatformSpot.beside(10, 64, 0, (x, y, z) -> y == 64 && z >= 1 && z < 12));
        assertEquals(new PlatformSpot.Spot(10, 65, -4),
                PlatformSpot.beside(10, 64, 0, (x, y, z) -> y == 64 && z >= 1 || y == 65 && z <= -4), "a raised one comes first");
    }

    @Test
    void nothingWithoutAPlatform() {
        assertNull(PlatformSpot.beside(10, 64, 0, across(6, 20)));
    }
}
