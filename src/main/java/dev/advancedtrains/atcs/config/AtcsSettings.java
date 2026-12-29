package dev.advancedtrains.atcs.config;

import dev.advancedtrains.atcs.control.StationControl;
import dev.advancedtrains.atcs.importer.StationImporter;
import dev.advancedtrains.atcs.operation.RouteMatcher;
import net.kyori.adventure.key.InvalidKeyException;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.sound.Sound;
import org.bukkit.configuration.ConfigurationSection;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Typed view of {@code config.yml}. Invalid values never stop the plugin: they are replaced by the
 * default and reported in {@link #warnings()}.
 */
public record AtcsSettings(
        Passenger passenger,
        Boards boards,
        Displays displays,
        Timing timing,
        BlueMap blueMap,
        SignLink signLink,
        Web web,
        Editor editor,
        Importer importer,
        Assignment assignment,
        Trains trains,
        Spawning spawning,
        Control control,
        Logging logging,
        boolean debug,
        List<String> warnings) {

    public static final int CONFIG_VERSION = 3;

    public enum UnassignedTrains { NONE, TITLE }

    public record Passenger(
            boolean enabled,
            boolean bossBar,
            boolean arrivalTitle,
            int titleFadeIn,
            int titleStay,
            int titleFadeOut,
            boolean chatAnnouncements,
            double approachDistance,
            boolean showPassing,
            UnassignedTrains unassignedTrains,
            @Nullable Sound arrivalSound,
            @Nullable Sound departureSound,
            @Nullable Sound approachingSound) {
    }

    /**
     * Displays in the world: pictures on map items in item frames, and hologram boards.
     *
     * @param fixFrames          whether frames that hold a display are fixed so players cannot rotate or empty them
     * @param hologramDepartures how many departures a hologram board lists
     * @param hologramScale      text size of hologram boards, 1 being the vanilla size
     * @param hologramSeeThrough whether hologram boards show through blocks
     */
    /**
     * @param hongKongSigns  station signs in the Hong Kong manner unless a display says otherwise
     *                       (white with a band of line colours) rather than the New York one
     * @param boardAnimation the flaps of departure boards turn to new departures
     * @param culling        frames are only sent to players who can see them
     * @param cullDistance   how far a small display carries; bigger ones carry further
     * @param cullSight      whether a display must also be in sight (not behind walls or floors)
     */
    public record Displays(boolean fixFrames, int hologramDepartures, double hologramScale, boolean hologramSeeThrough,
                           boolean hongKongSigns, boolean boardAnimation, boolean culling, double cullDistance, boolean cullSight) {
        public Displays(boolean fixFrames, int hologramDepartures, double hologramScale, boolean hologramSeeThrough) {
            this(fixFrames, hologramDepartures, hologramScale, hologramSeeThrough, false, true, true, 48, true);
        }

        public Displays(boolean fixFrames, int hologramDepartures, double hologramScale, boolean hologramSeeThrough,
                        boolean hongKongSigns, boolean boardAnimation) {
            this(fixFrames, hologramDepartures, hologramScale, hologramSeeThrough, hongKongSigns, boardAnimation, true, 48, true);
        }
    }

    /** The manner of station signs: {@code new-york} or {@code hong-kong} in config.yml. */
    public enum SignStyle { NEW_YORK, HONG_KONG }

    public record Boards(int refreshTicks, double defaultDwellSeconds) {
    }

    /**
     * @param assumedSpeed blocks per second assumed for a segment nobody has learned, until trains
     *                     have run enough learned track to measure the railway's usual speed
     */
    public record Timing(double smoothing, int saveIntervalMinutes, double assumedSpeed) {
    }

    public record BlueMap(
            boolean enabled,
            String markerSetLabel,
            boolean showStations,
            boolean showLines,
            boolean showTrains,
            int trainRefreshTicks,
            boolean recordTrackPaths,
            int lineWidth,
            boolean logos,
            int stationIconSize,
            int minorStationMaxDistance,
            boolean trainIcons) {
    }

    public record SignLink(boolean enabled, int departuresPerStation) {
    }

    /**
     * The railway website: a folder of static files that any web server can serve.
     *
     * @param folder where to write; empty for BlueMap's web root plus {@code /atcs}
     */
    public record Web(boolean enabled, String folder, String title, int refreshSeconds, boolean blueMapButton) {
    }

    /**
     * The web editor's server.
     *
     * @param bind           the address to listen on; localhost unless it sits behind a reverse proxy
     * @param host           the host name links use, when it differs from {@code bind}
     * @param sessionMinutes how long a session stays signed in while unused
     */
    public record Editor(boolean enabled, String bind, int port, String host, int sessionMinutes) {
    }

    public record Importer(StationImporter.Settings settings, int chunksPerTick) {
    }

    /**
     * @param inferFromRoute give a train with no service the one service whose stop order matches
     *                       the stations it has visited
     * @param minStops       visits needed before a service is inferred
     */
    public record Assignment(boolean inferFromRoute, int minStops) {
    }

    /**
     * @param rename           name trains after their service when ATCS assigns one
     * @param nameFormat       with placeholders {@code <line>}, {@code <service>} and {@code <n>}
     * @param keepChunksLoaded switch TrainCarts' keep-chunks-loaded on for every train
     * @param chunkSimulation  what runs in the chunks a train on a service keeps loaded
     * @param blockCollisions  whether the carts of a train on a service look for blocks in their way
     * @param stuckTrains      what is done with a train on a service that stands with nothing to move it
     * @param stuckSeconds     how long such a train stands before it counts as stuck
     */
    public record Trains(boolean rename, String nameFormat, boolean keepChunksLoaded, ChunkSimulation chunkSimulation,
                         boolean blockCollisions, StuckTrains stuckTrains, int stuckSeconds) {
        public static final String DEFAULT_NAME_FORMAT = "<line>-<service>-<n>";
    }

    /**
     * What runs in the chunks a train keeps loaded where no player is: everything, only redstone, or
     * nothing at all. Near players the game runs everything either way.
     */
    public enum ChunkSimulation { FULL, REDSTONE, NONE }

    /** What happens to a stuck train: only named in the console, sent on, or sent on and then taken away. */
    public enum StuckTrains { REPORT, RESTART, REMOVE }

    /**
     * @param keepSpawnChunksLoaded hold the chunks of spawn signs and fleet spawn points
     * @param checkSeconds          how often fleets are checked and trains are spawned
     */
    public record Spawning(boolean keepSpawnChunksLoaded, int checkSeconds) {
    }

    /**
     * How {@code atcs station} signs treat trains.
     *
     * @param rules           stopping policies, default dwell, headway and section holding
     * @param setDestinations keep each train's TrainCarts destination at its next calling stop, so
     *                        TrainCarts path-finding routes it there
     * @param junctionPriority whether a train waits at its platform for a train about to cross the junction ahead
     * @param priority         line ids in order of precedence at junctions; lines not listed come last
     */
    public record Control(StationControl.Rules rules, boolean setDestinations, boolean junctionPriority, List<String> priority,
                          String depotDestination) {
        public Control(StationControl.Rules rules, boolean setDestinations, boolean junctionPriority, List<String> priority) {
            this(rules, setDestinations, junctionPriority, priority, "depot");
        }
    }

    /**
     * The event log in {@code data/events.log}.
     *
     * @param events    write arrivals, departures, holds and service changes
     * @param positions also write every running train's position twice a second
     * @param maxMegabytes size at which the file is rotated
     */
    public record Logging(boolean events, boolean positions, int maxMegabytes) {
    }

    public static AtcsSettings read(ConfigurationSection config) {
        List<String> warnings = new ArrayList<>();
        Reader reader = new Reader(config, warnings);

        Sound.Source category = Sound.Source.NAMES.value(
                reader.string("passenger.sounds.category", "ambient").toLowerCase(Locale.ROOT));
        if (category == null) {
            warnings.add("passenger.sounds.category: unknown category, using ambient");
            category = Sound.Source.AMBIENT;
        }
        float volume = (float) reader.decimal("passenger.sounds.volume", 0.8, 0, 10);
        float pitch = (float) reader.decimal("passenger.sounds.pitch", 1.0, 0.5, 2);
        Passenger passenger = new Passenger(
                reader.bool("passenger.enabled", true),
                reader.bool("passenger.boss-bar", true),
                reader.bool("passenger.arrival-title", true),
                reader.integer("passenger.title-fade-in-ticks", 5, 0, 200),
                reader.integer("passenger.title-stay-ticks", 50, 0, 600),
                reader.integer("passenger.title-fade-out-ticks", 15, 0, 200),
                reader.bool("passenger.chat-announcements", true),
                reader.decimal("passenger.approach-distance", 60, 0, 1000),
                reader.bool("passenger.show-passing", true),
                reader.enumeration("passenger.unassigned-trains", UnassignedTrains.TITLE, UnassignedTrains.class),
                reader.sound("passenger.sounds.arrival", "minecraft:block.note_block.chime", category, volume, pitch),
                reader.sound("passenger.sounds.departure", "", category, volume, pitch),
                reader.sound("passenger.sounds.approaching", "", category, volume, pitch));

        Boards boards = new Boards(
                reader.integer("boards.refresh-ticks", 20, 5, 1200),
                reader.decimal("boards.default-dwell-seconds", 10, 0, 600));
        Displays displays = new Displays(
                reader.bool("displays.fix-frames", true),
                reader.integer("displays.hologram.departures", 5, 1, 20),
                reader.decimal("displays.hologram.scale", 1.0, 0.25, 8),
                reader.bool("displays.hologram.see-through", false),
                reader.enumeration("displays.sign-style", SignStyle.NEW_YORK, SignStyle.class) == SignStyle.HONG_KONG,
                reader.bool("displays.board-animation", true),
                reader.bool("displays.culling.enabled", true),
                reader.decimal("displays.culling.distance", 48, 8, 256),
                reader.bool("displays.culling.line-of-sight", true));
        Timing timing = new Timing(
                reader.decimal("timing.smoothing", 0.3, 0.01, 1),
                reader.integer("timing.save-interval-minutes", 5, 1, 1440),
                reader.decimal("timing.assumed-speed", 8, 0.5, 100));
        BlueMap blueMap = new BlueMap(
                reader.bool("integrations.bluemap.enabled", true),
                reader.string("integrations.bluemap.marker-set-label", "Railway"),
                reader.bool("integrations.bluemap.show-stations", true),
                reader.bool("integrations.bluemap.show-lines", true),
                reader.bool("integrations.bluemap.show-trains", true),
                reader.integer("integrations.bluemap.train-refresh-ticks", 40, 10, 1200),
                reader.bool("integrations.bluemap.record-track-paths", true),
                reader.integer("integrations.bluemap.line-width", 5, 1, 20),
                reader.bool("integrations.bluemap.logos", true),
                reader.integer("integrations.bluemap.station-icon-size", 40, 0, 128),
                reader.integer("integrations.bluemap.minor-station-max-distance", 1500, 0, 100000),
                reader.bool("integrations.bluemap.train-icons", true));
        SignLink signLink = new SignLink(
                reader.bool("integrations.signlink.enabled", true),
                reader.integer("integrations.signlink.departures-per-station", 3, 1, 10));

        Web web = new Web(
                reader.bool("integrations.web.enabled", true),
                reader.string("integrations.web.folder", ""),
                reader.string("integrations.web.title", "Railway"),
                reader.integer("integrations.web.refresh-seconds", 3, 1, 60),
                reader.bool("integrations.web.bluemap-button", true));

        Editor editor = new Editor(
                reader.bool("integrations.editor.enabled", false),
                reader.string("integrations.editor.bind", "127.0.0.1"),
                reader.integer("integrations.editor.port", 8111, 1, 65535),
                reader.string("integrations.editor.host", ""),
                reader.integer("integrations.editor.session-minutes", 120, 1, 10080));

        StationImporter.Settings defaults = StationImporter.Settings.defaults();
        Importer importer = new Importer(new StationImporter.Settings(
                reader.strings("importer.arrival-prefixes", defaults.arrivalPrefixes()),
                reader.strings("importer.station-name-suffixes", defaults.stationNameSuffixes()),
                reader.strings("importer.id-strip-suffixes", defaults.idStripSuffixes()),
                reader.integer("importer.search-radius", defaults.searchRadius(), 1, 128),
                reader.integer("importer.vertical-tolerance", defaults.verticalTolerance(), 0, 64),
                reader.integer("importer.cluster-radius", defaults.clusterRadius(), 1, 1024)),
                reader.integer("importer.chunks-per-tick", 8, 1, 256));

        Assignment assignment = new Assignment(
                reader.bool("assignment.infer-from-route", true),
                reader.integer("assignment.min-stops", 2, 1, RouteMatcher.MAX_WINDOW));

        Trains trains = new Trains(
                reader.bool("trains.rename", true),
                reader.string("trains.name-format", Trains.DEFAULT_NAME_FORMAT),
                reader.bool("trains.keep-chunks-loaded", false),
                reader.enumeration("trains.chunk-simulation", ChunkSimulation.FULL, ChunkSimulation.class),
                reader.bool("trains.block-collisions", true),
                reader.enumeration("trains.stuck-trains", StuckTrains.REMOVE, StuckTrains.class),
                reader.integer("trains.stuck-seconds", 60, 15, 3600));
        Spawning spawning = new Spawning(
                reader.bool("spawning.keep-spawn-chunks-loaded", true),
                reader.integer("spawning.check-seconds", 5, 1, 600));

        Control control = new Control(new StationControl.Rules(
                reader.enumeration("control.unknown-trains", StationControl.Policy.STOP, StationControl.Policy.class),
                reader.enumeration("control.off-route-trains", StationControl.Policy.PASS, StationControl.Policy.class),
                reader.decimal("control.dwell-seconds", 10, 0, 3600),
                reader.decimal("control.headway-seconds", 0, 0, 3600),
                reader.bool("control.hold-for-clear-section", false),
                reader.decimal("control.max-hold-seconds", 180, 5, 3600),
                reader.bool("control.even-spacing", false),
                reader.decimal("control.even-max-hold-seconds", StationControl.EVEN_MAX_HOLD_DEFAULT, 0, 3600),
                reader.decimal("control.train-dwell-seconds", 20, 0, 3600)),
                reader.bool("control.set-destinations", false),
                reader.bool("control.junction-priority", false),
                reader.strings("control.priority", List.of()).stream().map(id -> id.strip().toLowerCase(Locale.ROOT)).toList(),
                reader.string("control.depot-destination", "depot").strip());

        Logging logging = new Logging(
                reader.bool("logging.events", true),
                reader.bool("logging.positions", false),
                reader.integer("logging.max-megabytes", 8, 1, 512));

        return new AtcsSettings(passenger, boards, displays, timing, blueMap, signLink, web, editor, importer, assignment, trains,
                spawning, control, logging, reader.bool("debug", false), List.copyOf(warnings));
    }

    private record Reader(ConfigurationSection config, List<String> warnings) {

        boolean bool(String path, boolean fallback) {
            if (config.isSet(path) && !config.isBoolean(path)) {
                warnings.add(path + ": expected true or false, using " + fallback);
                return fallback;
            }
            return config.getBoolean(path, fallback);
        }

        int integer(String path, int fallback, int min, int max) {
            if (!config.isSet(path)) {
                return fallback;
            }
            if (!config.isInt(path)) {
                warnings.add(path + ": expected a whole number, using " + fallback);
                return fallback;
            }
            int value = config.getInt(path);
            if (value < min || value > max) {
                warnings.add(path + ": must be between " + min + " and " + max + ", using " + fallback);
                return fallback;
            }
            return value;
        }

        double decimal(String path, double fallback, double min, double max) {
            if (!config.isSet(path)) {
                return fallback;
            }
            if (!config.isDouble(path) && !config.isInt(path)) {
                warnings.add(path + ": expected a number, using " + fallback);
                return fallback;
            }
            double value = config.getDouble(path);
            if (value < min || value > max) {
                warnings.add(path + ": must be between " + min + " and " + max + ", using " + fallback);
                return fallback;
            }
            return value;
        }

        String string(String path, String fallback) {
            String value = config.getString(path);
            return value == null ? fallback : value;
        }

        List<String> strings(String path, List<String> fallback) {
            return config.isList(path) ? config.getStringList(path) : fallback;
        }

        <E extends Enum<E>> E enumeration(String path, E fallback, Class<E> type) {
            String value = config.getString(path);
            if (value == null) {
                return fallback;
            }
            try {
                return Enum.valueOf(type, value.strip().toUpperCase(Locale.ROOT).replace('-', '_'));
            } catch (IllegalArgumentException exception) {
                warnings.add(path + ": unknown value '" + value + "', using " + fallback);
                return fallback;
            }
        }

        @Nullable Sound sound(String path, String fallback, Sound.Source category, float volume, float pitch) {
            String value = string(path, fallback).strip();
            if (value.isEmpty()) {
                return null;
            }
            try {
                return Sound.sound(Key.key(value.toLowerCase(Locale.ROOT)), category, volume, pitch);
            } catch (InvalidKeyException exception) {
                warnings.add(path + ": '" + value + "' is not a valid sound key; sound disabled");
                return null;
            }
        }
    }
}
