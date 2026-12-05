package dev.advancedtrains.atcs.display;

import dev.advancedtrains.atcs.network.BlockPos;
import dev.advancedtrains.atcs.network.Display;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Displays carry further the bigger they are; a far display is always sent. */
class FrameCullingTest {
    private static Display display(int columns, int rows, List<String> options) {
        List<Display.Frame> frames = new ArrayList<>();
        for (int c = 0; c < columns; c++) {
            for (int r = 0; r < rows; r++) {
                frames.add(new Display.Frame(new BlockPos("world", 555 + c, 111 - r, -857), c, r, c * rows + r));
            }
        }
        return new Display("d", Display.Kind.LOGO, "gc", List.of(), null, columns, rows, frames, List.of(), null, options, null);
    }

    @Test
    void biggerDisplaysCarryFurther() {
        assertEquals(48, FrameCulling.reach(display(4, 1, List.of()), 48));
        assertEquals(50, FrameCulling.reach(display(5, 1, List.of()), 48));
        assertEquals(110, FrameCulling.reach(display(11, 3, List.of()), 48));
        Display attic = display(11, 3, List.of());
        // From the far end of the plaza, 48 blocks out and 33 below: the big name still reaches.
        assertTrue(FrameCulling.inReach(attic.frames(), 560.5, 77.6, -905, FrameCulling.reach(attic, 48)));
        assertFalse(FrameCulling.inReach(display(5, 1, List.of()).frames(), 560.5, 77.6, -905, 48));
        assertTrue(display(5, 1, List.of("far")).option("far"));
    }
}
