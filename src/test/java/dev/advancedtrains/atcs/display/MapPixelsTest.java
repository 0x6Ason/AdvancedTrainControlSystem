package dev.advancedtrains.atcs.display;

import org.junit.jupiter.api.Test;

import java.awt.image.BufferedImage;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;

class MapPixelsTest {

    /** The nearest map colour, looked for anew each time. */
    private static int nearest(int rgb) {
        int best = 4;
        double bestDistance = Double.MAX_VALUE;
        for (int index = 4; index < 248; index++) {
            int other = MapPixels.rgb((byte) index);
            double mean = ((rgb >> 16 & 0xFF) + (other >> 16 & 0xFF)) / 2.0;
            double dr = (rgb >> 16 & 0xFF) - (other >> 16 & 0xFF);
            double dg = (rgb >> 8 & 0xFF) - (other >> 8 & 0xFF);
            double db = (rgb & 0xFF) - (other & 0xFF);
            double distance = (2 + mean / 256) * dr * dr + 4 * dg * dg + (2 + (255 - mean) / 256) * db * db;
            if (distance < bestDistance) {
                bestDistance = distance;
                best = index;
            }
        }
        return best;
    }

    @Test
    void rememberedColoursAreTheSameAsNewlyFoundOnes() {
        // Far more colours than are remembered, each met several times, so many push each other out.
        Random random = new Random(7);
        int[] colors = random.ints(40_000, 0, 1 << 24).toArray();
        colors[0] = 0x000000;
        colors[1] = 0xFFFFFF;
        BufferedImage image = new BufferedImage(400, 300, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < 300; y++) {
            for (int x = 0; x < 400; x++) {
                int color = colors[(y * 400 + x / 2) % colors.length];
                image.setRGB(x, y, (y % 7 == 0 ? 0x40 : 0xFF) << 24 | color);
            }
        }
        MapPixels pixels = MapPixels.of(image);
        for (int y = 0; y < 300; y++) {
            for (int x = 0; x < 400; x++) {
                int color = colors[(y * 400 + x / 2) % colors.length];
                assertEquals(y % 7 == 0 ? 0 : nearest(color), pixels.get(x, y) & 0xFF, "pixel " + x + ", " + y);
            }
        }
    }

    @Test
    void blackIsAColourAndNothingIsNot() {
        BufferedImage image = new BufferedImage(3, 1, BufferedImage.TYPE_INT_ARGB);
        image.setRGB(1, 0, 0xFF000000);
        MapPixels pixels = MapPixels.of(image);
        assertEquals(0, pixels.get(0, 0));
        assertEquals(nearest(0), pixels.get(1, 0) & 0xFF);
        assertEquals(0, pixels.get(2, 0));
    }
}
