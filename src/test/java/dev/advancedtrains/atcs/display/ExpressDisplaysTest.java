package dev.advancedtrains.atcs.display;

import dev.advancedtrains.atcs.network.Line;
import dev.advancedtrains.atcs.network.Network;
import dev.advancedtrains.atcs.network.Platform;
import dev.advancedtrains.atcs.network.Service;
import dev.advancedtrains.atcs.network.ServiceKey;
import dev.advancedtrains.atcs.network.ServicePatterns;
import dev.advancedtrains.atcs.network.Station;
import dev.advancedtrains.atcs.network.Stop;
import dev.advancedtrains.atcs.operation.Departures;
import org.junit.jupiter.api.Test;

import java.awt.image.BufferedImage;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Locals and expresses told apart: a disc for a local, a diamond for an express, on every display. */
class ExpressDisplaysTest {
    private static final int PURPLE = 0x8E24AA;

    /** The S as built: locals call everywhere, expresses run through 42 St South and Loop South. */
    private static Network s() {
        List<Stop> north = List.of(Stop.parse("first:2"), Stop.parse("bay:2"), Stop.parse("st42:2"), Stop.parse("loop:2"), Stop.parse("gc:14/15"));
        List<Stop> northExpress = List.of(Stop.parse("first:2"), Stop.parse("bay:2"), Stop.parse("~st42:2"), Stop.parse("~loop:3"), Stop.parse("gc:14/15"));
        List<Stop> south = List.of(Stop.parse("gc:14/15"), Stop.parse("loop:1"), Stop.parse("st42:1"), Stop.parse("bay:1"), Stop.parse("first:1"));
        List<Stop> southExpress = List.of(Stop.parse("gc:14/15"), Stop.parse("~loop:4"), Stop.parse("~st42:1"), Stop.parse("bay:1"), Stop.parse("first:1"));
        Network.Builder network = Network.builder();
        for (String[] st : new String[][] {{"first", "1st Street St."}, {"bay", "Bay Area St."}, {"st42", "42 St South"}, {"loop", "Loop South"}}) {
            network.station(new Station(st[0], st[1], Map.of("1", Platform.of("1"), "2", Platform.of("2"), "3", Platform.of("3"), "4", Platform.of("4")), null));
        }
        network.station(new Station("gc", "Grand Central", Map.of("14", Platform.of("14").withName("Track 14"),
                "15", Platform.of("15").withName("Track 15")), null));
        return network.line(Line.of("s", "Line S", PURPLE)
                        .withService(Service.of(ServiceKey.parse("s/to-gc"), "Local", north))
                        .withService(Service.of(ServiceKey.parse("s/express-to-gc"), "Express", northExpress))
                        .withService(Service.of(ServiceKey.parse("s/to-first"), "Local", south))
                        .withService(Service.of(ServiceKey.parse("s/express-to-first"), "Express", southExpress)))
                .build();
    }

    @Test
    void anExpressIsAServiceThatRunsThroughStationsItsLineCallsAt() {
        Network network = s();
        assertTrue(ServicePatterns.express(network, ServiceKey.parse("s/express-to-gc")));
        assertTrue(ServicePatterns.express(network, ServiceKey.parse("s/express-to-first")));
        assertFalse(ServicePatterns.express(network, ServiceKey.parse("s/to-gc")), "the locals call everywhere");
        assertFalse(ServicePatterns.express(network, ServiceKey.parse("s/to-first")),
                "the locals the other way are not expresses because the expresses call at fewer stations");
        Network alone = Network.builder().station(Station.of("a", "A")).station(Station.of("b", "B")).station(Station.of("c", "C"))
                .line(Line.of("x", "X", PURPLE).withService(Service.of(ServiceKey.parse("x/out"), "Out", List.of(Stop.of("a"), Stop.of("c"))))
                        .withService(Service.of(ServiceKey.parse("x/back"), "Back", List.of(Stop.of("c"), Stop.of("b"), Stop.of("a")))))
                .build();
        assertFalse(ServicePatterns.express(alone, ServiceKey.parse("x/out")), "a stop the line only makes the other way is no express");
    }

    @Test
    void twoLoopsRunningOppositeWaysAreNotExpresses() {
        // Line 5: clockwise and counter-clockwise round the same stations. Each reaches the other's next stop only the
        // long way round, past stations both call at; neither leaves a station out.
        Network.Builder builder = Network.builder();
        for (String id : List.of("a", "b", "c", "d", "e")) {
            builder.station(Station.of(id, id.toUpperCase()));
        }
        Network loops = builder.line(Line.of("5", "Line 5", 0x006400)
                        .withService(Service.of(ServiceKey.parse("5/ccw"), "Counter-clockwise",
                                List.of(Stop.of("a"), Stop.of("b"), Stop.of("c"), Stop.of("d"), Stop.of("e"))).withCircular(true))
                        .withService(Service.of(ServiceKey.parse("5/cw"), "Clockwise",
                                List.of(Stop.of("e"), Stop.of("d"), Stop.of("c"), Stop.of("b"), Stop.of("a"))).withCircular(true))
                        .withService(Service.of(ServiceKey.parse("5/fast"), "Express",
                                List.of(Stop.of("a"), Stop.of("c"), Stop.of("e"))).withCircular(true)))
                .build();
        assertFalse(ServicePatterns.express(loops, ServiceKey.parse("5/ccw")));
        assertFalse(ServicePatterns.express(loops, ServiceKey.parse("5/cw")));
        assertTrue(ServicePatterns.express(loops, ServiceKey.parse("5/fast")), "a loop that leaves out b and d is still an express");
    }

    @Test
    void boardsAndClocksMarkTheExpress() {
        Network network = s();
        Line line = network.line("s").orElseThrow();
        Service express = network.service(ServiceKey.parse("s/express-to-gc")).orElseThrow();
        Service local = network.service(ServiceKey.parse("s/to-gc")).orElseThrow();
        SplitFlapRenderer.Row fast = DisplayService.row(new Departures.Departure("x", express, 1, "2", OptionalDouble.of(120),
                Departures.Status.EN_ROUTE), line, network);
        assertTrue(fast.express());
        assertEquals(SplitFlapRenderer.Remark.EXPRESS, fast.remark(), "nothing else to say: the remark names it");
        SplitFlapRenderer.Row boarding = DisplayService.row(new Departures.Departure("x", express, 1, "2", OptionalDouble.of(0),
                Departures.Status.BOARDING), line, network);
        assertTrue(boarding.express());
        assertEquals(SplitFlapRenderer.Remark.BOARDING, boarding.remark(), "boarding comes first; the diamond still shows");
        SplitFlapRenderer.Row slow = DisplayService.row(new Departures.Departure("l", local, 1, "2", OptionalDouble.of(120),
                Departures.Status.EN_ROUTE), line, network);
        assertFalse(slow.express());
        assertEquals(SplitFlapRenderer.Remark.NONE, slow.remark());
        assertTrue(DisplayService.countdown(new Departures.Departure("x", express, 1, "2", OptionalDouble.of(120),
                Departures.Status.EN_ROUTE), line, network, false).mark().express());
        assertFalse(DisplayService.countdown(new Departures.Departure("l", local, 1, "2", OptionalDouble.of(120),
                Departures.Status.EN_ROUTE), line, network, false).mark().express());

        // The line flap: the local's is the line colour all over, the express's a dark flap with a diamond.
        BufferedImage both = SplitFlapRenderer.image("Bay Area St.", null, "14:05", List.of(slow, fast), "No departures", 896, 384);
        SplitFlapRenderer.Layout layout = SplitFlapRenderer.layout(896, 384);
        int x = layout.x(1) + 2;
        int purple = MapPixels.rgb(MapPixels.nearest(PURPLE));
        assertEquals(purple, both.getRGB(x, layout.rowY(0) + 3) & 0xFFFFFF, "local: line colour in the flap's corner");
        assertNotEquals(purple, both.getRGB(x, layout.rowY(1) + 3) & 0xFFFFFF, "express: the corner is the dark flap");
        int middle = layout.x(1) + (layout.lineCells() * (layout.cell() + layout.gap()) - layout.gap()) / 2;
        int purpleAround = 0;
        for (int dx = -layout.cell() / 2; dx <= layout.cell() / 2; dx++) {
            if ((both.getRGB(middle + dx, layout.rowY(1) + layout.flapHeight() / 2 - 4) & 0xFFFFFF) == purple) {
                purpleAround++;
            }
        }
        assertTrue(purpleAround > 4, "and the diamond in the line colour across its middle: " + purpleAround);
    }

    @Test
    void signsShowADiscWhereLocalsStopAndADiamondWhereExpressesDo() {
        Network network = s();
        Station bay = network.station("bay").orElseThrow();
        Station st42 = network.station("st42").orElseThrow();
        assertEquals(List.of(new WayfindingRenderer.Mark("S", PURPLE, false), new WayfindingRenderer.Mark("S", PURPLE, true)),
                WayfindingSigns.platformContent(network, bay, List.of("2")).marks(), "both stop at Bay Area");
        assertEquals(List.of(new WayfindingRenderer.Mark("S", PURPLE, false)),
                WayfindingSigns.platformContent(network, st42, List.of("2")).marks(), "only locals stop at 42 St South");
        List<WayfindingRenderer.Row> lines = WayfindingSigns.lines(network, network.station("gc").orElseThrow());
        assertEquals(2, lines.get(0).marks().size(), "the lines panel at Grand Central: the S's disc and diamond");
    }

    @Test
    void theDiamondIsADiamond() {
        BufferedImage image = new BufferedImage(100, 100, BufferedImage.TYPE_INT_RGB);
        java.awt.Graphics2D g = Draw.graphics(image);
        Draw.bullet(g, "S", PURPLE, 0, 50, 100, true);
        g.dispose();
        assertEquals(PURPLE, image.getRGB(50, 3) & 0xFFFFFF, "its top point");
        assertEquals(0, image.getRGB(20, 20) & 0xFFFFFF, "nothing in the corner a disc would fill");
        BufferedImage disc = new BufferedImage(100, 100, BufferedImage.TYPE_INT_RGB);
        g = Draw.graphics(disc);
        Draw.bullet(g, "S", PURPLE, 0, 50, 100, false);
        g.dispose();
        assertEquals(PURPLE, disc.getRGB(20, 20) & 0xFFFFFF, "where the disc does");
    }
}
