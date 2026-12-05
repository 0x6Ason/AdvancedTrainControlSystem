package dev.advancedtrains.atcs.display;

import org.junit.jupiter.api.Test;

import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The diagram map: expresses ride their locals, loops stay whole, every size draws. */
class SchematicMapRendererTest {
    private static final int RED = 0xE53935;
    private static final int GREEN = 0x00933C;

    private static List<SchematicMapRenderer.MapStation> stations() {
        List<SchematicMapRenderer.MapStation> list = new ArrayList<>();
        String[] ids = {"a", "b", "c", "d", "e", "f"};
        for (int i = 0; i < ids.length; i++) {
            list.add(new SchematicMapRenderer.MapStation(ids[i], "Station " + ids[i].toUpperCase(), i * 100, (i % 2) * 40));
        }
        return list;
    }

    @Test
    void anExpressRidesItsLocalAndALoopStaysWhole() {
        SchematicMapRenderer.MapLine express = new SchematicMapRenderer.MapLine("x", "X", "Line X", RED,
                List.of(List.of("a", "b", "c", "d"), List.of("a", "d")), false);
        SchematicMapRenderer.MapLine loop = new SchematicMapRenderer.MapLine("l", "L", "Loop", GREEN,
                List.of(List.of("a", "e", "f", "a"), List.of("a", "f", "e", "a")), false);
        Map<String, List<String>> edges = new LinkedHashMap<>();
        for (SchematicMapRenderer.MapLine line : List.of(express, loop)) {
            for (List<String> run : line.runs()) {
                for (int i = 1; i < run.size(); i++) {
                    String a = run.get(i - 1), b = run.get(i);
                    String key = a.compareTo(b) < 0 ? a + "|" + b : b + "|" + a;
                    List<String> on = edges.computeIfAbsent(key, k -> new ArrayList<>());
                    if (!on.contains(line.id())) on.add(line.id());
                }
            }
        }
        SchematicMapRenderer.dropExpressLinks(edges, List.of(express, loop));
        assertTrue(!edges.containsKey("a|d"), "the express link is drawn on the local line");
        assertEquals(List.of("l"), edges.get("a|e"));
        assertEquals(List.of("l"), edges.get("e|f"));
        assertEquals(List.of("l"), edges.get("a|f"), "both ways round a loop stay");
    }

    @Test
    void drawsAtEverySize() {
        SchematicMapRenderer.MapLine line = new SchematicMapRenderer.MapLine("x", "X", "Line X", RED,
                List.of(List.of("a", "b", "c", "d", "e", "f")), false);
        for (int[] size : new int[][] {{128, 128}, {768, 512}, {1024, 384}, {256, 768}}) {
            BufferedImage image = SchematicMapRenderer.draw("Railway Map", List.of(line), stations(), "c", size[0], size[1]);
            assertEquals(size[0], image.getWidth());
            boolean red = false;
            for (int y = 0; y < image.getHeight() && !red; y++) {
                for (int x = 0; x < image.getWidth() && !red; x++) {
                    red = (image.getRGB(x, y) & 0xFFFFFF) == RED;
                }
            }
            assertTrue(red, "the line is drawn at " + size[0] + "x" + size[1]);
        }
        BufferedImage empty = SchematicMapRenderer.draw("Railway Map", List.of(), List.of(), null, 256, 128);
        assertEquals(256, empty.getWidth());
    }
}
