package dev.advancedtrains.atcs.display;

import dev.advancedtrains.atcs.network.BlockPos;
import dev.advancedtrains.atcs.network.Display;
import dev.advancedtrains.atcs.network.Line;
import dev.advancedtrains.atcs.network.Network;
import dev.advancedtrains.atcs.network.Platform;
import dev.advancedtrains.atcs.network.Service;
import dev.advancedtrains.atcs.network.ServiceKey;
import dev.advancedtrains.atcs.network.Station;
import dev.advancedtrains.atcs.network.Stop;
import dev.advancedtrains.atcs.network.Transfer;
import org.junit.jupiter.api.Test;

import java.awt.image.BufferedImage;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Wayfinding signs: what they say is worked out from the network, and they look like New York's. */
class WayfindingSignsTest {
    private static final int GREEN = 0x00933C;
    private static final int ORANGE = 0xFF6319;

    private static Network network() {
        Service up = Service.of(ServiceKey.parse("6/up"), "Uptown",
                List.of(Stop.parse("gc:31"), Stop.of("park"), Stop.of("north")));
        Service down = Service.of(ServiceKey.parse("6/down"), "Downtown",
                List.of(Stop.of("north"), Stop.of("park"), Stop.parse("gc:32"), Stop.of("south")));
        Service cross = Service.of(ServiceKey.parse("7/west"), "Crosstown",
                List.of(Stop.of("east"), Stop.parse("gc:25"), Stop.of("west")));
        Service ends = Service.of(ServiceKey.parse("7/short"), "Short", List.of(Stop.of("east"), Stop.parse("gc:25")));
        Station gc = new Station("gc", "Grand Central", Map.of(
                "31", Platform.of("31").withName("Track 31"), "32", Platform.of("32").withName("Track 32"),
                "25", Platform.of("25").withName("Track 25")), null);
        return Network.builder()
                .station(gc)
                .station(Station.of("park", "Park Av"))
                .station(Station.of("north", "North End"))
                .station(Station.of("south", "South Ferry"))
                .station(Station.of("east", "East Junction"))
                .station(Station.of("west", "1 St"))
                .station(Station.of("hub", "Hub"))
                .line(new Line("6", "East Loop", "6", GREEN, ordered("up", up, "down", down), null))
                .line(new Line("7", "Crosstown", "7", ORANGE, ordered("west", cross, "short", ends), null))
                .transfer(Transfer.of("gc", "west").withWalk(150).withOutside(false))
                .build();
    }

    private static Map<String, Service> ordered(String a, Service first, String b, Service second) {
        Map<String, Service> services = new java.util.LinkedHashMap<>();
        services.put(a, first);
        services.put(b, second);
        return services;
    }

    private static Display sign(List<String> platforms, List<String> options, String note) {
        return new Display("gc-sign", Display.Kind.SIGN, "gc", platforms, null, 4, 1,
                List.of(new Display.Frame(new BlockPos("world", 0, 0, 0), 0, 0, 1)), List.of(), null, options, note);
    }

    @Test
    void platformSignsNameTheLinesThatStopAndWhereTheyGo() {
        Network network = network();
        Station gc = network.station("gc").orElseThrow();
        // Track 31: the uptown 6 to North End.
        assertEquals(0, WayfindingSigns.callingIndex(network.service(ServiceKey.parse("6/up")).orElseThrow(), "gc", List.of("31")));
        assertEquals(-1, WayfindingSigns.callingIndex(network.service(ServiceKey.parse("6/up")).orElseThrow(), "gc", List.of("32")));
        // A service that ends here is no direction for the sign: the 7 short working is left out of "to ...".
        BufferedImage image = WayfindingSigns.draw(sign(List.of("25"), List.of("platform", "arrow-left"), null), network, gc, 512, 128);
        assertTrue(hasColour(image, ORANGE), "the 7's bullet");
        assertFalse(hasColour(image, GREEN), "no 6 on track 25");
    }

    @Test
    void linesPanelListsEveryLineThenTheTransfers() {
        Network network = network();
        List<WayfindingRenderer.Row> rows = WayfindingSigns.lines(network, network.station("gc").orElseThrow());
        assertEquals(4, rows.size(), "6, 7, the Transfer heading, 1 St");
        assertEquals("to North End & South Ferry", rows.get(0).text());
        assertEquals("Tracks 31 & 32", rows.get(0).note());
        assertEquals("to 1 St", rows.get(1).text(), "the short working ends here and adds no destination");
        assertTrue(rows.get(2).heading());
        assertEquals("1 St", rows.get(3).text());
        assertEquals("3 min walk", rows.get(3).note());
        assertEquals(List.of(new WayfindingRenderer.Mark("7", ORANGE)), rows.get(3).marks());
    }

    @Test
    void textSignsTurnLineReferencesIntoBullets() {
        Network network = network();
        BufferedImage image = WayfindingSigns.draw(sign(List.of(), List.of("text", "arrow-down"), "{6} {7} Lower Level | Tracks 21-34"),
                network, network.station("gc").orElseThrow(), 512, 128);
        assertTrue(hasColour(image, GREEN));
        assertTrue(hasColour(image, ORANGE));
    }

    @Test
    void optionsChooseTheModeAndTheArrow() {
        assertEquals("lines", WayfindingSigns.mode(sign(List.of(), List.of(), null)));
        assertEquals("platform", WayfindingSigns.mode(sign(List.of("31"), List.of(), null)));
        assertEquals("exit", WayfindingSigns.mode(sign(List.of(), List.of("exit", "arrow-up-right"), "86 St")));
        assertEquals(WayfindingRenderer.Arrow.UP_RIGHT, WayfindingSigns.arrow(sign(List.of(), List.of("exit", "arrow-up-right"), "86 St")));
        assertThrows(IllegalArgumentException.class, () -> sign(List.of(), List.of("arrow-sideways"), null));
    }

    @Test
    void everySignIsANewYorkSign() {
        Network network = network();
        Station gc = network.station("gc").orElseThrow();
        for (Display display : List.of(sign(List.of(), List.of("lines"), null), sign(List.of("31", "32"), List.of("platform"), null),
                sign(List.of(), List.of("exit", "arrow-right"), "86 St Plaza"), sign(List.of(), List.of("text"), "Upper Level"))) {
            for (int[] size : new int[][] {{768, 128}, {256, 256}, {768, 512}}) {
                BufferedImage image = WayfindingSigns.draw(display, network, gc, size[0], size[1]);
                assertEquals(StationSignRenderer.BLACK.getRGB() & 0xFFFFFF, image.getRGB(1, size[1] - 2) & 0xFFFFFF, "black panel");
                boolean stripe = false;
                for (int y = 0; y < size[1] / 3 && !stripe; y++) {
                    stripe = (image.getRGB(size[0] / 2, y) & 0xFFFFFF) == 0xFFFFFF;
                }
                assertTrue(stripe, "white pinstripe near the top of " + display.options() + " at " + size[0] + "x" + size[1]);
            }
        }
    }

    @Test
    void numberedPlatformsReadAsOneNameWithoutMiddleDots() {
        Station gc = network().station("gc").orElseThrow();
        assertEquals("Tracks 31 & 32", WayfindingSigns.platformNames(gc, List.of("31", "32")));
        assertEquals("Tracks 25, 31 & 32", WayfindingSigns.platformNames(gc, List.of("25", "31", "32")));
        assertEquals("Track 31", WayfindingSigns.platformNames(gc, List.of("31")));
        assertEquals("21", WayfindingSigns.shortName("Track 21"));
        assertEquals("Upper Level", WayfindingSigns.shortName("Upper Level"));
        List<WayfindingRenderer.Row> rows = WayfindingSigns.lines(network(), gc);
        for (WayfindingRenderer.Row row : rows) {
            assertFalse(row.text().contains("\u00b7"), row.text());
            assertFalse(row.note() != null && row.note().contains("\u00b7"), row.note());
        }
        assertEquals("to North End & South Ferry", rows.get(0).text());
        assertEquals("Tracks 31 & 32", rows.get(0).note());
    }

    @Test
    void pairSignsPutTheFirstPlatformLeftAndTheSecondRight() {
        Network network = network();
        Station gc = network.station("gc").orElseThrow();
        Display pair = sign(List.of("32", "31"), List.of("pair"), null);
        assertEquals("pair", WayfindingSigns.mode(pair));
        for (int[] size : new int[][] {{640, 128}, {128, 256}}) {
            BufferedImage image = WayfindingSigns.draw(pair, network, gc, size[0], size[1]);
            assertTrue(hasColour(image, 0xFFFFFF));
        }
        // Wide pair signs carry both tracks' bullets; the 6 stops on 31 and 32.
        assertTrue(hasColour(WayfindingSigns.draw(pair, network, gc, 640, 128), GREEN));
    }

    @Test
    void subwayPlatformsAreCalledByTheirLinesAndNamedTracksKeepTheirNames() {
        Service up = Service.of(ServiceKey.parse("6/up"), "Uptown", List.of(Stop.of("south"), Stop.parse("lex:1"), Stop.of("north")));
        Service down = Service.of(ServiceKey.parse("6/down"), "Downtown", List.of(Stop.of("north"), Stop.parse("lex:2"), Stop.of("south")));
        Station lex = new Station("lex", "Lexington Av", Map.of("1", Platform.of("1"), "2", Platform.of("2"), "3", Platform.of("3"),
                "4", Platform.of("4").withName("Track 4")), null);
        Network network = Network.builder().station(lex).station(Station.of("north", "North End")).station(Station.of("south", "South Ferry"))
                .line(new Line("6", "Lexington Av Local", "6", GREEN, ordered("up", up, "down", down), null)).build();
        assertFalse(WayfindingSigns.named(lex, "1"));
        assertTrue(WayfindingSigns.named(lex, "4"));
        // Known only by its number: called by the line that stops there, never "Platform 1".
        assertEquals("Lexington Av Local", WayfindingSigns.label(network, lex, List.of("1"), java.util.Set.of("6")));
        // No line stops there yet: its number is all there is.
        assertEquals("Platforms 1 & 3", WayfindingSigns.label(network, lex, List.of("1", "3"), java.util.Set.of()));
        // A name of its own is kept.
        assertEquals("Track 4", WayfindingSigns.label(network, lex, List.of("4"), java.util.Set.of("6")));
        WayfindingRenderer.Side wide = WayfindingSigns.side(network, lex, "1", 640, 128);
        assertEquals("to North End", wide.text());
        assertEquals("Lexington Av Local", wide.note());
        WayfindingRenderer.Side pylon = WayfindingSigns.side(network, lex, "2", 128, 256);
        assertEquals("", pylon.text(), "a pylon shows the bullet, not a number");
        assertEquals(List.of(new WayfindingRenderer.Mark("6", GREEN)), pylon.marks());
        assertTrue(hasColour(WayfindingSigns.draw(new Display("lex-sign", Display.Kind.SIGN, "lex", List.of("1", "2"), null, 1, 2,
                List.of(new Display.Frame(new BlockPos("world", 0, 0, 0), 0, 0, 1)), List.of(), null, List.of("pair"), null),
                network, lex, 128, 256), GREEN), "the 6's bullet on the pylon");
        // The lines panel lists no platforms for the 6: its row is the line.
        List<WayfindingRenderer.Row> rows = WayfindingSigns.lines(network, lex);
        assertEquals("to North End & South Ferry", rows.get(0).text());
        assertEquals(null, rows.get(0).note());
        // Grand Central's named tracks are still listed.
        assertEquals("Tracks 31 & 32", WayfindingSigns.lines(network(), network().station("gc").orElseThrow()).get(0).note());
    }

    /**
     * A terminus giving each train one of two tracks on two islands (Grand Central's S on Tracks
     * 14 and 15): both tracks show the line, and the signs at the stairs to each island name the
     * track in use, not its empty neighbour.
     */
    @Test
    void aStopWithSeveralTracksShowsOnEachAndStairSignsNameTheTracksInUse() {
        Service in = Service.of(ServiceKey.parse("s/to-gc"), "Local", List.of(Stop.of("first"), Stop.parse("gc:14/15")))
                .withContinuesAs(ServiceKey.parse("s/to-first"));
        Service out = Service.of(ServiceKey.parse("s/to-first"), "Local", List.of(Stop.parse("gc:14/15"), Stop.of("first")));
        Map<String, Platform> tracks = new java.util.LinkedHashMap<>();
        for (String id : List.of("13", "14", "15", "16")) {
            tracks.put(id, Platform.of(id).withName("Track " + id));
        }
        Station gc = new Station("gc", "Grand Central", tracks, null);
        Network network = Network.builder().station(gc).station(Station.of("first", "1st Street St."))
                .line(new Line("s", "Line S", "S", GREEN, ordered("to-gc", in, "to-first", out), null)).build();
        WayfindingRenderer.Side stairs1314 = WayfindingSigns.platformContent(network, gc, List.of("13", "14"));
        assertEquals("to 1st Street St.", stairs1314.text());
        assertEquals("Track 14", stairs1314.note(), "Track 13 has no trains");
        WayfindingRenderer.Side stairs1516 = WayfindingSigns.platformContent(network, gc, List.of("15", "16"));
        assertEquals("to 1st Street St.", stairs1516.text(), "the second track of gc:14/15 is served too");
        assertEquals("Track 15", stairs1516.note());
        assertEquals("to 1st Street St.", WayfindingSigns.side(network, gc, "15", 640, 128).text());
        assertEquals("Track 13", WayfindingSigns.side(network, gc, "13", 640, 128).text(), "an empty track shows only its name");
        assertEquals("Tracks 14 & 15", WayfindingSigns.lines(network, gc).get(0).note());
        // At the foot of the stairs both tracks are shown, each on its own half: the empty one is named too.
        assertTrue(WayfindingSigns.split(gc, List.of("14", "13"), 640, 128));
        assertFalse(WayfindingSigns.split(gc, List.of("14", "13"), 128, 256), "a pylon keeps its own layout");
        assertFalse(WayfindingSigns.split(gc, List.of("13", "14", "15"), 640, 128));
        assertTrue(hasColour(WayfindingSigns.platform(network, gc, List.of("14", "13"), WayfindingRenderer.Arrow.UP, 640, 128), GREEN),
                "the S's bullet on Track 14's half");
        assertEquals("Tracks 13 & 14", DisplayService.boardHeading(gc, List.of("13", "14")));
        assertEquals(null, DisplayService.boardHeading(gc, List.of()));

        // Riders reaching Grand Central are told where the train goes on to, not that it terminates.
        Line s = network.line("s").orElseThrow();
        java.time.Instant now = java.time.Instant.parse("2026-12-06T03:00:00Z");
        dev.advancedtrains.atcs.operation.JourneySnapshot atGc = new dev.advancedtrains.atcs.operation.JourneySnapshot("S-1",
                in.key(), dev.advancedtrains.atcs.operation.JourneyPhase.AT_STOP, 1, new dev.advancedtrains.atcs.network.PlatformRef("gc", "15"),
                now, null, null, now);
        dev.advancedtrains.atcs.operation.TrainView turning = new dev.advancedtrains.atcs.operation.TrainView(s, in, atGc, -1,
                java.util.OptionalDouble.empty(), 1f, false, null, false, false);
        assertTrue(turning.atTerminus());
        assertEquals(java.util.Optional.of("1st Street St."), turning.continuesTo(network));
        dev.advancedtrains.atcs.operation.TrainView ending = new dev.advancedtrains.atcs.operation.TrainView(s, out,
                atGc, -1, java.util.OptionalDouble.empty(), 1f, false, null, false, false);
        assertEquals(java.util.Optional.empty(), ending.continuesTo(network), "to-first continues as nothing");
    }

    /**
     * Where a train line takes any free track, a sign to one of them must not send riders there: it says which track
     * it is, large, with small bullets of every line that may come in, and the departure board says the rest. The
     * station's other tracks look the same.
     */
    @Test
    void tracksThatTrainLinesShareAreNamedLargeWithSmallBullets() {
        Service in = Service.of(ServiceKey.parse("b/to-gc"), "Long distance", List.of(Stop.parse("village:4/5"), Stop.parse("gc:11/12/13")))
                .withContinuesAs(ServiceKey.parse("b/to-village"));
        Service out = Service.of(ServiceKey.parse("b/to-village"), "Long distance", List.of(Stop.parse("gc:11/12/13"), Stop.parse("village:4/5")));
        Service s = Service.of(ServiceKey.parse("s/to-first"), "Local", List.of(Stop.parse("gc:14"), Stop.of("first")));
        Map<String, Platform> tracks = new java.util.LinkedHashMap<>();
        for (String id : List.of("11", "12", "13", "14")) {
            tracks.put(id, Platform.of(id).withName("Track " + id));
        }
        Map<String, Platform> ends = new java.util.LinkedHashMap<>();
        for (String id : List.of("4", "5")) {
            ends.put(id, Platform.of(id).withName("Track " + id));
        }
        Station gc = new Station("gc", "Grand Central", tracks, null);
        Station village = new Station("village", "Old Village St.", ends, null);
        Network network = Network.builder().station(gc).station(village).station(Station.of("first", "1st Street St."))
                .line(new Line("b", "Line B", "B", 0x283593, ordered("to-gc", in, "to-village", out), null, Line.Kind.TRAIN))
                .line(new Line("s", "Line S", "S", GREEN, Map.of("to-first", s), null, Line.Kind.TRAIN)).build();

        for (List<String> sign : List.of(List.of("12", "11"), List.of("14", "13"))) {
            for (String track : sign) {
                WayfindingRenderer.Side half = WayfindingSigns.side(network, gc, track, sign, 640, 128);
                assertEquals("Track " + track, half.text());
                assertNull(half.note());
                assertTrue(half.track());
                assertEquals(List.of(track.equals("14") ? "S" : "B"), half.marks().stream().map(WayfindingRenderer.Mark::badge).toList());
            }
        }
        assertTrue(hasColour(WayfindingSigns.pair(network, gc, List.of("12", "11"), 640, 128), 0x283593));
        assertEquals("Tracks 11 & 12", WayfindingSigns.platformContent(network, gc, List.of("11", "12")).text());
        assertEquals("to Old Village St.", WayfindingSigns.platformContent(network, gc, List.of("11", "12", "13")).text(), "all its tracks");
        assertEquals("Tracks 11, 12 & 13", WayfindingSigns.lines(network, gc).get(0).note(), "the list of lines still has it");

        WayfindingRenderer.Side left = WayfindingSigns.side(network, village, "5", List.of("5", "4"), 640, 128);
        assertEquals("to Grand Central", left.text(), "both tracks are on the sign, and every train goes there");
        assertEquals("Track 5", left.note());
        assertEquals(1, left.marks().size());
    }

    /** Many lines on one track: the bullets stay in the sign's half and never reach the arrow or the other half. */
    @Test
    void manyLinesOnASharedTrackStayInTheirHalf() {
        for (int lines : new int[]{1, 6, 9, 20}) {
            List<WayfindingRenderer.Mark> marks = java.util.stream.IntStream.range(0, lines).mapToObj(i -> new WayfindingRenderer.Mark("" + (char) ('A' + i), GREEN)).toList();
            WayfindingRenderer.Side full = new WayfindingRenderer.Side(marks, "Track 12", null, true);
            WayfindingRenderer.Side empty = new WayfindingRenderer.Side(List.of(), "", null);
            java.awt.image.BufferedImage left = WayfindingRenderer.pair(full, empty, 640, 128);
            java.awt.image.BufferedImage right = WayfindingRenderer.pair(empty, full, 640, 128);
            for (int y = 0; y < 128; y++) {
                for (int x = 0; x < 640; x++) {
                    if ((left.getRGB(x, y) & 0xFFFFFF) == GREEN) {
                        assertTrue(x > 80 && x < 310, lines + " lines, left half: " + x);
                    }
                    if ((right.getRGB(x, y) & 0xFFFFFF) == GREEN) {
                        assertTrue(x > 330 && x < 560, lines + " lines, right half: " + x);
                    }
                }
            }
        }
    }

    /** A countdown clock says where the next trains go and when, in minutes, as New York's do. */
    @Test
    void aCountdownClockShowsTheNextTrainsAndTheirMinutes() {
        Service out = Service.of(ServiceKey.parse("s/to-first"), "Local", List.of(Stop.parse("gc:14/15"), Stop.of("first")));
        Network network = Network.builder().station(Station.of("gc", "Grand Central")).station(Station.of("first", "1st Street St."))
                .line(new Line("s", "Line S", "S", GREEN, Map.of("to-first", out), null)).build();
        Line s = network.line("s").orElseThrow();
        java.util.function.Function<dev.advancedtrains.atcs.operation.Departures.Departure, String> due =
                departure -> DisplayService.countdown(departure, s, network, false).due();
        dev.advancedtrains.atcs.operation.Departures.Status enRoute = dev.advancedtrains.atcs.operation.Departures.Status.EN_ROUTE;
        assertEquals("Boarding", due.apply(new dev.advancedtrains.atcs.operation.Departures.Departure("S-1", out, 0, "14",
                java.util.OptionalDouble.of(0), dev.advancedtrains.atcs.operation.Departures.Status.BOARDING)));
        assertEquals("Arriving", due.apply(new dev.advancedtrains.atcs.operation.Departures.Departure("S-2", out, 0, "14",
                java.util.OptionalDouble.of(10), enRoute)));
        assertEquals("3 min", due.apply(new dev.advancedtrains.atcs.operation.Departures.Departure("S-3", out, 0, "14",
                java.util.OptionalDouble.of(130), enRoute)));
        assertEquals("~3 min", due.apply(new dev.advancedtrains.atcs.operation.Departures.Departure("S-4", out, 0, "14",
                java.util.OptionalDouble.of(130), enRoute, true, false)));
        WayfindingRenderer.Countdown next = DisplayService.countdown(new dev.advancedtrains.atcs.operation.Departures.Departure("S-3", out, 0, "14",
                java.util.OptionalDouble.of(130), enRoute), s, network, false);
        assertEquals("1st Street St.", next.destination());
        assertEquals(2, WayfindingRenderer.countdownRows(512, 128), "two trains on a clock one frame high");
        assertTrue(hasColour(WayfindingRenderer.countdown(List.of(next), "No departures", 512, 128), GREEN), "the S's bullet");
    }

    /** A clock for several platforms says which one, by its name where it has one; a clock over one platform does not. */
    @Test
    void aClockForSeveralPlatformsShowsThePlatform() {
        Service in = Service.of(ServiceKey.parse("b/in"), "Long distance", List.of(Stop.parse("village:4/5"), Stop.of("gc")));
        Station village = new Station("village", "Old Village St.", Map.of("4", Platform.of("4").withName("Track 4"), "5", Platform.of("5")), null);
        Network network = Network.builder().station(village).station(Station.of("gc", "Grand Central"))
                .line(new Line("b", "Line B", "B", 0x283593, Map.of("in", in), null)).build();
        Line b = network.line("b").orElseThrow();
        java.util.function.Function<String, dev.advancedtrains.atcs.operation.Departures.Departure> from = platform ->
                new dev.advancedtrains.atcs.operation.Departures.Departure("B-1", in, 0, platform, java.util.OptionalDouble.of(130),
                        dev.advancedtrains.atcs.operation.Departures.Status.EN_ROUTE);
        assertEquals("Track 4", DisplayService.countdown(from.apply("4"), b, network, true).platform());
        assertEquals("Platform 5", DisplayService.countdown(from.apply("5"), b, network, true).platform());
        assertNull(DisplayService.countdown(from.apply(null), b, network, true).platform(), "not given one yet");
        assertNull(DisplayService.countdown(from.apply("4"), b, network, false).platform());
    }

    /**
     * The letter of a bullet has the same room above and below, and left and right; a "B", whose
     * weight lies on its left, stands further right, its weight in the middle or just past it.
     */
    @Test
    void lettersStandInTheMiddleOfTheirBullets() {
        for (boolean large : new boolean[] {false, true}) {
            for (boolean diamond : new boolean[] {false, true}) {
                for (String letter : List.of("B", "S", "7", "1", "5", "A", "N", "M", "10")) {
                    for (int d = 20; d <= 64; d++) {
                        BufferedImage image = Draw.canvas(d, d, java.awt.Color.BLACK);
                        java.awt.Graphics2D g = Draw.graphics(image);
                        Draw.bullet(g, letter, 0x283593, 0, d / 2.0, d, diamond, large);
                        g.dispose();
                        int left = d, right = -1, top = d, bottom = -1;
                        double weight = 0, moment = 0;
                        for (int y = 0; y < d; y++) {
                            for (int x = 0; x < d; x++) {
                                double ink = Math.max(0, ((image.getRGB(x, y) >> 16 & 0xFF) - 0x28) / (255.0 - 0x28));
                                weight += ink;
                                moment += ink * (x + 0.5);
                                if (ink > 0.33) {
                                    left = Math.min(left, x);
                                    right = Math.max(right, x);
                                    top = Math.min(top, y);
                                    bottom = Math.max(bottom, y);
                                }
                            }
                        }
                        int after = d - 1 - right;
                        String where = letter + " at " + d + (diamond ? " diamond" : "") + (large ? " large" : "") + ": " + left + " " + after + " " + top + " " + (d - 1 - bottom);
                        assertTrue(Math.abs(top - (d - 1 - bottom)) <= 1, where);
                        if (letter.equals("B")) {
                            assertEquals(top, d - 1 - bottom, where);
                            assertTrue(left > after && left - after <= 1 + d * 0.06, where);
                            double past = moment / weight - d / 2.0;
                            assertTrue(past > -0.3 && past < 0.35 + d * 0.01, "weight in the middle or just past it: " + past + " " + where);
                            assertTrue(bottom - top + 1 >= d * (diamond ? large ? 0.36 : 0.28 : large ? 0.52 : 0.4), "large enough to read: " + where);
                        } else {
                            assertTrue(Math.abs(left - after) <= 1, where);
                        }
                    }
                }
            }
        }
    }

    private static boolean hasColour(BufferedImage image, int rgb) {
        for (int y = 0; y < image.getHeight(); y++) {
            for (int x = 0; x < image.getWidth(); x++) {
                if ((image.getRGB(x, y) & 0xFFFFFF) == rgb) {
                    return true;
                }
            }
        }
        return false;
    }
}
