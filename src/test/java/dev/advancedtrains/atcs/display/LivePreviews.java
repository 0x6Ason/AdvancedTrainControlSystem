package dev.advancedtrains.atcs.display;

import dev.advancedtrains.atcs.network.Line;
import dev.advancedtrains.atcs.network.Network;
import dev.advancedtrains.atcs.network.NetworkCodec;
import dev.advancedtrains.atcs.network.Service;
import dev.advancedtrains.atcs.network.Station;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Renders the map, status and signs from a real network.yml (args: network.yml outdir), for checking by eye. */
public final class LivePreviews {
    public static void main(String[] args) throws Exception {
        Network network = new NetworkCodec().read(Files.readString(Path.of(args[0]))).network();
        Path out = Path.of(args[1]);
        Files.createDirectories(out);
        List<SchematicMapRenderer.MapStation> stations = new ArrayList<>();
        for (Station station : network.stations().values()) {
            station.markerPosition().ifPresent(p -> stations.add(new SchematicMapRenderer.MapStation(station.id(), station.name(), p.x(), p.z())));
        }
        List<SchematicMapRenderer.MapLine> lines = new ArrayList<>();
        for (Line line : network.lines().values()) {
            List<List<String>> runs = new ArrayList<>();
            for (Service service : line.services().values()) {
                List<String> run = new ArrayList<>();
                service.stops().forEach(stop -> run.add(stop.stationId()));
                if (service.circular() && run.size() > 2) run.add(run.get(0));
                runs.add(run);
            }
            lines.add(new SchematicMapRenderer.MapLine(line.id(), line.shortName(), line.name(), line.color(), runs, line.suspended()));
        }
        String here = network.stations().containsKey("main") ? "main" : null;
        write(out, "map-6x4", SchematicMapRenderer.draw("Railway Map", lines, stations, here, 768, 512));
        write(out, "map-8x5", SchematicMapRenderer.draw("Railway Map", lines, stations, here, 1024, 640));
        List<WayfindingRenderer.Status> rows = new ArrayList<>();
        for (Line line : network.lines().values()) {
            rows.add(new WayfindingRenderer.Status(new WayfindingRenderer.Mark(line.shortName(), line.color()), line.name(),
                    line.id().equals("nerdy") ? "Suspended: track works" : null));
        }
        write(out, "status-6x3", WayfindingRenderer.status("Service Status", rows, 768, 384));
        Line s = network.lines().values().iterator().next();
        WayfindingRenderer.Mark m = new WayfindingRenderer.Mark(s.shortName(), s.color());
        write(out, "pair-5x1", WayfindingRenderer.pair(new WayfindingRenderer.Side(List.of(m), "to Bay Area St.", "Track 14"),
                new WayfindingRenderer.Side(List.of(m), "to 1st Street", "Track 13"), 640, 128));
        write(out, "pair-1x2", WayfindingRenderer.pair(new WayfindingRenderer.Side(List.of(), "21", null),
                new WayfindingRenderer.Side(List.of(), "22", null), 128, 256));
        write(out, "up-5x1", WayfindingRenderer.direction(WayfindingRenderer.Arrow.UP, List.of(m), "Tracks 13 & 14", null, 640, 128));
        write(out, "exit-5x1", WayfindingRenderer.direction(WayfindingRenderer.Arrow.DOWN, List.of(), "Exit", "Concourse and Main Hall", 640, 128));
        // The great departure board of the station with the most platforms, with made-up trains every 35 s.
        Station hub = network.stations().values().stream().max(java.util.Comparator.comparingInt(st -> st.platforms().size())).orElseThrow();
        List<SplitFlapRenderer.Row> board = new ArrayList<>();
        List<WayfindingRenderer.Countdown> clock = new ArrayList<>();
        String[] tracks = {"14", "15", null};
        int train = 0;
        for (int round = 0; round < 7 && board.size() < 7; round++) {
            for (Service service : network.services()) {
                for (int index = 0; index < service.size() - 1 && board.size() < 7; index++) {
                    if (!service.stop(index).stationId().equals(hub.id()) || !service.stop(index).stops()) continue;
                    Line line = network.line(service.key().lineId()).orElseThrow();
                    double eta = train * 35.0;
                    dev.advancedtrains.atcs.operation.Departures.Departure departure = new dev.advancedtrains.atcs.operation.Departures.Departure(
                            "t" + train, service, index, tracks[train % 3], java.util.OptionalDouble.of(eta), train == 0
                            ? dev.advancedtrains.atcs.operation.Departures.Status.BOARDING
                            : dev.advancedtrains.atcs.operation.Departures.Status.EN_ROUTE);
                    board.add(DisplayService.row(departure, line, network));
                    if (clock.size() < 3) {
                        clock.add(DisplayService.countdown(departure, line, network, true));
                    }
                    train++;
                }
            }
        }
        String title = DisplayService.platformTitle(hub, List.of());
        for (int[] size : new int[][] {{17, 5}, {17, 6}, {15, 6}, {15, 5}, {13, 5}, {7, 3}}) {
            int w = size[0] * 128, h = size[1] * 128;
            write(out, "board-" + size[0] + "x" + size[1], SplitFlapRenderer.board(new SplitFlapRenderer.Cache(),
                    SplitFlapRenderer.scene(hub.name(), null, title, 5, w, h), "14:05", board, "No departures").toImage());
        }
        write(out, "countdown-4x1", WayfindingRenderer.countdown(clock, "No trains", 512, 128));
        write(out, "countdown-4x2", WayfindingRenderer.countdown(clock, "No trains", 512, 256));
        // The platform sign and lines panel of every station with a train calling at a platform named "2".
        for (Station station : network.stations().values()) {
            if (station.platform("2").isEmpty()) continue;
            write(out, "platform-" + station.id() + "-5x1", WayfindingSigns.draw(sign(station.id(), List.of("2"), "platform", "arrow-up"), network, station, 640, 128));
        }
        network.station(hub.id()).ifPresent(station -> {
            try {
                write(out, "lines-" + station.id() + "-7x3", WayfindingSigns.draw(sign(station.id(), List.of(), "lines", null), network, station, 896, 384));
            } catch (Exception exception) {
                throw new IllegalStateException(exception);
            }
        });
        // Signs as the network makes them at a subway station (platforms known only by their numbers).
        if (here != null) {
            Station station = network.station(here).orElseThrow();
            List<String> called = new ArrayList<>();
            for (Service service : network.services()) {
                service.stops().stream().filter(stop -> stop.stationId().equals(here) && stop.platformId() != null)
                        .map(dev.advancedtrains.atcs.network.Stop::platformId).filter(id -> !called.contains(id)).forEach(called::add);
            }
            List<String> two = called.subList(0, Math.min(2, called.size()));
            write(out, "subway-platform-5x1", WayfindingSigns.draw(sign(here, two.subList(0, 1), "platform", "arrow-left"), network, station, 640, 128));
            write(out, "subway-pair-5x1", WayfindingSigns.draw(sign(here, two, "pair", null), network, station, 640, 128));
            write(out, "subway-pair-1x2", WayfindingSigns.draw(sign(here, two, "pair", null), network, station, 128, 256));
            write(out, "subway-lines-6x4", WayfindingSigns.draw(sign(here, List.of(), "lines", null), network, station, 768, 512));
        }
    }

    private static dev.advancedtrains.atcs.network.Display sign(String station, List<String> platforms, String mode, String arrow) {
        List<String> options = arrow == null ? List.of(mode) : List.of(mode, arrow);
        return new dev.advancedtrains.atcs.network.Display(station + "-sign", dev.advancedtrains.atcs.network.Display.Kind.SIGN, station,
                platforms, null, 1, 1, List.of(new dev.advancedtrains.atcs.network.Display.Frame(
                        new dev.advancedtrains.atcs.network.BlockPos("world", 0, 0, 0), 0, 0, 1)), List.of(), null, options, null);
    }

    private static void write(Path out, String name, BufferedImage image) throws Exception {
        ImageIO.write(MapPixels.of(image).toImage(), "png", out.resolve(name + ".png").toFile());
    }
}
