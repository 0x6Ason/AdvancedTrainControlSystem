package dev.advancedtrains.atcs.display;

import dev.advancedtrains.atcs.board.BoardRenderer;
import dev.advancedtrains.atcs.config.AtcsSettings;
import dev.advancedtrains.atcs.config.Messages;
import dev.advancedtrains.atcs.map.MapGeometry;
import dev.advancedtrains.atcs.map.StationLocator;
import dev.advancedtrains.atcs.network.BlockPos;
import dev.advancedtrains.atcs.network.Box;
import dev.advancedtrains.atcs.network.Display;
import dev.advancedtrains.atcs.network.Line;
import dev.advancedtrains.atcs.network.Network;
import dev.advancedtrains.atcs.network.Service;
import dev.advancedtrains.atcs.network.ServiceKey;
import dev.advancedtrains.atcs.network.Station;
import dev.advancedtrains.atcs.operation.Departures;
import dev.advancedtrains.atcs.operation.TrackPaths;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.JoinConfiguration;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Rotation;
import org.bukkit.World;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.Entity;
import org.bukkit.entity.ItemFrame;
import org.bukkit.entity.Player;
import org.bukkit.entity.TextDisplay;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.MapMeta;
import org.bukkit.map.MapCanvas;
import org.bukkit.map.MapCursor;
import org.bukkit.map.MapCursorCollection;
import org.bukkit.map.MapRenderer;
import org.bukkit.map.MapView;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.Transformation;
import org.joml.AxisAngle4f;
import org.joml.Vector3f;
import org.jspecify.annotations.Nullable;

import java.awt.image.BufferedImage;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Puts displays into the world and keeps them current: map items in item frames, and hologram
 * boards on text display entities. Only frames and positions an operator selected are ever
 * touched, and everything is recorded in network.yml so it survives restarts and can be taken
 * down again.
 *
 * <p>Displays are kept light. Every map holds its tile as map colours (16 KB, not a 64 KB RGB
 * picture), a tile is sent to players only when its bytes change, signs and roadmaps are drawn
 * once and again only when the network changes, and departure boards are assembled from flaps
 * drawn once and shared by every board, only when what they show changes and only while a
 * player is near enough to see them.
 */
public final class DisplayService {
    /** The id of the hand-held network map display. */
    public static final String HANDHELD_ID = "map";

    /** A board is kept current while a player is this close to it, in blocks. */
    static final double WATCH_DISTANCE = 96;
    /** Game ticks between the steps of the flaps turning. */
    private static final long TURN_TICKS = 3;
    /** How long pictures are drawn in one tick. */
    private static final long DRAW_NANOS = 4_000_000;

    private final Plugin plugin;
    private final Logger logger;
    private final Logos logos;
    private final SplitFlapRenderer.Cache flaps = new SplitFlapRenderer.Cache();
    /** Each departure board's scene and what it shows, by display id. */
    private final Map<String, BoardState> boards = new HashMap<>();
    /** What each countdown clock last showed, so it is drawn again only when that changes. */
    private final Map<String, List<WayfindingRenderer.Countdown>> countdowns = new HashMap<>();
    private @Nullable BukkitTask turning;
    private final NamespacedKey hologramKey;
    private AtcsSettings.Displays settings;
    /** Our renderer on each map we draw, by map id. */
    private final Map<Integer, TileRenderer> renderers = new HashMap<>();
    private final Set<Integer> missingMaps = new HashSet<>();
    private final Map<String, String> liveSignatures = new HashMap<>();
    private final Map<String, UUID> hologramEntities = new HashMap<>();
    private Map<String, Display> currentDisplays = Map.of();
    private final FrameCulling culling;
    /** Pictures that only change with the network, waiting to be drawn. */
    private final RedrawQueue waiting = new RedrawQueue();
    private boolean staticDirty = true;
    private int drawnPathsVersion = -1;

    /** Something about the selection or the world makes a display impossible. */
    public static final class DisplayException extends Exception {
        public DisplayException(String message) {
            super(message);
        }
    }

    /** Departures for a display, soonest first. */
    @FunctionalInterface
    public interface DepartureSource {
        List<Departures.Departure> departures(String stationId, Predicate<String> platformFilter, int count);
    }

    public DisplayService(Plugin plugin, AtcsSettings.Displays settings, Logos logos) {
        this.plugin = plugin;
        this.logger = plugin.getLogger();
        this.logos = logos;
        this.settings = settings;
        this.hologramKey = new NamespacedKey(plugin, "hologram");
        this.culling = new FrameCulling(plugin, () -> currentDisplays.values(), id -> {
            TileRenderer renderer = renderers.get(id);
            return renderer == null || renderer.pixels == null ? -1 : renderer.version;
        });
        culling.configure(settings.culling(), settings.cullDistance(), settings.cullSight());
    }

    public void reconfigure(AtcsSettings.Displays newSettings) {
        settings = newSettings;
        culling.configure(settings.culling(), settings.cullDistance(), settings.cullSight());
        redrawAll();
    }

    /** On disable: every frame hidden by culling is shown again. */
    public void close() {
        culling.close();
    }

    /** Frames currently not sent to players because they are too far or on another level. */
    public int culledFrames() {
        return culling.hiddenCount();
    }

    /** Map pictures sent to players' clients since the displays started. */
    public long picturesSent() {
        return culling.picturesSent();
    }

    /** The network changed: static pictures are drawn again, a few each tick. */
    public void networkChanged() {
        staticDirty = true;
        liveSignatures.clear();
        boards.clear();
    }

    public void redrawAll() {
        networkChanged();
    }

    // ---------------------------------------------------------------- refresh

    /**
     * Draws the live displays that changed and queues the others when the network did. Called on
     * the main thread as often as boards are refreshed.
     */
    public void tick(Network network, Messages messages, TrackPaths paths, StationLocator locator, DepartureSource departures) {
        if (network.displays().isEmpty()) {
            return;
        }
        boolean pathsChanged = drawnPathsVersion != paths.version();
        currentDisplays = network.displays();
        boards.keySet().retainAll(currentDisplays.keySet());
        countdowns.keySet().retainAll(currentDisplays.keySet());
        for (Display display : network.displays().values()) {
            try {
                if (display.kind() == Display.Kind.HOLOGRAM) {
                    refreshHologram(display, network, messages, departures);
                    continue;
                }
                attach(display);
                if (display.kind().live()) {
                    refreshBoardPicture(display, network, messages, departures);
                }
            } catch (RuntimeException exception) {
                logger.log(Level.WARNING, "Could not refresh display " + display.id(), exception);
            }
        }
        for (Display display : network.displays().values()) {
            // Only maps show where the track runs; trains teach a new stretch now and then.
            if (display.kind() != Display.Kind.HOLOGRAM && !display.kind().live()
                    && (staticDirty || pathsChanged && display.kind() == Display.Kind.MAP)) {
                waiting.add(display.id(), showsSomething(display));
            }
        }
        staticDirty = false;
        drawnPathsVersion = paths.version();
    }

    /** Draws pictures that wait, for a few milliseconds. Called on the main thread every tick. */
    public void drawWaiting(Network network, TrackPaths paths, Supplier<StationLocator> locator) {
        if (waiting.isEmpty()) {
            return;
        }
        StationLocator stations = locator.get();
        waiting.drain(DRAW_NANOS, System::nanoTime, id -> {
            Display display = network.display(id).orElse(null);
            if (display == null || display.kind() == Display.Kind.HOLOGRAM || display.kind().live()) {
                return;
            }
            try {
                drawStatic(display, network, paths, stations);
            } catch (RuntimeException exception) {
                logger.log(Level.WARNING, "Could not draw display " + id, exception);
            }
        });
    }

    private boolean showsSomething(Display display) {
        for (int id : display.allMaps()) {
            TileRenderer renderer = renderers.get(id);
            if (renderer != null && renderer.pixels == null) {
                return false;
            }
        }
        return true;
    }

    /** Makes sure every map of the display has our renderer, also after a restart. */
    private void attach(Display display) {
        for (int id : display.allMaps()) {
            if (renderers.containsKey(id)) {
                continue;
            }
            MapView view = Bukkit.getMap(id);
            if (view == null) {
                if (missingMaps.add(id)) {
                    logger.warning("Display " + display.id() + ": map " + id + " no longer exists; remove the display and make it again");
                }
                continue;
            }
            TileRenderer renderer = new TileRenderer(display.frames().isEmpty());
            prepare(view, renderer);
            renderers.put(id, renderer);
            staticDirty = true;
            liveSignatures.remove(display.id());
        }
    }

    private void prepare(MapView view, TileRenderer renderer) {
        for (MapRenderer existing : new ArrayList<>(view.getRenderers())) {
            view.removeRenderer(existing);
        }
        view.setScale(MapView.Scale.CLOSEST);
        view.setTrackingPosition(false);
        view.setUnlimitedTracking(false);
        view.setLocked(true);
        view.addRenderer(renderer);
    }

    private void drawStatic(Display display, Network network, TrackPaths paths, StationLocator locator) {
        int width = Math.max(1, display.columns()) * DisplayRenderer.TILE;
        int height = Math.max(1, display.rows()) * DisplayRenderer.TILE;
        BufferedImage mosaic;
        DisplayRenderer.@Nullable Projection projection = null;
        String world = null;
        switch (display.kind()) {
            case ROADMAP -> {
                Service service = network.service(display.service()).orElse(null);
                if (service == null) {
                    return;
                }
                mosaic = RoadmapRenderer.draw(network, service, display.stationId(),
                        display.option("left") ? RoadmapRenderer.Flow.LEFT : RoadmapRenderer.Flow.RIGHT, shape(display), width, height);
            }
            case LOGO -> {
                Station station = network.station(display.stationId()).orElse(null);
                if (station == null) {
                    return;
                }
                if (logos.stationOverridden(station.id())) {
                    // The operator's own picture for the station, with its name under it.
                    int size = Math.min(width, height);
                    mosaic = DisplayRenderer.logo(logos.station(network, station, size), station.name(), width, height);
                } else {
                    List<StationSignRenderer.LineMark> lines = new ArrayList<>();
                    for (Line line : network.linesCallingAt(station.id())) {
                        lines.add(new StationSignRenderer.LineMark(line.shortName(), line.color(), line.name()));
                    }
                    mosaic = StationSignRenderer.draw(station.name(), lines, display.note(), signStyle(display), width, height);
                }
            }
            case SIGN -> {
                Station station = network.station(display.stationId()).orElse(null);
                if (station == null) {
                    return;
                }
                mosaic = WayfindingSigns.draw(display, network, station, width, height);
            }
            case STATUS -> {
                List<WayfindingRenderer.Status> rows = new ArrayList<>();
                for (Line line : network.lines().values()) {
                    rows.add(new WayfindingRenderer.Status(new WayfindingRenderer.Mark(line.shortName(), line.color()), line.name(),
                            line.suspension() == null ? null : "Suspended: " + line.suspension()));
                }
                mosaic = WayfindingRenderer.status("Service Status", rows, width, height);
            }
            case MAP -> {
                world = mapWorld(display, network, locator);
                if (world == null) {
                    return;
                }
                if (!display.frames().isEmpty() && !display.option("geographic")) {
                    // A map on a wall is the diagram; a hand-held copy keeps the true geography for its cursor.
                    mosaic = schematic(network, locator, world, display.stationId(), width, height);
                } else {
                    DisplayRenderer.NetworkMap map = networkMap(network, paths, locator, world, display.stationId(), width, height);
                    mosaic = map.image();
                    projection = map.projection();
                }
            }
            default -> {
                return;
            }
        }
        show(display, MapPixels.of(mosaic), projection, world);
    }

    private static RoadmapRenderer.Shape shape(Display display) {
        return display.option("strip") ? RoadmapRenderer.Shape.STRIP
                : display.option("rows") ? RoadmapRenderer.Shape.ROWS
                : display.option("column") ? RoadmapRenderer.Shape.COLUMN
                : RoadmapRenderer.Shape.AUTO;
    }

    private StationSignRenderer.Style signStyle(Display display) {
        if (display.option("hong-kong")) {
            return StationSignRenderer.Style.MTR;
        }
        if (display.option("new-york")) {
            return StationSignRenderer.Style.MTA;
        }
        return settings.hongKongSigns() ? StationSignRenderer.Style.MTR : StationSignRenderer.Style.MTA;
    }

    /** Hands each map its tile; only tiles whose pixels changed are sent to players again. */
    private void show(Display display, MapPixels picture, DisplayRenderer.@Nullable Projection projection, @Nullable String world) {
        for (Display.Frame frame : display.frames()) {
            TileRenderer renderer = renderers.get(frame.map());
            if (renderer != null) {
                renderer.show(picture.tile(frame.column(), frame.row()), null, null);
            }
        }
        for (int id : display.maps()) {
            TileRenderer renderer = renderers.get(id);
            if (renderer != null) {
                renderer.show(picture.tile(0, 0), projection, world);
            }
        }
    }

    /** What a display shows now, put together from its maps: for exports. Null when nothing is drawn yet. */
    public @Nullable BufferedImage picture(Display display) {
        int columns = Math.max(1, display.columns());
        int rows = Math.max(1, display.rows());
        MapPixels picture = new MapPixels(columns * MapPixels.TILE, rows * MapPixels.TILE);
        boolean any = false;
        for (Display.Frame frame : display.frames()) {
            TileRenderer renderer = renderers.get(frame.map());
            byte[] tile = renderer == null ? null : renderer.pixels;
            if (tile != null) {
                picture.blit(MapPixels.ofTile(tile), frame.column() * MapPixels.TILE, frame.row() * MapPixels.TILE);
                any = true;
            }
        }
        if (!any && !display.maps().isEmpty()) {
            TileRenderer renderer = renderers.get(display.maps().get(0));
            if (renderer != null && renderer.pixels != null) {
                return MapPixels.ofTile(renderer.pixels).toImage();
            }
        }
        return any ? picture.toImage() : null;
    }

    /** Bytes held for displays: every map's tile and every board's scene, plus the shared flaps. */
    public long memoryBytes() {
        long total = (long) renderers.size() * MapPixels.TILE * MapPixels.TILE;
        for (BoardState board : boards.values()) {
            total += (long) board.scene.width() * board.scene.height();
        }
        return total + flaps.bytes();
    }

    /** The world a network map shows: where its frames hang, or else where most stations are. */
    private static @Nullable String mapWorld(Display display, Network network, StationLocator locator) {
        if (!display.frames().isEmpty()) {
            return display.frames().get(0).at().world();
        }
        if (!display.maps().isEmpty()) {
            MapView view = Bukkit.getMap(display.maps().get(0));
            if (view != null && view.getWorld() != null) {
                return view.getWorld().getName();
            }
        }
        Map<String, Integer> counts = new HashMap<>();
        for (MapGeometry.StationPoint point : MapGeometry.stations(network, locator)) {
            counts.merge(point.position().world(), 1, Integer::sum);
        }
        return counts.entrySet().stream().max(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse(null);
    }

    private static BufferedImage schematic(Network network, StationLocator locator, String world, @Nullable String hereId,
                                           int width, int height) {
        List<SchematicMapRenderer.MapStation> stations = new ArrayList<>();
        for (MapGeometry.StationPoint point : MapGeometry.stations(network, locator)) {
            if (point.position().world().equals(world)) {
                stations.add(new SchematicMapRenderer.MapStation(point.station().id(), point.station().name(),
                        point.position().x() + 0.5, point.position().z() + 0.5));
            }
        }
        List<SchematicMapRenderer.MapLine> lines = new ArrayList<>();
        for (Line line : network.lines().values()) {
            List<List<String>> runs = new ArrayList<>();
            for (Service service : line.services().values()) {
                List<String> run = new ArrayList<>();
                service.stops().forEach(stop -> run.add(stop.stationId()));
                if (service.circular() && run.size() > 2) {
                    run.add(run.get(0));
                }
                runs.add(run);
            }
            lines.add(new SchematicMapRenderer.MapLine(line.id(), line.shortName(), line.name(), line.color(), runs, line.suspended()));
        }
        return SchematicMapRenderer.draw("Railway Map", lines, stations, hereId, width, height);
    }

    private static DisplayRenderer.NetworkMap networkMap(Network network, TrackPaths paths, StationLocator locator, String world,
                                                         @Nullable String hereId, int width, int height) {
        List<DisplayRenderer.MapLine> lines = new ArrayList<>();
        for (MapGeometry.Segment segment : MapGeometry.spread(MapGeometry.segments(network, paths, locator))) {
            if (!segment.world().equals(world)) {
                continue;
            }
            List<double[]> points = new ArrayList<>();
            for (TrackPaths.Point point : segment.points()) {
                points.add(new double[] {point.x(), point.z()});
            }
            lines.add(new DisplayRenderer.MapLine(segment.line().suspended() ? 0x9E9E9E : segment.line().color(), points));
        }
        Set<String> termini = new HashSet<>();
        for (Service service : network.services()) {
            if (!service.circular() && service.size() > 0) {
                termini.add(service.stop(0).stationId());
                termini.add(service.stop(service.size() - 1).stationId());
            }
        }
        List<DisplayRenderer.MapStation> stations = new ArrayList<>();
        for (MapGeometry.StationPoint point : MapGeometry.stations(network, locator)) {
            if (!point.position().world().equals(world)) {
                continue;
            }
            stations.add(new DisplayRenderer.MapStation(point.station().id(), point.station().name(),
                    point.position().x() + 0.5, point.position().z() + 0.5,
                    point.lines().stream().map(Line::color).toList(), termini.contains(point.station().id())));
        }
        return DisplayRenderer.networkMap("", lines, stations, hereId, width, height);
    }

    /**
     * A departure board: its scene (drawn once), what it shows now, and while its flaps turn the
     * rows they turn from and the step they are at.
     */
    private static final class BoardState {
        final String sceneKey;
        final MapPixels scene;
        List<SplitFlapRenderer.Row> shown = List.of();
        String clock = "";
        String empty = "";
        List<SplitFlapRenderer.Row> from = List.of();
        int step = -1;

        BoardState(String sceneKey, MapPixels scene) {
            this.sceneKey = sceneKey;
            this.scene = scene;
        }
    }

    private void refreshBoardPicture(Display display, Network network, Messages messages, DepartureSource departures) {
        Station station = network.station(display.stationId()).orElse(null);
        if (station == null || !watched(display)) {
            return;
        }
        int width = Math.max(1, display.columns()) * DisplayRenderer.TILE;
        int height = Math.max(1, display.rows()) * DisplayRenderer.TILE;
        if (display.options().contains("countdown")) {
            refreshCountdown(display, network, messages, departures, station, width, height);
            return;
        }
        String clock = LocalTime.now().withSecond(0).withNano(0).toString();
        String platforms = boardHeading(station, display.platforms());
        String platformTitle = platformTitle(station, display.platforms());
        String sceneKey = width + "x" + height + "|" + station.name() + "|" + platforms + "|" + platformTitle + "|" + clock.length();
        BoardState state = boards.get(display.id());
        if (state == null || !state.sceneKey.equals(sceneKey)) {
            state = new BoardState(sceneKey, SplitFlapRenderer.scene(station.name(), platforms, platformTitle, clock.length(),
                    width, height));
            boards.put(display.id(), state);
        }
        List<SplitFlapRenderer.Row> rows = new ArrayList<>();
        int shown = SplitFlapRenderer.rows(width, height);
        for (Departures.Departure departure : mixed(departures.departures(station.id(), display::includesPlatform,
                shown * CANDIDATES), shown, SAME_SERVICE)) {
            Line line = network.line(departure.service().key().lineId()).orElse(null);
            if (line != null) {
                rows.add(row(departure, line, network));
            }
        }
        String empty = PlainTextComponentSerializer.plainText().serialize(messages.render("hologram.empty"));
        if (rows.equals(state.shown) && clock.equals(state.clock) && empty.equals(state.empty) && state.step < 0) {
            return;
        }
        boolean turn = settings.boardAnimation() && !state.shown.isEmpty() && !rows.equals(state.shown);
        state.from = state.step >= 0 ? state.from : state.shown;
        state.shown = rows;
        state.clock = clock;
        state.empty = empty;
        if (turn) {
            state.step = 1;
            draw(display, state, SplitFlapRenderer.between(state.from, rows, 1, width, height));
            startTurning();
        } else {
            state.step = -1;
            draw(display, state, rows);
        }
    }

    private void draw(Display display, BoardState state, List<SplitFlapRenderer.Row> rows) {
        show(display, SplitFlapRenderer.board(flaps, state.scene, state.clock, rows, state.empty), null, null);
    }

    /** Steps every turning board on; the task stops itself when no board is turning. */
    private void startTurning() {
        if (turning != null) {
            return;
        }
        turning = plugin.getServer().getScheduler().runTaskTimer(plugin, () -> {
            boolean any = false;
            for (Map.Entry<String, BoardState> entry : boards.entrySet()) {
                BoardState state = entry.getValue();
                if (state.step < 0) {
                    continue;
                }
                Display display = currentDisplays.get(entry.getKey());
                if (display == null) {
                    state.step = -1;
                    continue;
                }
                int width = state.scene.width();
                int height = state.scene.height();
                state.step += 2;
                if (state.step >= SplitFlapRenderer.steps()) {
                    state.step = -1;
                    draw(display, state, state.shown);
                } else {
                    draw(display, state, SplitFlapRenderer.between(state.from, state.shown, state.step, width, height));
                    any = true;
                }
            }
            if (!any && turning != null) {
                turning.cancel();
                turning = null;
            }
        }, TURN_TICKS, TURN_TICKS);
    }

    /** Whether a player is near enough to see the display; boards nobody can see are not kept current. */
    private static boolean watched(Display display) {
        if (display.frames().isEmpty()) {
            return true;
        }
        BlockPos at = display.frames().get(0).at();
        World world = Bukkit.getWorld(at.world());
        if (world == null || !world.isChunkLoaded(at.chunkX(), at.chunkZ())) {
            return false;
        }
        double limit = WATCH_DISTANCE * WATCH_DISTANCE;
        for (Player player : world.getPlayers()) {
            Location location = player.getLocation();
            double dx = location.getX() - at.x();
            double dy = location.getY() - at.y();
            double dz = location.getZ() - at.z();
            if (dx * dx + dy * dy + dz * dz <= limit) {
                return true;
            }
        }
        return false;
    }

    /** A departure as the flaps show it: minutes to go, the line, where it goes, the platform, a remark. */
    /** A board's heading for its platforms: their own names ("Tracks 13 & 14"), else "Platforms 1, 2"; null for all. */
    static @Nullable String boardHeading(Station station, List<String> platforms) {
        if (platforms.isEmpty()) {
            return null;
        }
        if (platforms.stream().allMatch(id -> WayfindingSigns.named(station, id))) {
            return WayfindingSigns.platformNames(station, platforms);
        }
        return (platforms.size() == 1 ? "Platform " : "Platforms ") + String.join(", ", platforms);
    }

    /** A board shows at most this many trains of one service while trains of others wait for a row. */
    static final int SAME_SERVICE = 2;
    /** How many departures a board looks through for each row it has, to find the others. */
    private static final int CANDIDATES = 4;

    /**
     * The departures a board shows: soonest first, but no more than {@code perService} of one
     * service (one line's trains on one pattern) while another service's train is waiting for a row,
     * so a busy line does not fill the board. Rows still free afterwards go to the next trains,
     * whatever their service: a station with one service shows as many of its trains as it has rows.
     */
    static List<Departures.Departure> mixed(List<Departures.Departure> soonestFirst, int rows, int perService) {
        Map<ServiceKey, Integer> counts = new HashMap<>();
        Set<Departures.Departure> picked = new HashSet<>();
        for (Departures.Departure departure : soonestFirst) {
            if (picked.size() >= rows) {
                break;
            }
            if (counts.merge(departure.service().key(), 1, Integer::sum) <= perService) {
                picked.add(departure);
            }
        }
        for (Departures.Departure departure : soonestFirst) {
            if (picked.size() >= rows) {
                break;
            }
            picked.add(departure);
        }
        List<Departures.Departure> result = new ArrayList<>();
        for (Departures.Departure departure : soonestFirst) {
            if (picked.contains(departure)) {
                result.add(departure);
            }
        }
        return result;
    }

    /**
     * The board's title over the platform column: {@code TRACK} where every named platform it lists
     * (or the station has, for a board of the whole station) is a "Track N", as at a terminal;
     * otherwise {@code PLAT}.
     */
    static String platformTitle(Station station, List<String> platforms) {
        List<String> names = new ArrayList<>();
        for (String id : platforms.isEmpty() ? station.platforms().keySet() : platforms) {
            station.platform(id).map(dev.advancedtrains.atcs.network.Platform::name).filter(name -> !name.isBlank()).ifPresent(names::add);
        }
        boolean tracks = !names.isEmpty() && names.stream().allMatch(name -> name.regionMatches(true, 0, "Track ", 0, 6));
        return tracks ? "TRACK" : SplitFlapRenderer.PLATFORM_TITLE;
    }

    /**
     * The stations a departure calls at before its destination, in order. A circular service, whose
     * destination is its next stop, lists the stops after that one, as far as four.
     */
    static List<String> callingPoints(Departures.Departure departure, Network network) {
        Service service = departure.service();
        List<String> names = new ArrayList<>();
        Optional<dev.advancedtrains.atcs.network.Stop> destination = service.destinationFrom(departure.stopIndex());
        int index = departure.stopIndex();
        boolean passedDestination = !service.circular();
        for (int step = 0; step < service.size(); step++) {
            index = service.nextCallingIndex(index);
            if (index < 0 || index == departure.stopIndex()) {
                break;
            }
            dev.advancedtrains.atcs.network.Stop stop = service.stop(index);
            if (destination.isPresent() && stop == destination.get()) {
                if (!service.circular()) {
                    break;
                }
                passedDestination = true;
                continue;
            }
            if (passedDestination) {
                names.add(network.stationName(stop.stationId()));
                if (service.circular() && names.size() >= 4) {
                    break;
                }
            }
        }
        return names;
    }

    /** A countdown clock: the next trains from its platforms, drawn again only when what it says changes. */
    private void refreshCountdown(Display display, Network network, Messages messages, DepartureSource departures,
                                  Station station, int width, int height) {
        List<WayfindingRenderer.Countdown> rows = new ArrayList<>();
        for (Departures.Departure departure : departures.departures(station.id(), display::includesPlatform,
                WayfindingRenderer.countdownRows(width, height))) {
            Line line = network.line(departure.service().key().lineId()).orElse(null);
            if (line != null) {
                rows.add(countdown(departure, line, network, display.platforms().size() != 1));
            }
        }
        if (rows.equals(countdowns.get(display.id()))) {
            return;
        }
        countdowns.put(display.id(), rows);
        String empty = PlainTextComponentSerializer.plainText().serialize(messages.render("hologram.empty"));
        show(display, MapPixels.of(WayfindingRenderer.countdown(rows, empty, width, height)), null, null);
    }

    /**
     * One train on a countdown clock: "Boarding", "Arriving", "3 min" ("~3 min" for a guess),
     * "Delayed"; with its platform where the clock is for more than one.
     */
    static WayfindingRenderer.Countdown countdown(Departures.Departure departure, Line line, Network network, boolean platforms) {
        String destination = departure.service().destinationFrom(departure.stopIndex())
                .map(stop -> network.stationName(stop.stationId())).orElse(departure.service().name());
        String due;
        boolean alert = departure.late();
        if (line.suspended()) {
            due = "Suspended";
            alert = true;
        } else if (departure.status() == Departures.Status.BOARDING) {
            due = "Boarding";
        } else if (departure.etaSeconds().isEmpty()) {
            due = departure.late() ? "Delayed" : "";
        } else {
            double seconds = departure.etaSeconds().getAsDouble();
            if (seconds <= BoardRenderer.ARRIVING_SECONDS && !departure.approximate()) {
                due = "Arriving";
            } else {
                due = (departure.approximate() ? "~" : "") + (int) Math.max(1, Math.ceil(seconds / 60)) + " min";
            }
        }
        boolean express = dev.advancedtrains.atcs.network.ServicePatterns.express(network, departure.service().key());
        return new WayfindingRenderer.Countdown(new WayfindingRenderer.Mark(line.shortName(), line.color(), express), destination,
                platforms ? BoardRenderer.platformLabel(network, departure) : null, due, alert);
    }

    static SplitFlapRenderer.Row row(Departures.Departure departure, Line line, Network network) {
        String destination = departure.service().destinationFrom(departure.stopIndex())
                .map(stop -> network.stationName(stop.stationId())).orElse(departure.service().name());
        SplitFlapRenderer.Remark remark;
        String due;
        if (line.suspended()) {
            remark = SplitFlapRenderer.Remark.SUSPENDED;
            due = "";
        } else if (departure.status() == Departures.Status.BOARDING) {
            remark = SplitFlapRenderer.Remark.BOARDING;
            due = "NOW";
        } else if (departure.etaSeconds().isEmpty()) {
            remark = departure.late() ? SplitFlapRenderer.Remark.DELAYED : SplitFlapRenderer.Remark.NONE;
            due = "--";
        } else {
            double seconds = departure.etaSeconds().getAsDouble();
            int minutes = (int) Math.max(1, Math.ceil(seconds / 60));
            due = seconds <= 30 && !departure.approximate() ? "NOW" : (departure.approximate() ? "~" : "") + minutes + " MIN";
            if (due.length() > 6) {
                due = minutes + " MIN";
            }
            remark = departure.late() ? SplitFlapRenderer.Remark.DELAYED
                    : seconds <= BoardRenderer.ARRIVING_SECONDS && !departure.approximate() ? SplitFlapRenderer.Remark.ARRIVING
                    : SplitFlapRenderer.Remark.NONE;
        }
        boolean express = dev.advancedtrains.atcs.network.ServicePatterns.express(network, departure.service().key());
        if (express && remark == SplitFlapRenderer.Remark.NONE) {
            remark = SplitFlapRenderer.Remark.EXPRESS;
        }
        return new SplitFlapRenderer.Row(due, line.shortName(), line.color(), destination, departure.platformId(), remark, null,
                SplitFlapRenderer.via(callingPoints(departure, network)), express);
    }

    private void refreshHologram(Display display, Network network, Messages messages, DepartureSource departures) {
        Display.Hologram hologram = display.hologram();
        Station station = network.station(display.stationId()).orElse(null);
        if (hologram == null || station == null) {
            return;
        }
        List<Component> lines = new ArrayList<>();
        String platform = display.platforms().isEmpty() ? "" : String.join(", ", display.platforms());
        lines.add(messages.render("hologram.header",
                Placeholder.unparsed("station", station.name()),
                Placeholder.component("platform_suffix", platform.isEmpty() ? Component.empty()
                        : messages.render("hologram.platform-suffix", Placeholder.unparsed("platform", platform)))));
        List<Departures.Departure> upcoming = departures.departures(station.id(), display::includesPlatform, settings.hologramDepartures());
        if (upcoming.isEmpty()) {
            lines.add(messages.render("hologram.empty"));
        }
        for (Departures.Departure departure : upcoming) {
            if (network.line(departure.service().key().lineId()).isEmpty()) {
                continue;
            }
            lines.add(messages.render("hologram.departure", BoardRenderer.placeholders(departure, network, messages)));
        }
        Component text = Component.join(JoinConfiguration.newlines(), lines);
        String signature = PlainTextComponentSerializer.plainText().serialize(text) + text.hashCode();
        TextDisplay entity = hologramEntity(display, hologram, true);
        if (entity == null) {
            return;
        }
        face(entity, hologram.facing());
        if (signature.equals(liveSignatures.get(display.id()))) {
            return;
        }
        liveSignatures.put(display.id(), signature);
        entity.text(text);
    }

    /** The hologram's entity, found by its tag or spawned again when it is gone and the chunk is loaded. */
    private @Nullable TextDisplay hologramEntity(Display display, Display.Hologram hologram, boolean spawnIfMissing) {
        UUID cached = hologramEntities.get(display.id());
        if (cached != null && Bukkit.getEntity(cached) instanceof TextDisplay entity && entity.isValid()) {
            return entity;
        }
        if (hologram.entity() != null && Bukkit.getEntity(hologram.entity()) instanceof TextDisplay entity && entity.isValid()) {
            hologramEntities.put(display.id(), entity.getUniqueId());
            return entity;
        }
        World world = Bukkit.getWorld(hologram.world());
        if (world == null || !world.isChunkLoaded(((int) Math.floor(hologram.x())) >> 4, ((int) Math.floor(hologram.z())) >> 4)) {
            return null;
        }
        BoundingBox around = new BoundingBox(hologram.x() - 1.5, hologram.y() - 1.5, hologram.z() - 1.5,
                hologram.x() + 1.5, hologram.y() + 3, hologram.z() + 1.5);
        for (Entity entity : world.getNearbyEntities(around, candidate -> candidate instanceof TextDisplay)) {
            String tag = entity.getPersistentDataContainer().get(hologramKey, PersistentDataType.STRING);
            if (display.id().equals(tag)) {
                hologramEntities.put(display.id(), entity.getUniqueId());
                return (TextDisplay) entity;
            }
        }
        if (!spawnIfMissing) {
            return null;
        }
        TextDisplay spawned = spawnHologram(display.id(), new Location(world, hologram.x(), hologram.y(), hologram.z()), hologram.facing());
        hologramEntities.put(display.id(), spawned.getUniqueId());
        liveSignatures.remove(display.id());
        return spawned;
    }

    /**
     * Turns the hologram to face one way and keeps it there; one placed before holograms had a
     * direction keeps turning to each viewer until it is given one ({@code /atcs display face}).
     */
    private static void face(TextDisplay entity, @Nullable Float facing) {
        if (facing == null) {
            return;
        }
        if (entity.getBillboard() != org.bukkit.entity.Display.Billboard.FIXED) {
            entity.setBillboard(org.bukkit.entity.Display.Billboard.FIXED);
        }
        if (Math.abs(entity.getLocation().getYaw() - facing) > 0.1) {
            entity.setRotation(facing, 0);
        }
    }

    /** Points a hologram at a yaw now and records nothing: the caller saves the display. */
    public void face(Display display, float yaw) {
        if (display.hologram() == null) {
            return;
        }
        TextDisplay entity = hologramEntity(display, display.hologram(), false);
        if (entity != null) {
            face(entity, yaw);
        }
    }

    /** The yaw that turns a hologram's text towards someone looking with this yaw, square to the walls. */
    public static float facing(float viewerYaw) {
        float yaw = viewerYaw + 180;
        while (yaw > 180) {
            yaw -= 360;
        }
        while (yaw <= -180) {
            yaw += 360;
        }
        // Square to the walls: someone placing a board looks along the platform, give or take.
        return Math.round(yaw / 90f) * 90f;
    }

    private TextDisplay spawnHologram(String id, Location at, @Nullable Float facing) {
        float scale = (float) settings.hologramScale();
        Location place = at.clone();
        if (facing != null) {
            place.setYaw(facing);
            place.setPitch(0);
        }
        return at.getWorld().spawn(place, TextDisplay.class, entity -> {
            entity.setBillboard(facing == null ? org.bukkit.entity.Display.Billboard.VERTICAL : org.bukkit.entity.Display.Billboard.FIXED);
            entity.setAlignment(TextDisplay.TextAlignment.CENTER);
            entity.setLineWidth(400);
            entity.setSeeThrough(settings.hologramSeeThrough());
            entity.setShadowed(false);
            entity.setDefaultBackground(false);
            entity.setBackgroundColor(org.bukkit.Color.fromARGB(200, 20, 24, 30));
            entity.setPersistent(true);
            entity.setTransformation(new Transformation(new Vector3f(), new AxisAngle4f(), new Vector3f(scale, scale, scale), new AxisAngle4f()));
            entity.getPersistentDataContainer().set(hologramKey, PersistentDataType.STRING, id);
            entity.text(Component.text("ATCS"));
        });
    }

    // ---------------------------------------------------------------- creating

    /** An item frame and its place in the mosaic. */
    public record FrameSlot(ItemFrame frame, int column, int row) {
    }

    /** The item frames of a selection, arranged as the viewer sees them. */
    public record FrameGrid(World world, BlockFace facing, int columns, int rows, List<FrameSlot> slots) {
    }

    /** Finds the item frames in the selection and arranges them into a mosaic. */
    public FrameGrid frames(World world, Box selection, Network network) throws DisplayException {
        if (!world.getName().equals(selection.world())) {
            throw new DisplayException("The selection is in another world");
        }
        BoundingBox bounds = new BoundingBox(selection.minX(), selection.minY(), selection.minZ(),
                selection.maxX() + 1, selection.maxY() + 1, selection.maxZ() + 1);
        List<ItemFrame> frames = new ArrayList<>();
        for (Entity entity : world.getNearbyEntities(bounds, candidate -> candidate instanceof ItemFrame)) {
            frames.add((ItemFrame) entity);
        }
        if (frames.isEmpty()) {
            throw new DisplayException("No item frames in the selection (" + selection.describe()
                    + "). Hang item frames on a wall, select them with the wand, then run the command again.");
        }
        BlockFace facing = frames.get(0).getFacing();
        for (ItemFrame frame : frames) {
            if (frame.getFacing() != facing) {
                throw new DisplayException("All frames must hang on the same wall, facing the same way");
            }
        }
        if (facing == BlockFace.UP || facing == BlockFace.DOWN) {
            throw new DisplayException("Frames must hang on a wall, not on a floor or ceiling");
        }
        for (ItemFrame frame : frames) {
            BlockPos at = position(frame);
            for (Display other : network.displays().values()) {
                for (Display.Frame used : other.frames()) {
                    if (used.at().equals(at)) {
                        throw new DisplayException("The frame at " + at.coordinates() + " already belongs to display "
                                + other.id() + "; remove that first");
                    }
                }
            }
        }
        TreeSet<Integer> across = new TreeSet<>();
        TreeSet<Integer> down = new TreeSet<>();
        for (ItemFrame frame : frames) {
            across.add(across(frame, facing));
            down.add(-frame.getLocation().getBlockY());
        }
        List<Integer> columns = new ArrayList<>(across);
        List<Integer> rows = new ArrayList<>(down);
        List<FrameSlot> slots = new ArrayList<>();
        Set<String> taken = new HashSet<>();
        for (ItemFrame frame : frames) {
            int column = columns.indexOf(across(frame, facing));
            int row = rows.indexOf(-frame.getLocation().getBlockY());
            if (!taken.add(column + "," + row)) {
                throw new DisplayException("Two frames share the same spot in the mosaic; is one of them in front of another?");
            }
            slots.add(new FrameSlot(frame, column, row));
        }
        if (slots.size() != columns.size() * rows.size()) {
            throw new DisplayException("Frames must fill a rectangle: found " + slots.size() + " frames in "
                    + columns.size() + " x " + rows.size());
        }
        slots.sort(Comparator.comparingInt(FrameSlot::row).thenComparingInt(FrameSlot::column));
        return new FrameGrid(world, facing, columns.size(), rows.size(), slots);
    }

    /** The frame's position along the wall, increasing to the viewer's right. */
    private static int across(ItemFrame frame, BlockFace facing) {
        Location at = frame.getLocation();
        return switch (facing) {
            case NORTH -> -at.getBlockX();
            case SOUTH -> at.getBlockX();
            case EAST -> -at.getBlockZ();
            case WEST -> at.getBlockZ();
            default -> at.getBlockX();
        };
    }

    private static BlockPos position(ItemFrame frame) {
        Location at = frame.getLocation();
        return new BlockPos(at.getWorld().getName(), at.getBlockX(), at.getBlockY(), at.getBlockZ());
    }

    /** Creates the maps, puts them into the frames and returns the display to record. */
    public Display createFrames(String id, Display.Kind kind, @Nullable String stationId, List<String> platforms,
                                @Nullable ServiceKey service, FrameGrid grid, String label, List<String> options, @Nullable String note) {
        List<Display.Frame> frames = new ArrayList<>();
        for (FrameSlot slot : grid.slots()) {
            MapView view = newView(grid.world(), false);
            ItemFrame frame = slot.frame();
            frame.setItem(mapItem(view, label), false);
            frame.setRotation(Rotation.NONE);
            if (settings.fixFrames()) {
                frame.setFixed(true);
            }
            frames.add(new Display.Frame(position(frame), slot.column(), slot.row(), view.getId()));
        }
        staticDirty = true;
        return new Display(id, kind, stationId, platforms, service, grid.columns(), grid.rows(), frames, List.of(), null, options, note);
    }

    /** Spawns the hologram and returns the display to record. */
    public Display createHologram(String id, String stationId, List<String> platforms, Location at, float facing) {
        TextDisplay entity = spawnHologram(id, at, facing);
        hologramEntities.put(id, entity.getUniqueId());
        return new Display(id, Display.Kind.HOLOGRAM, stationId, platforms, null, 0, 0, List.of(), List.of(),
                new Display.Hologram(at.getWorld().getName(), at.getX(), at.getY(), at.getZ(), entity.getUniqueId(), facing));
    }

    /**
     * The hand-held network map: one shared map every copy shows, with each holder's own position
     * on it. Returns the existing display when its map still exists, otherwise a new one to record.
     */
    public Display handheld(Network network, World world) {
        Optional<Display> existing = network.display(HANDHELD_ID);
        if (existing.isPresent() && !existing.get().maps().isEmpty() && Bukkit.getMap(existing.get().maps().get(0)) != null) {
            return existing.get();
        }
        MapView view = newView(world, true);
        staticDirty = true;
        return new Display(HANDHELD_ID, Display.Kind.MAP, null, List.of(), null, 1, 1, List.of(), List.of(view.getId()), null);
    }

    public ItemStack handheldItem(Display display, String label) {
        MapView view = Bukkit.getMap(display.maps().get(0));
        if (view == null) {
            throw new IllegalStateException("The hand-held map no longer exists");
        }
        return mapItem(view, label);
    }

    private MapView newView(World world, boolean contextual) {
        MapView view = Bukkit.createMap(world);
        TileRenderer renderer = new TileRenderer(contextual);
        prepare(view, renderer);
        renderers.put(view.getId(), renderer);
        return view;
    }

    private static ItemStack mapItem(MapView view, String label) {
        ItemStack item = new ItemStack(Material.FILLED_MAP);
        MapMeta meta = (MapMeta) item.getItemMeta();
        meta.setMapView(view);
        meta.itemName(Component.text(label));
        item.setItemMeta(meta);
        return item;
    }

    // ---------------------------------------------------------------- removing

    /** Empties the display's frames or removes its hologram. Returns what could not be found. */
    public List<String> remove(Display display) {
        List<String> notes = new ArrayList<>();
        for (Display.Frame frame : display.frames()) {
            World world = Bukkit.getWorld(frame.at().world());
            if (world == null) {
                notes.add("world " + frame.at().world() + " is not loaded; the frame at " + frame.at().coordinates() + " keeps its map");
                continue;
            }
            world.getChunkAt(frame.at().x() >> 4, frame.at().z() >> 4);
            boolean found = false;
            BoundingBox block = new BoundingBox(frame.at().x(), frame.at().y(), frame.at().z(),
                    frame.at().x() + 1, frame.at().y() + 1, frame.at().z() + 1);
            for (Entity entity : world.getNearbyEntities(block, candidate -> candidate instanceof ItemFrame)) {
                ItemFrame itemFrame = (ItemFrame) entity;
                ItemStack item = itemFrame.getItem();
                if (item.getItemMeta() instanceof MapMeta meta && meta.hasMapView() && meta.getMapView() != null
                        && meta.getMapView().getId() == frame.map()) {
                    itemFrame.setItem(new ItemStack(Material.AIR), false);
                    itemFrame.setFixed(false);
                    found = true;
                }
            }
            if (!found) {
                notes.add("no frame with map " + frame.map() + " at " + frame.at().coordinates());
            }
            TileRenderer renderer = renderers.remove(frame.map());
            MapView view = Bukkit.getMap(frame.map());
            if (renderer != null && view != null) {
                view.removeRenderer(renderer);
            }
        }
        for (int id : display.maps()) {
            TileRenderer renderer = renderers.remove(id);
            MapView view = Bukkit.getMap(id);
            if (renderer != null && view != null) {
                view.removeRenderer(renderer);
            }
        }
        if (display.hologram() != null) {
            TextDisplay entity = hologramEntity(display, display.hologram(), false);
            if (entity != null) {
                entity.remove();
            } else {
                notes.add("the hologram entity was not found (chunk not loaded?); it is removed when its chunk loads next");
            }
            hologramEntities.remove(display.id());
        }
        liveSignatures.remove(display.id());
        return notes;
    }

    /** Problems with a display as the world is now, for lists. */
    public List<String> check(Display display) {
        List<String> problems = new ArrayList<>();
        for (int id : display.allMaps()) {
            if (Bukkit.getMap(id) == null) {
                problems.add("map " + id + " no longer exists");
            }
        }
        return problems;
    }

    /** Removes stray hologram entities whose display no longer exists, in loaded chunks of {@code world}. */
    public int removeStrays(World world, Network network) {
        int removed = 0;
        for (TextDisplay entity : world.getEntitiesByClass(TextDisplay.class)) {
            String tag = entity.getPersistentDataContainer().get(hologramKey, PersistentDataType.STRING);
            if (tag != null && network.display(tag).isEmpty()) {
                entity.remove();
                removed++;
            }
        }
        return removed;
    }

    // ---------------------------------------------------------------- renderer

    /**
     * Draws one tile onto a map, once per change, and the holder's position on hand-held maps.
     * The tile is kept as map colours and copied onto the map as it is, without converting it.
     */
    private static final class TileRenderer extends MapRenderer {
        private volatile byte @Nullable [] pixels;
        private volatile DisplayRenderer.@Nullable Projection projection;
        private volatile @Nullable String world;
        private volatile int version;
        private final Map<MapCanvas, Integer> drawn = new WeakHashMap<>();

        TileRenderer(boolean contextual) {
            super(contextual);
        }

        /** Takes the tile; false when it is what the map already shows. */
        boolean show(byte[] tile, DisplayRenderer.@Nullable Projection newProjection, @Nullable String newWorld) {
            byte[] current = pixels;
            if (current != null && Arrays.equals(current, tile) && Objects.equals(world, newWorld)
                    && Objects.equals(projection, newProjection)) {
                return false;
            }
            pixels = tile;
            projection = newProjection;
            world = newWorld;
            version++;
            return true;
        }

        @Override
        @SuppressWarnings("deprecation")
        public void render(MapView view, MapCanvas canvas, Player player) {
            byte[] current = pixels;
            if (current == null) {
                return;
            }
            Integer seen = drawn.get(canvas);
            if (seen == null || seen != version) {
                for (int y = 0; y < MapPixels.TILE; y++) {
                    for (int x = 0; x < MapPixels.TILE; x++) {
                        canvas.setPixel(x, y, current[y * MapPixels.TILE + x]);
                    }
                }
                drawn.put(canvas, version);
            }
            DisplayRenderer.Projection currentProjection = projection;
            if (!isContextual() || currentProjection == null) {
                return;
            }
            MapCursorCollection cursors = new MapCursorCollection();
            Location at = player.getLocation();
            if (at.getWorld() != null && at.getWorld().getName().equals(world) && currentProjection.covers(at.getX(), at.getZ())) {
                int x = (int) Math.round(currentProjection.pixelX(at.getX()) * 2) - 128;
                int y = (int) Math.round(currentProjection.pixelY(at.getZ()) * 2) - 128;
                byte direction = (byte) Math.floorMod(Math.round(at.getYaw() * 16f / 360f), 16);
                cursors.addCursor(new MapCursor((byte) Math.max(-128, Math.min(127, x)), (byte) Math.max(-128, Math.min(127, y)),
                        direction, MapCursor.Type.PLAYER, true));
            }
            canvas.setCursors(cursors);
        }
    }

    /** For tests and status: how many maps carry a renderer. */
    public int attachedMaps() {
        return renderers.size();
    }

    /** The ids of displays in insertion order with their descriptions, for status lines. */
    public static Map<String, String> describe(Network network) {
        Map<String, String> result = new LinkedHashMap<>();
        for (Display display : network.displays().values()) {
            result.put(display.id(), display.describe(network));
        }
        return result;
    }
}
