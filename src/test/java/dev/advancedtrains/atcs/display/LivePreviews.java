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
    }

    private static void write(Path out, String name, BufferedImage image) throws Exception {
        ImageIO.write(MapPixels.of(image).toImage(), "png", out.resolve(name + ".png").toFile());
    }
}
