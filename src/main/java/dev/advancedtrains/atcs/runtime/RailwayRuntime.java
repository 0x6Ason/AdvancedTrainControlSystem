package dev.advancedtrains.atcs.runtime;

import dev.advancedtrains.atcs.api.NextStop;
import dev.advancedtrains.atcs.api.TrainApi;
import dev.advancedtrains.atcs.board.BoardService;
import dev.advancedtrains.atcs.display.DisplayService;
import dev.advancedtrains.atcs.board.SignLinkPublisher;
import dev.advancedtrains.atcs.config.AtcsSettings;
import dev.advancedtrains.atcs.config.Messages;
import dev.advancedtrains.atcs.control.BlockControl;
import dev.advancedtrains.atcs.control.JunctionControl;
import dev.advancedtrains.atcs.control.Heading;
import dev.advancedtrains.atcs.operation.Estimator;
import dev.advancedtrains.atcs.control.StationControl;
import dev.advancedtrains.atcs.control.StopOptions;
import dev.advancedtrains.atcs.control.SwitchRules;
import dev.advancedtrains.atcs.map.MapLayer;
import dev.advancedtrains.atcs.map.StationLocator;
import dev.advancedtrains.atcs.network.BlockPos;
import dev.advancedtrains.atcs.network.Board;
import dev.advancedtrains.atcs.network.Fleet;
import dev.advancedtrains.atcs.network.Line;
import dev.advancedtrains.atcs.network.Network;
import dev.advancedtrains.atcs.network.NetworkLint;
import dev.advancedtrains.atcs.network.NetworkStore;
import dev.advancedtrains.atcs.network.Platform;
import dev.advancedtrains.atcs.network.PlatformRef;
import dev.advancedtrains.atcs.network.Service;
import dev.advancedtrains.atcs.network.ServiceKey;
import dev.advancedtrains.atcs.network.Station;
import dev.advancedtrains.atcs.network.Stop;
import dev.advancedtrains.atcs.operation.Departures;
import dev.advancedtrains.atcs.operation.ConsistentEstimates;
import dev.advancedtrains.atcs.operation.Estimator;
import dev.advancedtrains.atcs.operation.EtaCalculator;
import dev.advancedtrains.atcs.operation.EtaContext;
import dev.advancedtrains.atcs.operation.EtaSamples;
import dev.advancedtrains.atcs.operation.JourneyEvent;
import dev.advancedtrains.atcs.operation.JourneyPhase;
import dev.advancedtrains.atcs.operation.JourneySnapshot;
import dev.advancedtrains.atcs.operation.JourneyTracker;
import dev.advancedtrains.atcs.operation.RouteMatcher;
import dev.advancedtrains.atcs.operation.RouteMeasure;
import dev.advancedtrains.atcs.operation.ServiceResolver;
import dev.advancedtrains.atcs.operation.StopObservation;
import dev.advancedtrains.atcs.operation.RailGraph;
import dev.advancedtrains.atcs.operation.TrackPaths;
import dev.advancedtrains.atcs.operation.TrainInfo;
import dev.advancedtrains.atcs.operation.TrainView;
import dev.advancedtrains.atcs.operation.TravelTimes;
import dev.advancedtrains.atcs.operation.TripLog;
import dev.advancedtrains.atcs.passenger.PassengerDisplay;
import dev.advancedtrains.atcs.util.Files2;
import dev.advancedtrains.atcs.web.WebModel;
import dev.advancedtrains.atcs.web.WebSite;
import org.bukkit.Location;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.IntUnaryOperator;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;

/**
 * Runs the railway: turns platform signals into journeys, keeps passenger displays, boards and maps
 * up to date, and persists learned timings. Main thread only.
 */
public final class RailwayRuntime implements TrainApi {
    /** After a pause no longer than this the time a train takes to its next stop is still a measurement. */
    private static final Duration TIMED_GAP = Duration.ofSeconds(30);
    private static final Duration JOURNEY_EXPIRY = Duration.ofMinutes(30);

    private final Plugin plugin;
    private final Logger logger;
    private final NetworkStore store;
    private final TrainSource trains;
    private final @Nullable TrainSpawner spawner;
    private static final int WEB_DEPARTURES = 4;
    private final ChunkKeeper chunkKeeper;
    private final IndicatorService indicators;
    private final FleetManager fleets = new FleetManager();
    private final Map<ServiceKey, String> lastSpawnProblem = new HashMap<>();
    private final Clock clock;
    private final Path timingsFile;
    private final Path pathsFile;
    private final Path tripsFile;
    private final Path samplesFile;
    private final Path layoutFile;
    private final Path dispatchFile;
    /** Saved diagram cells by station id, from data/map-layout.yml; null until read. */
    private @Nullable Map<String, Object> savedLayout;
    private final EtaSamples samples = new EtaSamples();
    private final EventLog eventLog;
    private int tick;
    private final JourneyTracker tracker = new JourneyTracker();
    private final StationControl control = new StationControl();
    private final BlockControl blocks = new BlockControl();
    /** Switch signs in loaded chunks, by position, and the directions a dispatcher set by hand. */
    private final Map<BlockPos, SwitchRules> switchSigns = new LinkedHashMap<>();
    private final Map<BlockPos, SwitchOverride> switchOverrides = new HashMap<>();

    /** A direction set by hand at a switch sign, until a moment. */
    public record SwitchOverride(Heading heading, Instant until, String by) {
    }
    /** How far other trains are, for station control: the plain estimator, so a standing train's own wait is not counted. */
    private final StationControl.Lookahead lookahead = new StationControl.Lookahead() {
        @Override
        public OptionalDouble untilNextStation(JourneySnapshot journey) {
            return RailwayRuntime.this.untilNextStation(journey, clock.instant());
        }

        @Override
        public OptionalDouble untilArrivalAt(JourneySnapshot journey, PlatformRef platform) {
            Service service = journey.service() == null ? null : store.network().service(journey.service()).orElse(null);
            if (service == null) {
                return OptionalDouble.empty();
            }
            int target = Departures.targetIndex(journey, service, platform.stationId());
            if (target < 0) {
                return OptionalDouble.empty();
            }
            if (journey.phase() == JourneyPhase.AT_STOP && journey.lastIndex() == target) {
                return OptionalDouble.of(0);
            }
            return eta.secondsUntil(journey, service, target, clock.instant());
        }

        @Override
        public List<StationControl.Visit> visitsAhead(JourneySnapshot journey, int count) {
            return RailwayRuntime.this.visitsAhead(journey, count, clock.instant());
        }

        @Override
        public List<StationControl.Visit> route(ServiceKey service, int index, int count) {
            return RailwayRuntime.this.routeFrom(service, index, count);
        }
    };

    /**
     * The stations a train reaches next on its service, timed from now by the estimator: a
     * standing train starts with the station it stands at, leaving when its dwell is up.
     */
    private List<StationControl.Visit> visitsAhead(JourneySnapshot journey, int count, Instant now) {
        Service service = journey.service() == null ? null : store.network().service(journey.service()).orElse(null);
        if (service == null || journey.phase() == JourneyPhase.COMPLETED || journey.phase() == JourneyPhase.IDLE) {
            return List.of();
        }
        boolean standing = journey.phase() == JourneyPhase.AT_STOP && journey.lastIndex() >= 0;
        int start = standing ? journey.lastIndex() : service.nextIndex(journey.lastIndex());
        List<StationControl.Visit> visits = new ArrayList<>();
        int index = start;
        while (index >= 0 && visits.size() < count) {
            Stop stop = service.stop(index);
            double arrive;
            double leave;
            if (standing && index == journey.lastIndex()) {
                arrive = 0;
                double stood = journey.arrivedAt() == null ? 0 : Duration.between(journey.arrivedAt(), now).toMillis() / 1000.0;
                leave = Math.max(1, eta.dwell(service, index) - stood);
            } else {
                OptionalDouble until = eta.secondsUntil(journey, service, index, now);
                if (until.isEmpty()) {
                    break;
                }
                arrive = until.getAsDouble();
                leave = arrive + (stop.stops() ? eta.dwell(service, index) : 0);
            }
            visits.add(new StationControl.Visit(stop.stationId(), platformOf(service, index), stop.stops(), arrive, leave));
            index = service.nextIndex(index);
            if (index == start) {
                break;
            }
        }
        return visits;
    }

    /**
     * The stations a train of the service reaches after leaving stop {@code index}, timed from its
     * departure with learned run and dwell times (track length at the usual speed where nothing is
     * learned). Leaving its last stop, a train runs on as the service it continues as.
     */
    private List<StationControl.Visit> routeFrom(ServiceKey key, int index, int count) {
        Network network = store.network();
        Service service = network.service(key).orElse(null);
        if (service == null || index < 0 || index >= service.size()) {
            return List.of();
        }
        if (service.nextIndex(index) < 0 && service.continuesAs() != null) {
            Service next = network.service(service.continuesAs()).orElse(null);
            int at = -1;
            for (int candidate = 0; next != null && candidate < next.size(); candidate++) {
                if (next.stop(candidate).stationId().equals(service.stop(index).stationId())) {
                    at = candidate;
                    break;
                }
            }
            if (next == null || at < 0) {
                return List.of();
            }
            service = next;
            index = at;
        }
        List<StationControl.Visit> visits = new ArrayList<>();
        double clock = 0;
        int from = index;
        while (visits.size() < count) {
            int to = service.nextIndex(from);
            if (to < 0 || to == index) {
                break;
            }
            OptionalDouble run = times.segmentSeconds(service, from);
            if (run.isEmpty()) {
                run = priors.segmentSeconds(service, from);
            }
            if (run.isEmpty()) {
                break;
            }
            clock += run.getAsDouble();
            Stop stop = service.stop(to);
            double arrive = clock;
            if (stop.stops()) {
                clock += eta.dwell(service, to);
            }
            visits.add(new StationControl.Visit(stop.stationId(), platformOf(service, to), stop.stops(), arrive, clock));
            from = to;
        }
        return visits;
    }

    /** The platform a service uses at a stop: the one it names, else the one its trains were last seen at. */
    private @Nullable String platformOf(Service service, int index) {
        String named = service.stop(index).platformId();
        return named != null ? named : times.usualPlatform(service, index).orElse(null);
    }
    /** The hold reason last logged per train, so debug output shows changes only. */
    private final Map<String, String> holdReasons = new HashMap<>();
    /** Short turns a dispatcher ordered: the station at which each train turns back. */
    private final Map<String, String> shortTurns = new HashMap<>();
    /** The TrainCarts destination a train had before it was sent to the depot, to give back. */
    private final Map<String, String> destinationsBeforeDepot = new HashMap<>();
    /** Platforms a switch sent a train to while free, kept for it until it arrives or the time passes. */
    private final Map<PlatformRef, Reservation> reservations = new HashMap<>();
    private record Reservation(String train, Instant until) {
    }
    private static final Duration RESERVATION = Duration.ofMinutes(3);
    /** The track each train was given at its next station, where that stop names several. */
    private final Map<String, PlatformRef> givenTracks = new HashMap<>();
    /** When each track was last given (a running count), so tracks with no free one are taken in turn. */
    private final Map<PlatformRef, Long> lastGiven = new HashMap<>();
    private long tracksGiven;
    /** Which of several free tracks a train is given: one of so many, at random. */
    private IntUnaryOperator choice = free -> ThreadLocalRandom.current().nextInt(free);
    /** Where each loaded train is and how fast it moves, refreshed every second. */
    private record TrainState(String world, double x, double y, double z, double speed, Instant at, @Nullable Instant standingSince) {
    }

    private static final double STANDING_SPEED = 0.02;
    private static final Duration STANDING_AFTER = Duration.ofSeconds(2);
    /** A train on a service standing this long at an ATCS sign with nothing to move it is sent on. */
    private static final Duration STRANDED_AFTER = Duration.ofSeconds(30);
    /** A train on a service standing this long, held by no dispatcher, is reported as stuck. */
    private static final Duration LONG_STAND = Duration.ofMinutes(5);
    /** How many long-standing trains one report names. */
    private static final int LONG_STANDS_NAMED = 5;
    /** The stand last reported per train (when it began), so each one is logged once. */
    private final Map<String, Instant> longStandsReported = new HashMap<>();
    /** Where and when a stuck train was sent on, until it gets going or is taken away. */
    private record SentOn(String world, double x, double y, double z, Instant at) {
        /** Still where it was sent on: it did not get going. */
        boolean near(TrainState state) {
            double dx = state.x() - x;
            double dy = state.y() - y;
            double dz = state.z() - z;
            return world.equals(state.world()) && dx * dx + dy * dy + dz * dz <= GOT_GOING_BLOCKS * GOT_GOING_BLOCKS;
        }
    }

    /** A stuck train this far from where it was sent on has got going. */
    private static final double GOT_GOING_BLOCKS = 8;
    private final Map<String, SentOn> sentOn = new HashMap<>();
    /** True while a fleet spawns a train, whose chunks are kept loaded from its first tick. */
    private boolean spawningForFleet;
    /** True between {@link #start} and {@link #stop}; holds in TrainCarts' queues end when it is false. */
    private volatile boolean running;
    private static final Duration STATE_FRESH = Duration.ofSeconds(5);
    private final Map<String, TrainState> trainStates = new HashMap<>();
    /** What the estimator may know beyond learned times; see {@link EtaContext}. */
    private final EtaContext context = new EtaContext() {
        @Override
        public OptionalDouble segmentProgress(String trainId, Service service, int fromIndex) {
            TrainState state = trainStates.get(trainId);
            if (state == null || Duration.between(state.at(), clock.instant()).compareTo(STATE_FRESH) > 0) {
                return OptionalDouble.empty();
            }
            return paths.progress(service, fromIndex, state.world(), state.x(), state.y(), state.z());
        }

        @Override
        public boolean standing(String trainId) {
            TrainState state = trainStates.get(trainId);
            return state != null && state.standingSince() != null
                    && Duration.between(state.standingSince(), clock.instant()).compareTo(STANDING_AFTER) >= 0;
        }

        @Override
        public OptionalDouble remainingStop(String trainId, Instant now) {
            OptionalDouble remaining = control.remainingStop(trainId, tracker.snapshots(), now, lookahead);
            if (remaining.isPresent() && settings.control().junctionPriority() && remaining.getAsDouble() < 5
                    && junctionReason(trainId).isPresent()) {
                return OptionalDouble.of(5);
            }
            return remaining;
        }

        @Override
        public @Nullable String holdReason(String trainId) {
            String reason = holdReasons.get(trainId);
            return reason == null || reason.isEmpty() ? null : reason;
        }
    };
    private @Nullable ConsistentEstimates estimates;
    private @Nullable Instant estimatesAt;
    /** Blocks per second trains usually manage, from learned segments with recorded track; refreshed now and then. */
    private double typicalSpeed;
    private @Nullable Instant typicalSpeedAt;
    /** A guess for a segment nobody has learned: its track length at the usual speed. */
    private final EtaCalculator.Priors priors = (service, fromIndex) -> {
        OptionalDouble blocks = measure().segmentBlocks(service, fromIndex);
        if (blocks.isEmpty() || blocks.getAsDouble() <= 0) {
            return OptionalDouble.empty();
        }
        return OptionalDouble.of(blocks.getAsDouble() / typicalSpeed());
    };

    /** Blocks per second over every learned segment with a known length, else the configured assumption. */
    double typicalSpeed() {
        Instant now = clock.instant();
        if (typicalSpeedAt != null && Duration.between(typicalSpeedAt, now).toSeconds() < 60) {
            return typicalSpeed;
        }
        double blocks = 0;
        double seconds = 0;
        RouteMeasure lengths = measure();
        for (Service service : store.network().services()) {
            for (int index = 0; index < service.size(); index++) {
                OptionalDouble own = times.ownSegmentSeconds(service, index);
                OptionalDouble length = own.isPresent() && own.getAsDouble() > 0 ? lengths.segmentBlocks(service, index) : OptionalDouble.empty();
                if (length.isPresent() && length.getAsDouble() > 0) {
                    blocks += length.getAsDouble();
                    seconds += own.getAsDouble();
                }
            }
        }
        typicalSpeed = seconds > 0 && blocks > 0 ? Math.max(0.5, blocks / seconds) : settings.timing().assumedSpeed();
        typicalSpeedAt = now;
        return typicalSpeed;
    }

    /** Seconds until a running train reaches the next station on its service, pass stops included. */
    private OptionalDouble untilNextStation(JourneySnapshot journey, Instant now) {
        Service service = journey.service() == null ? null : store.network().service(journey.service()).orElse(null);
        if (service == null) {
            return OptionalDouble.empty();
        }
        int next = journey.phase() == JourneyPhase.COMPLETED ? -1 : service.nextIndex(journey.lastIndex());
        return next < 0 ? OptionalDouble.empty() : eta.secondsUntil(journey, service, next, now);
    }

    /** The estimator every display asks at this moment: all trains projected together, rebuilt as time moves on. */
    private Estimator estimator(Instant now) {
        if (estimates == null || estimatesAt == null || Duration.between(estimatesAt, now).toMillis() > 400) {
            estimates = ConsistentEstimates.compute(tracker.snapshots(), store.network(), eta, now);
            estimatesAt = now;
        }
        return estimates;
    }
    private final TrackPaths paths = new TrackPaths();
    private final TripLog trips = new TripLog();
    private final BoardService boards;
    private @Nullable DisplayService displays;
    private final Map<String, Set<BlockPos>> observedTriggers = new HashMap<>();
    private final List<BukkitTask> tasks = new ArrayList<>();
    /** Writes learned data in order, off the server thread; drained before the final save. */
    private final ExecutorService writer = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "ATCS data writer");
        thread.setDaemon(true);
        return thread;
    });
    private final TravelTimes times;
    private final PassengerDisplay display;
    private final ServiceRecorder recorder;
    private AtcsSettings settings;
    private Messages messages;
    private EtaCalculator eta;
    private @Nullable MapLayer map;
    private @Nullable SignLinkPublisher signLink;
    /** Whose turn it is on the boards: a tick of the refresh time. */
    private int boardTurn;
    private boolean mapDirty = true;
    private @Nullable WebSite web;
    private boolean webDirty = true;
    private int webWrites;
    private int drawnPathsVersion = -1;
    /** The railway as a graph, rebuilt when the recorded paths or the network change. */
    private RailGraph graph = RailGraph.empty();
    private int graphPathsVersion = -1;
    private @Nullable Network graphNetwork;
    private boolean debug;
    private Map<BlockPos, ServiceKey> knownSpawnSigns;
    /** Consecutive visits to stations a train's inferred service does not list. */
    private final Map<String, Integer> offRouteVisits = new HashMap<>();

    public RailwayRuntime(
            Plugin plugin,
            NetworkStore store,
            TrainSource trains,
            @Nullable TrainSpawner spawner,
            IndicatorService.Output indicatorOutput,
            AtcsSettings settings,
            Messages messages,
            Clock clock) {
        this.plugin = plugin;
        this.logger = plugin.getLogger();
        this.store = store;
        this.trains = trains;
        this.spawner = spawner;
        this.chunkKeeper = new ChunkKeeper(plugin);
        this.indicators = new IndicatorService(indicatorOutput);
        this.clock = clock;
        this.settings = settings;
        this.messages = messages;
        this.debug = settings.debug();
        Path data = plugin.getDataFolder().toPath().resolve("data");
        this.timingsFile = data.resolve("timings.yml");
        this.pathsFile = data.resolve("track-paths.yml");
        this.tripsFile = data.resolve("trips.yml");
        this.samplesFile = data.resolve("eta-samples.yml");
        this.layoutFile = data.resolve("map-layout.yml");
        this.dispatchFile = data.resolve("dispatch-state.yml");
        this.eventLog = new EventLog(data.resolve("events.log"), settings.logging().maxMegabytes() * 1024L * 1024L,
                writer, logger, settings.logging().events(), settings.logging().positions());
        this.times = new TravelTimes(settings.timing().smoothing());
        this.times.setMeasure(measure());
        this.times.setAssumedDwell(settings.boards().defaultDwellSeconds());
        this.eta = new EtaCalculator(times, settings.boards().defaultDwellSeconds(), context, priors);
        this.display = new PassengerDisplay(settings.passenger(), messages);
        this.boards = new BoardService(logger);
        this.recorder = new ServiceRecorder(store::network);
        this.knownSpawnSigns = store.network().spawnSigns();
        store.addListener(network -> {
            mapDirty = true;
            webDirty = true;
            boards.invalidate();
            if (displays != null) {
                displays.networkChanged();
            }
            List<JourneyEvent> relocated = tracker.relocate(network, clock.instant());
            if (debug && !relocated.isEmpty()) {
                logger.info("[debug] network changed -> " + relocated);
            }
            assignFromNewSpawnSigns(network);
            refreshHeldChunks(network);
            bindOutputs(network);
        });
    }

    /** The lamps and levers bound by command: those in the network and no others. */
    private void bindOutputs(Network network) {
        for (BlockPos block : indicators.blocks()) {
            if (!network.outputs().containsKey(block)) {
                indicators.unregisterBlock(block);
            }
        }
        network.outputs().forEach((block, output) -> indicators.registerBlock(block, output.rule()));
    }

    /** The displays in the world (map pictures and holograms), refreshed with the boards. */
    public void setDisplays(@Nullable DisplayService displayService) {
        this.displays = displayService;
    }

    public void start(@Nullable MapLayer mapLayer, @Nullable SignLinkPublisher signLinkPublisher,
                      @Nullable WebSite webSite) {
        loadData();
        loadDispatchState();
        this.map = mapLayer;
        this.signLink = signLinkPublisher;
        this.web = webSite;
        webDirty = true;
        mapDirty = true;
        refreshHeldChunks(store.network());
        bindOutputs(store.network());
        running = true;
        schedule();
    }

    public void stop() {
        running = false;
        tasks.forEach(BukkitTask::cancel);
        tasks.clear();
        display.clear();
        indicators.shutdown();
        eventLog.close();
        chunkKeeper.release();
        if (map != null) {
            map.close();
            map = null;
        }
        if (signLink != null) {
            signLink.clear();
            signLink = null;
        }
        if (web != null) {
            web.close();
            web = null;
        }
        writer.shutdown();
        try {
            if (!writer.awaitTermination(10, TimeUnit.SECONDS)) {
                logger.warning("Learned data was still being written at shutdown");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
        saveData(false);
        saveDispatchState();
    }

    /** Applies new settings and messages after {@code /atcs reload}. */
    public void reconfigure(AtcsSettings newSettings, Messages newMessages, @Nullable MapLayer mapLayer,
                            @Nullable SignLinkPublisher signLinkPublisher, @Nullable WebSite webSite) {
        tasks.forEach(BukkitTask::cancel);
        tasks.clear();
        if (map != null) {
            map.close();
        }
        if (signLink != null) {
            signLink.clear();
        }
        settings = newSettings;
        messages = newMessages;
        debug = newSettings.debug();
        eventLog.configure(newSettings.logging().events(), newSettings.logging().positions());
        times.setSmoothing(newSettings.timing().smoothing());
        times.setAssumedDwell(newSettings.boards().defaultDwellSeconds());
        typicalSpeedAt = null;
        eta = new EtaCalculator(times, newSettings.boards().defaultDwellSeconds(), context, priors);
        estimates = null;
        display.configure(newSettings.passenger(), newMessages);
        boards.invalidate();
        if (displays != null) {
            displays.reconfigure(newSettings.displays());
        }
        map = mapLayer;
        signLink = signLinkPublisher;
        if (web != null) {
            web.close();
        }
        web = webSite;
        webDirty = true;
        mapDirty = true;
        schedule();
    }

    private void schedule() {
        tasks.add(plugin.getServer().getScheduler().runTaskTimer(plugin, this::checkApproaches, 10L, 10L));
        tasks.add(plugin.getServer().getScheduler().runTaskTimer(plugin, this::refreshPassengers, 20L, 20L));
        tasks.add(plugin.getServer().getScheduler().runTaskTimer(plugin, this::refreshBoards, 1L, 1L));
        long mapTicks = settings.blueMap().trainRefreshTicks();
        tasks.add(plugin.getServer().getScheduler().runTaskTimer(plugin, this::refreshMap, 40L, mapTicks));
        long saveTicks = settings.timing().saveIntervalMinutes() * 60L * 20L;
        tasks.add(plugin.getServer().getScheduler().runTaskTimer(plugin, () -> saveData(true), saveTicks, saveTicks));
        tasks.add(plugin.getServer().getScheduler().runTaskTimer(plugin, this::expireJourneys, 1200L, 1200L));
        long fleetTicks = settings.spawning().checkSeconds() * 20L;
        tasks.add(plugin.getServer().getScheduler().runTaskTimer(plugin, this::fleetTick, 60L, fleetTicks));
        if (!settings.trains().blockCollisions()) {
            tasks.add(plugin.getServer().getScheduler().runTaskTimer(plugin, this::watchRails, 1L, 1L));
        }
        if (web != null) {
            long webTicks = settings.web().refreshSeconds() * 20L;
            tasks.add(plugin.getServer().getScheduler().runTaskTimer(plugin, this::refreshWeb, 40L, webTicks));
        }
    }

    /**
     * Keeps every fleet at strength, holds spawn chunks, and keeps trains' chunks loaded as
     * configured. Runs every {@code spawning.check-seconds}.
     */
    private void fleetTick() {
        Network network = store.network();
        refreshHeldChunks(network);
        for (TrainHandle train : trains.loadedTrains()) {
            if (!train.keepsChunksLoaded() && keepsChunksLoaded(train.info(), network)) {
                train.keepChunksLoaded(true);
            }
            lighten(train, network);
        }
        for (TrainSource.Relaunch relaunch : trains.relaunchStranded(this::hasService, train -> standingAtLeast(train, STRANDED_AFTER))) {
            relaunched(relaunch.train(), "stood with nothing to move it; " + relaunch.how().describe());
        }
        restartStuckTrains(network);
        reportLongStands(network);
        if (spawner == null) {
            return;
        }
        Map<ServiceKey, Integer> counts = new HashMap<>();
        for (TrainInfo info : trains.allTrains()) {
            ServiceResolver.resolve(info, network).ifPresent(key -> counts.merge(key, 1, Integer::sum));
        }
        Instant now = clock.instant();
        for (Service service : fleets.due(network, counts, now, java.time.LocalTime.now(java.time.ZoneId.systemDefault()))) {
            Fleet fleet = Objects.requireNonNull(service.fleet());
            fleets.attempted(service.key(), now);
            TrainSpawner.Result result;
            spawningForFleet = true;
            try {
                result = spawner.spawn(fleet.spawn(), fleet.direction(), fleet.train());
            } finally {
                spawningForFleet = false;
            }
            if (!result.succeeded()) {
                if (result.busy()) {
                    // A train on the spawn track moves on in seconds: try again at the next check, not a whole interval later.
                    fleets.forget(service.key());
                }
                if (!result.problem().equals(lastSpawnProblem.put(service.key(), result.problem()))) {
                    logger.warning("Could not spawn a train for " + service.key() + ": " + result.problem());
                }
                continue;
            }
            lastSpawnProblem.remove(service.key());
            TrainHandle train = Objects.requireNonNull(result.train());
            assign(train, service.key());
            logger.info("Spawned " + train.name() + " for " + service.key() + " ("
                    + (FleetManager.count(network, service, counts) + 1) + " of " + fleet.trains() + ")");
        }
    }

    /**
     * Stables a fleet train that has reached the end of its trip (or the start of its loop) while
     * its service has more trains running than the time of day asks for: it is taken out of the
     * world, nobody aboard. Returns whether the train is gone.
     */
    private boolean stable(TrainHandle train, JourneyEvent.Arrived arrived, Network network) {
        Service service = network.service(arrived.service()).orElse(null);
        if (service == null || service.fleet() == null || spawner == null || !train.riders().isEmpty()) {
            return false;
        }
        boolean endOfTrip = service.circular() ? arrived.stopIndex() == 0 : service.isTerminus(arrived.stopIndex());
        if (!endOfTrip) {
            return false;
        }
        int running = 0;
        java.util.Set<ServiceKey> counted = FleetManager.members(network, service);
        for (JourneySnapshot journey : tracker.snapshots()) {
            if (journey.service() != null && counted.contains(journey.service()) && journey.phase() != JourneyPhase.COMPLETED) {
                running++;
            }
        }
        java.time.LocalTime timeOfDay = java.time.LocalTime.now(java.time.ZoneId.systemDefault());
        if (!FleetManager.surplus(service, running, timeOfDay)) {
            return false;
        }
        String name = train.name();
        if (!spawner.destroy(train)) {
            return false;
        }
        logger.info("Stabled " + name + ": " + service.key() + " keeps " + service.fleet().target(timeOfDay) + " train(s) at "
                + timeOfDay.withSecond(0).withNano(0) + ", " + (running - 1) + " still running");
        return true;
    }

    /**
     * Holds the chunks of spawn signs and fleet spawn points, when switched on; and, with
     * keep-chunks-loaded on for trains, the chunks of trains on a service that are not loaded.
     * TrainCarts loads a stored train again only while it moves when it keeps chunks loaded only
     * when moving, so after a restart a train that stood at a station would wait for a player
     * to come by; loading its chunks brings it back, and it is stopped afresh on its sign.
     */
    private void refreshHeldChunks(Network network) {
        List<BlockPos> positions = new ArrayList<>();
        if (settings.spawning().keepSpawnChunksLoaded()) {
            positions.addAll(network.spawnSigns().keySet());
            for (Service service : network.services()) {
                if (service.fleet() != null) {
                    positions.add(service.fleet().spawn());
                }
            }
        }
        Set<String> loaded = new HashSet<>();
        for (TrainHandle train : trains.loadedTrains()) {
            loaded.add(train.name());
        }
        for (TrainInfo info : trains.allTrains()) {
            if (!loaded.contains(info.name()) && keepsChunksLoaded(info, network)) {
                positions.addAll(trains.storedChunks(info.name()));
            }
        }
        chunkKeeper.keep(positions);
    }

    /**
     * Whether a train on a service keeps its chunks loaded: every one with keep-chunks-loaded on,
     * and a train of a fleet always. A fleet counts every train of its service, loaded or not, so
     * a fleet train frozen in chunks nobody holds would keep a replacement from ever being sent.
     */
    private boolean keepsChunksLoaded(TrainInfo info, Network network) {
        Optional<ServiceKey> service = ServiceResolver.resolve(info, network);
        if (service.isEmpty()) {
            return false;
        }
        return settings.trains().keepChunksLoaded()
                || network.service(service.get()).map(found -> found.fleet() != null).orElse(false);
    }

    /**
     * Leaves out what a train on a service does not need, as configured: looking for blocks in the
     * way while it is on its rails, and running everything in the chunks it keeps loaded.
     */
    private void lighten(TrainHandle train, Network network) {
        AtcsSettings.Trains rules = settings.trains();
        boolean less = rules.chunkSimulation() != AtcsSettings.ChunkSimulation.FULL;
        if (rules.blockCollisions() && !less || ServiceResolver.resolve(train.info(), network).isEmpty()) {
            return;
        }
        if (!rules.blockCollisions()) {
            train.blockCollisions(train.derailed());
        }
        if (less) {
            train.simulateChunks(rules.chunkSimulation());
        }
    }

    /**
     * A train that left its rails has to land on something: its carts look for blocks again. Looked
     * at every tick, because a cart that has sunk into the ground by then falls through it.
     */
    private void watchRails() {
        for (TrainHandle train : trains.loadedTrains()) {
            if (train.derailed() && ServiceResolver.resolve(train.info(), store.network()).isPresent()) {
                train.blockCollisions(true);
            }
        }
    }

    /**
     * Sends on the trains of a service that stand with nothing to move them, as a stop that never
     * launched them, a plugin reload or a derailment can leave them: such a train never moves
     * again by itself, and the trains behind it wait behind it or run through it. One that still
     * stands where it was sent on a while later is taken out of the world, with nobody aboard,
     * when stuck-trains says remove, so a fleet sends a new one.
     */
    private void restartStuckTrains(Network network) {
        AtcsSettings.Trains rules = settings.trains();
        if (rules.stuckTrains() == AtcsSettings.StuckTrains.REPORT) {
            return;
        }
        Duration after = Duration.ofSeconds(rules.stuckSeconds());
        Instant now = clock.instant();
        List<String> launched = new ArrayList<>();
        List<String> removed = new ArrayList<>();
        for (TrainHandle train : trains.loadedTrains()) {
            String name = train.name();
            TrainState state = trainStates.get(name);
            if (state == null) {
                continue;
            }
            SentOn earlier = sentOn.get(name);
            if (earlier != null && !earlier.near(state)) {
                // It got going; a later stand is a new one.
                sentOn.remove(name);
                earlier = null;
            }
            if (!standingAtLeast(name, after) || control.manualHold(name).isPresent()
                    || ServiceResolver.resolve(train.info(), network).isEmpty() || !train.stuck()) {
                continue;
            }
            String where = name + " at " + Math.round(state.x()) + " " + Math.round(state.y()) + " " + Math.round(state.z());
            if (earlier == null) {
                train.sendOn();
                sentOn.put(name, new SentOn(state.world(), state.x(), state.y(), state.z(), now));
                launched.add(where);
                continue;
            }
            if (Duration.between(earlier.at(), now).compareTo(after) < 0) {
                continue;
            }
            if (rules.stuckTrains() == AtcsSettings.StuckTrains.REMOVE && train.riders().isEmpty()
                    && spawner != null && spawner.destroy(train)) {
                removed.add(where);
                continue;
            }
            // Kept (someone is aboard, or only restarts are wanted): tried again now and then.
            train.sendOn();
            sentOn.put(name, new SentOn(earlier.world(), earlier.x(), earlier.y(), earlier.z(), now));
        }
        sentOn.keySet().retainAll(trainStates.keySet());
        if (!launched.isEmpty()) {
            logger.info("Launched " + count(launched.size()) + " that stood " + after.toSeconds() + " s with nothing to move "
                    + (launched.size() == 1 ? "it" : "them") + ": " + firstFew(launched));
        }
        if (!removed.isEmpty()) {
            logger.warning("Removed " + count(removed.size()) + " that launching did not get going: " + firstFew(removed));
        }
    }

    private static String count(int trains) {
        return trains == 1 ? "a train" : trains + " trains";
    }

    /** The first few of a list for the console, and how many more. */
    private static String firstFew(List<String> items) {
        int shown = Math.min(items.size(), LONG_STANDS_NAMED);
        return String.join("; ", items.subList(0, shown)) + (items.size() > shown ? "; and " + (items.size() - shown) + " more" : "");
    }

    /**
     * Logs, once per stand, a train on a service that has stood still for a long while although no
     * dispatcher holds it, with what TrainCarts has queued for it: such a train is stuck, and the
     * trains behind it with it. A few are named each time; the rest are counted.
     */
    private void reportLongStands(Network network) {
        Instant now = clock.instant();
        List<String> named = new ArrayList<>();
        int more = 0;
        for (TrainHandle train : trains.loadedTrains()) {
            TrainState state = trainStates.get(train.name());
            Instant since = state == null ? null : state.standingSince();
            if (since == null || Duration.between(since, now).compareTo(LONG_STAND) < 0 || since.equals(longStandsReported.get(train.name()))
                    || control.manualHold(train.name()).isPresent() || ServiceResolver.resolve(train.info(), network).isEmpty()) {
                continue;
            }
            longStandsReported.put(train.name(), since);
            if (named.size() < LONG_STANDS_NAMED) {
                named.add(train.name() + " at " + Math.round(state.x()) + " " + Math.round(state.y()) + " " + Math.round(state.z())
                        + " (" + train.activity() + ")");
            } else {
                more++;
            }
        }
        longStandsReported.keySet().retainAll(trainStates.keySet());
        if (!named.isEmpty()) {
            logger.warning("Standing still for " + LONG_STAND.toMinutes() + " minutes or more, with no dispatcher holding them: "
                    + String.join("; ", named) + (more > 0 ? "; and " + more + " more" : "")
                    + ". Trains behind them may be stuck too; /atcs train info <train> shows more");
        }
    }

    /** Whether the train runs a service of the network, by its tags, match rules or route. */
    public boolean hasService(TrainHandle train) {
        return ServiceResolver.resolve(train.info(), store.network()).isPresent();
    }

    /** Whether the train has been standing (as the position samples see it) at least this long. */
    public boolean standingAtLeast(String trainName, Duration duration) {
        TrainState state = trainStates.get(trainName);
        return state != null && state.standingSince() != null
                && Duration.between(state.standingSince(), clock.instant()).compareTo(duration) >= 0;
    }

    /** A standing train was sent on again: {@code why} says what it was and what was done. */
    public void relaunched(String trainName, String why) {
        logger.info(trainName + " " + why);
    }

    /** Sends every stranded train on, whatever its standing time: used when ATCS starts. */
    public int relaunchStranded() {
        List<TrainSource.Relaunch> relaunches = trains.relaunchStranded(this::hasService, name -> true);
        for (TrainSource.Relaunch relaunch : relaunches) {
            relaunched(relaunch.train(), "stood with nothing to move it when ATCS started; " + relaunch.how().describe());
        }
        return relaunches.size();
    }

    /** How long the train has stood still, as the position samples see it; empty while it moves. */
    public Optional<Duration> standingFor(String trainName) {
        TrainState state = trainStates.get(trainName);
        return state == null || state.standingSince() == null ? Optional.empty()
                : Optional.of(Duration.between(state.standingSince(), clock.instant()));
    }

    /** True between start and stop. A hold in TrainCarts' queue ends as soon as this is false. */
    public boolean running() {
        return running;
    }

    /** Positions of ATCS stop and station signs seen so far, per station. */
    public Map<String, Set<BlockPos>> observedTriggers() {
        Map<String, Set<BlockPos>> copy = new HashMap<>();
        observedTriggers.forEach((station, positions) -> copy.put(station, Set.copyOf(positions)));
        return copy;
    }

    /** The {@code atcs indicator} signs currently loaded. */
    public IndicatorService indicators() {
        return indicators;
    }

    public int heldChunks() {
        return chunkKeeper.heldChunks();
    }

    /** Names the train after its service and keeps its chunks loaded, as configured. */
    private void settle(TrainHandle train, ServiceKey key) {
        AtcsSettings.Trains rules = settings.trains();
        if (rules.keepChunksLoaded() && !train.keepsChunksLoaded()) {
            train.keepChunksLoaded(true);
        }
        lighten(train, store.network());
        if (!rules.rename() || !train.hasGeneratedName()) {
            return;
        }
        Network network = store.network();
        Service service = network.service(key).orElse(null);
        Line line = network.line(key.lineId()).orElse(null);
        if (service == null || line == null) {
            return;
        }
        String name = TrainNamer.firstFree(rules.nameFormat(), line, service, trains::nameTaken);
        if (!name.isEmpty() && !name.equals(train.name())) {
            renameTrain(train, name);
        }
    }

    private void renameTrain(TrainHandle train, String newName) {
        String old = train.name();
        if (!train.rename(newName)) {
            return;
        }
        tracker.rename(old, newName);
        trips.rename(old, newName);
        samples.rename(old, newName);
        display.rename(old, newName);
        recorder.rename(old, newName);
        Integer offRoute = offRouteVisits.remove(old);
        if (offRoute != null) {
            offRouteVisits.put(newName, offRoute);
        }
        if (debug) {
            logger.info("[debug] " + old + " renamed to " + newName);
        }
    }

    // ---------------------------------------------------------------- adapter callbacks

    /**
     * A train entered or left the rail of a platform trigger sign. Returns what the journey tracker
     * made of it, for the sign to act on.
     */
    public List<JourneyEvent> platformSignal(TrainHandle train, PlatformRef platform, BlockPos trigger, boolean entering) {
        Network network = store.network();
        if (network.platformAt(trigger).isEmpty() && network.station(platform.stationId()).isPresent()
                && observedTriggers.computeIfAbsent(platform.stationId(), ignored -> new LinkedHashSet<>()).add(trigger)) {
            mapDirty = true;
        }
        ServiceKey resolved = ServiceResolver.resolve(train.info(), network).orElse(null);
        Instant now = clock.instant();
        StopObservation observation = new StopObservation(train.name(), platform, trigger, entering, now);
        List<JourneyEvent> events = tracker.observe(observation, resolved, network);
        if (entering) {
            reservations.values().removeIf(reservation -> reservation.train().equals(train.name()));
        }
        if (debug) {
            logger.info("[debug] " + train.name() + (entering ? " entered " : " left ") + platform
                    + " at " + trigger.coordinates() + " (service " + resolved + ") -> " + events);
        }
        handle(train, events);
        recorder.onPlatform(train.name(), platform, entering);
        return events;
    }

    // ---------------------------------------------------------------- station and switch signs

    public StationControl control() {
        return control;
    }

    /**
     * Whether a train that just entered an {@code atcs station} sign stops there, and how. Returns
     * null when it runs through.
     *
     * @param events what the arrival produced in the journey tracker
     */
    public StationControl.@Nullable Plan planStop(TrainHandle train, PlatformRef platform, List<JourneyEvent> events,
                                                  StopOptions options) {
        AtcsSettings.Control rules = settings.control();
        // A train bound for the depot runs through every station, except that a sign which turns
        // trains back (a dead-end terminus) turns it back too, rather than letting it run off the end.
        boolean toDepot = ServiceResolver.isDepotBound(train.info().tags());
        StationControl.Decision decision = toDepot && options.heading() == Heading.REVERSE
                ? new StationControl.Decision(StationControl.Verdict.STOP, "bound for the depot; turns back here like every train")
                : StationControl.decide(platform, events, tracker.snapshot(train.name()).orElse(null), store.network(), rules.rules(), toDepot);
        if (debug) {
            logger.info("[debug] " + train.name() + (decision.stops() ? " stops at " : " runs through ") + platform
                    + ": " + decision.reason());
        }
        if (!decision.stops()) {
            if (platform.stationId().equals(shortTurns.get(train.name()))) {
                shortTurns.remove(train.name());
                logger.info(train.name() + " ran through " + store.network().stationName(platform.stationId())
                        + " where it was to turn back; the short turn is cancelled");
            }
            return null;
        }
        JourneySnapshot standing = tracker.snapshot(train.name()).orElse(null);
        Line.Kind kind = standing == null || standing.service() == null ? Line.Kind.SUBWAY
                : store.network().line(standing.service().lineId()).map(Line::kind).orElse(Line.Kind.SUBWAY);
        StationControl.Plan plan = StationControl.Plan.of(options, rules.rules(), kind);
        if (!plan.hasTimetable()) {
            // A service's own timetable applies where its trains start.
            JourneySnapshot journey = tracker.snapshot(train.name()).orElse(null);
            Service service = journey == null || journey.service() == null ? null : store.network().service(journey.service()).orElse(null);
            if (service != null && !service.timetable().isEmpty() && journey.lastIndex() == 0) {
                plan = plan.withDepartureMinutes(service.timetable());
            }
        }
        plan = shortTurnHere(train, platform, plan);
        control.standing(train.name(), platform, plan, clock.instant());
        estimates = null;
        return plan;
    }

    /**
     * A short turn ordered for this station: the train becomes the service running the other way
     * from here (the one whose next stop is where the train came from, else another of the line)
     * and leaves backwards; riders are told. Without such a service the train carries on.
     */
    private StationControl.Plan shortTurnHere(TrainHandle train, PlatformRef platform, StationControl.Plan plan) {
        String station = shortTurns.get(train.name());
        if (station == null || !station.equals(platform.stationId())) {
            return plan;
        }
        shortTurns.remove(train.name());
        Network network = store.network();
        JourneySnapshot journey = tracker.snapshot(train.name()).orElse(null);
        Service current = journey == null || journey.service() == null ? null : network.service(journey.service()).orElse(null);
        Service opposite = current == null ? null : oppositeService(current, journey.lastIndex(), station, network).orElse(null);
        if (opposite == null) {
            logger.warning(train.name() + " was to turn back at " + network.stationName(station)
                    + " but no service runs the other way from there; it carries on");
            return plan;
        }
        assign(train, opposite.key());
        eventLog.note(train.name(), "short-turn", station, clock.instant());
        String destination = opposite.circular() ? opposite.name() : network.stationName(opposite.stop(opposite.size() - 1).stationId());
        net.kyori.adventure.text.Component notice = messages.render("passenger.short-turn",
                net.kyori.adventure.text.minimessage.tag.resolver.Placeholder.unparsed("station", network.stationName(station)),
                net.kyori.adventure.text.minimessage.tag.resolver.Placeholder.unparsed("destination", destination));
        for (Player rider : train.riders()) {
            rider.sendMessage(notice);
        }
        if (debug) {
            logger.info("[debug] " + train.name() + " turns back at " + station + " as " + opposite.key());
        }
        return plan.withHeading(Heading.REVERSE);
    }

    /**
     * The service of the same line that runs the other way from stop {@code here} of
     * {@code current} at the station: from there it reaches the station the train came from
     * before the one the train was going on to, the sooner the better. A service running the
     * same way as the train never qualifies, nor one that never comes back to where it came from.
     */
    static Optional<Service> oppositeService(Service current, int here, String stationId, Network network) {
        int previous = here - 1;
        if (previous < 0 && current.circular() && current.size() > 1) {
            previous = current.size() - 1;
        }
        if (previous < 0 || previous >= current.size()) {
            return Optional.empty();
        }
        String cameFrom = current.stop(previous).stationId();
        int ahead = current.nextIndex(here);
        String goingTo = ahead < 0 ? null : current.stop(ahead).stationId();
        Service best = null;
        int bestSteps = Integer.MAX_VALUE;
        for (Service candidate : network.services()) {
            if (candidate.key().equals(current.key()) || !candidate.key().lineId().equals(current.key().lineId())) {
                continue;
            }
            for (int index = 0; index < candidate.size(); index++) {
                Stop stop = candidate.stop(index);
                if (!stop.stationId().equals(stationId) || !stop.stops() || candidate.nextIndex(index) < 0) {
                    continue;
                }
                int back = stepsTo(candidate, index, cameFrom);
                if (back < bestSteps && back < stepsTo(candidate, index, goingTo)) {
                    best = candidate;
                    bestSteps = back;
                }
            }
        }
        return Optional.ofNullable(best);
    }

    /** Stops from stop {@code from} of the service until it reaches the station; MAX_VALUE if it never does. */
    private static int stepsTo(Service service, int from, @Nullable String stationId) {
        if (stationId == null) {
            return Integer.MAX_VALUE;
        }
        int index = from;
        for (int steps = 1; steps < service.size(); steps++) {
            index = service.nextIndex(index);
            if (index < 0) {
                break;
            }
            if (service.stop(index).stationId().equals(stationId)) {
                return steps;
            }
        }
        return Integer.MAX_VALUE;
    }

    /** Whether a dispatcher holds the train, in which case its hold never times out. */
    public boolean heldByHand(TrainHandle train) {
        return control.manualHold(train.name()).isPresent();
    }

    public boolean junctionPriorityOn() {
        return settings.control().junctionPriority();
    }

    /**
     * Whether the standing train must give way at a junction on its next stretch: other trains
     * in transit whose current stretch passes the same junction, placed by their progress along
     * their recorded path, are compared under {@link JunctionControl}.
     */
    Optional<String> junctionReason(String trainName) {
        // The estimator asks how long a standing train will stand, which asks whether it gives way,
        // which asks the estimator whether the train is late: the inner question gets no junction
        // answer, so the chain ends there instead of overflowing the stack.
        if (inJunctionCheck) {
            return Optional.empty();
        }
        inJunctionCheck = true;
        try {
            return computeJunctionReason(trainName);
        } finally {
            inJunctionCheck = false;
        }
    }

    private boolean inJunctionCheck;

    private Optional<String> computeJunctionReason(String trainName) {
        Network network = store.network();
        JourneySnapshot mine = tracker.snapshot(trainName).orElse(null);
        Service myService = mine == null || mine.service() == null ? null : network.service(mine.service()).orElse(null);
        if (myService == null || mine.lastIndex() < 0) {
            return Optional.empty();
        }
        TrackPaths.Path myPath = paths.path(myService, mine.lastIndex()).orElse(null);
        if (myPath == null) {
            return Optional.empty();
        }
        RailGraph graph = railGraph();
        List<RailGraph.Passing> ahead = graph.junctionsAlong(myPath);
        if (ahead.isEmpty()) {
            return Optional.empty();
        }
        Instant now = clock.instant();
        Map<String, List<JunctionControl.Approach>> coming = new HashMap<>();
        for (JourneySnapshot other : tracker.snapshots()) {
            if (other.trainId().equals(trainName) || other.phase() != JourneyPhase.IN_TRANSIT || other.service() == null || other.lastIndex() < 0) {
                continue;
            }
            Service service = network.service(other.service()).orElse(null);
            TrackPaths.Path path = service == null ? null : paths.path(service, other.lastIndex()).orElse(null);
            if (path == null) {
                continue;
            }
            OptionalDouble progress = context.segmentProgress(other.trainId(), service, other.lastIndex());
            if (progress.isEmpty()) {
                continue;
            }
            double travelled = progress.getAsDouble() * RailGraph.length(path);
            boolean late = eta.estimate(other, service, service.nextIndex(other.lastIndex()), now).map(Estimator.Estimate::late).orElse(false);
            for (RailGraph.Passing passing : graph.junctionsAlong(path)) {
                coming.computeIfAbsent(passing.nodeId(), ignored -> new ArrayList<>()).add(new JunctionControl.Approach(
                        other.trainId(), other.service().lineId(), late, passing.distance() - travelled));
            }
        }
        int next = myService.nextIndex(mine.lastIndex());
        boolean myLate = next >= 0 && eta.estimate(mine, myService, next, now).map(Estimator.Estimate::late).orElse(false);
        return JunctionControl.giveWay(trainName, mine.service().lineId(), myLate, ahead, coming, settings.control().priority());
    }

    // ---------------------------------------------------------------- dispatcher orders

    /** The train runs through the station next time; riders aboard are told. Returns why not, or empty when done. */
    public Optional<String> skipStop(TrainHandle train, String stationId) {
        Network network = store.network();
        JourneySnapshot journey = tracker.snapshot(train.name()).orElse(null);
        if (journey == null) {
            return Optional.of("ATCS does not follow " + train.name() + " yet; it has to pass a platform first");
        }
        if (journey.phase() == JourneyPhase.AT_STOP && stationId.equals(journey.currentStationId())) {
            return Optional.of(train.name() + " is standing at " + network.stationName(stationId) + " already");
        }
        tracker.skip(train.name(), stationId);
        eventLog.note(train.name(), "skip", stationId, clock.instant());
        net.kyori.adventure.text.Component notice = messages.render("passenger.skip-stop",
                net.kyori.adventure.text.minimessage.tag.resolver.Placeholder.unparsed("station", network.stationName(stationId)));
        for (Player rider : train.riders()) {
            rider.sendMessage(notice);
        }
        return Optional.empty();
    }

    public boolean unskipStop(TrainHandle train, String stationId) {
        return tracker.unskip(train.name(), stationId);
    }

    /**
     * The train turns back at the station, as the service of its line running the other way;
     * riders are told when it happens. Returns why not, or empty when ordered.
     */
    public Optional<String> shortTurn(TrainHandle train, String stationId) {
        Network network = store.network();
        JourneySnapshot journey = tracker.snapshot(train.name()).orElse(null);
        Service service = journey == null || journey.service() == null ? null : network.service(journey.service()).orElse(null);
        if (service == null) {
            return Optional.of("ATCS does not follow " + train.name() + " on a service yet; it has to pass a platform first");
        }
        if (journey.phase() == JourneyPhase.AT_STOP && stationId.equals(journey.currentStationId())) {
            return Optional.of(train.name() + " is standing at " + network.stationName(stationId) + " already; order the turn before it arrives");
        }
        int index = journey.lastIndex();
        int at = -1;
        for (int step = 0; step < service.size(); step++) {
            index = service.nextIndex(index);
            if (index < 0) {
                break;
            }
            if (service.stop(index).stationId().equals(stationId) && service.stop(index).stops()) {
                at = index;
                break;
            }
        }
        if (at < 0) {
            return Optional.of(train.name() + " does not call at " + network.stationName(stationId) + " ahead on " + service.key());
        }
        if (oppositeService(service, at, stationId, network).isEmpty()) {
            return Optional.of("No service of line " + service.key().lineId() + " runs the other way from " + network.stationName(stationId));
        }
        shortTurns.put(train.name(), stationId);
        eventLog.note(train.name(), "short-turn-ordered", stationId, clock.instant());
        return Optional.empty();
    }

    public boolean cancelShortTurn(TrainHandle train) {
        return shortTurns.remove(train.name()) != null;
    }

    /** The short turns ordered, train to station. */
    public Map<String, String> shortTurns() {
        return Map.copyOf(shortTurns);
    }

    /**
     * Sends the train to the depot: no service, through every station, routed by the TrainCarts
     * destination {@code control.depot-destination}; riders are told. An {@code atcs depot} sign
     * takes it out of the world when it arrives empty.
     */
    public List<JourneyEvent> toDepot(TrainHandle train) {
        if (!ServiceResolver.isDepotBound(train.info().tags())) {
            destinationsBeforeDepot.put(train.name(), train.info().destination());
        }
        train.markForDepot();
        train.setDestination(settings.control().depotDestination());
        shortTurns.remove(train.name());
        offRouteVisits.remove(train.name());
        List<JourneyEvent> events = tracker.assign(train.name(), null, store.network(), clock.instant());
        eventLog.note(train.name(), "depot", settings.control().depotDestination(), clock.instant());
        net.kyori.adventure.text.Component notice = messages.render("passenger.to-depot");
        for (Player rider : train.riders()) {
            rider.sendMessage(notice);
        }
        if (debug) {
            logger.info("[debug] " + train.name() + " sent to the depot -> " + events);
        }
        handle(train, events);
        return events;
    }

    public String depotDestination() {
        return settings.control().depotDestination();
    }

    /** A train reached an {@code atcs depot} sign: one sent to the depot is taken out of the world, nobody aboard. */
    public boolean atDepot(TrainHandle train) {
        if (!ServiceResolver.isDepotBound(train.info().tags())) {
            return false;
        }
        if (!train.riders().isEmpty()) {
            logger.info(train.name() + " reached the depot with " + train.riders().size() + " aboard and carries on");
            return false;
        }
        String name = train.name();
        if (spawner == null || !spawner.destroy(train)) {
            return false;
        }
        logger.info(name + " reached the depot and was taken out of the world");
        return true;
    }

    public Set<String> skips(String trainName) {
        return tracker.skips(trainName);
    }

    /** A switch sign appeared in a loaded chunk, so a dispatcher can list and set it. */
    public void switchSignLoaded(BlockPos sign, @Nullable SwitchRules rules) {
        if (rules == null) {
            switchSigns.remove(sign);
        } else {
            switchSigns.put(sign, rules);
        }
    }

    public Map<BlockPos, SwitchRules> switchSigns() {
        return Map.copyOf(switchSigns);
    }

    /** Sends every train at the sign the given way for a while, whatever its rules say. */
    public void setSwitch(BlockPos sign, Heading heading, Duration forHowLong, String by) {
        switchOverrides.put(sign, new SwitchOverride(heading, clock.instant().plus(forHowLong), by));
        eventLog.note(by, "switch-set", sign.format() + " " + heading.word(), clock.instant());
    }

    public boolean clearSwitch(BlockPos sign) {
        return switchOverrides.remove(sign) != null;
    }

    public Map<BlockPos, SwitchOverride> switchOverrides() {
        Instant now = clock.instant();
        switchOverrides.values().removeIf(override -> override.until().isBefore(now));
        return Map.copyOf(switchOverrides);
    }

    /** The last lines of the event log, oldest first. */
    public List<String> recentEvents(int count) {
        return eventLog.recent(count);
    }

    /** Keeps the train at its current or next station sign until released. */
    public void holdByHand(TrainHandle train, String reason) {
        control.holdByHand(train.name(), reason);
        estimates = null;
        eventLog.hold(train.name(), control.standingAt(train.name()).map(StationControl.Standing::platform)
                .orElse(new PlatformRef("dispatcher", "hold")), "held by the dispatcher: " + reason, clock.instant());
    }

    public boolean releaseByHand(TrainHandle train) {
        boolean released = control.releaseByHand(train.name());
        estimates = null;
        return released;
    }

    // ---------------------------------------------------------------- blocks and speed

    /** A train reached a block's entry sign: the train inside, or empty when the block is now the train's. */
    public Optional<String> blockEnter(TrainHandle train, String blockId) {
        Instant now = clock.instant();
        Optional<String> inside = blocks.tryEnter(blockId, train.name(), now);
        eventLog.block(train.name(), blockId, inside.isPresent() ? "wait" : "enter", inside.orElse(null), now);
        if (debug) {
            logger.info("[debug] " + train.name() + (inside.isPresent() ? " waits at block " + blockId + " for " + inside.get()
                    : " enters block " + blockId));
        }
        return inside;
    }

    /** Asked while a train waits at an entry sign: the reason it still waits, or empty once the block is its. */
    public Optional<String> blockHoldReason(TrainHandle train, String blockId) {
        Instant now = clock.instant();
        Optional<String> inside = blocks.tryEnter(blockId, train.name(), now);
        if (inside.isEmpty()) {
            eventLog.block(train.name(), blockId, "enter", null, now);
            if (debug) {
                logger.info("[debug] " + train.name() + " enters block " + blockId + " after waiting");
            }
            return Optional.empty();
        }
        return Optional.of("block " + blockId + " is occupied by " + inside.get());
    }

    public void blockExit(TrainHandle train, String blockId) {
        if (blocks.exit(blockId, train.name())) {
            eventLog.block(train.name(), blockId, "exit", null, clock.instant());
            if (debug) {
                logger.info("[debug] " + train.name() + " leaves block " + blockId);
            }
        }
    }

    public double blockHoldLimitSeconds() {
        return settings.control().rules().maxHoldSeconds();
    }

    public void blockHeldTooLong(TrainHandle train, String blockId, String reason) {
        blocks.force(blockId, train.name(), clock.instant());
        eventLog.block(train.name(), blockId, "forced", reason, clock.instant());
        logger.warning(train.name() + " waited at block " + blockId + " for " + Math.round(blockHoldLimitSeconds())
                + " s (" + reason + ") and is let in; check the train inside or lower control.max-hold-seconds");
    }

    public BlockControl blocks() {
        return blocks;
    }

    public TrainSource trainSource() {
        return trains;
    }

    /** An {@code atcs speed} sign: sets the limit of the train when the selector names its line or service. */
    public void applySpeedSign(TrainHandle train, double speed, @Nullable String selector) {
        if (selector != null) {
            JourneySnapshot journey = tracker.snapshot(train.name()).orElse(null);
            ServiceKey key = journey == null ? null : journey.service();
            if (key == null) {
                key = ServiceResolver.resolve(train.info(), store.network()).orElse(null);
            }
            boolean matches = key != null && (selector.contains("/") ? selector.equals(key.toString()) : selector.equals(key.lineId()));
            if (!matches) {
                return;
            }
        }
        if (Math.abs(train.speedLimit() - speed) > 1e-6) {
            train.setSpeedLimit(speed);
            if (debug) {
                logger.info("[debug] " + train.name() + " speed limit set to " + speed + " by a speed sign");
            }
        }
    }

    /** Why a train standing at a station sign must keep standing, or empty when it may leave. */
    public Optional<String> holdReason(TrainHandle train, PlatformRef platform, StationControl.Plan plan) {
        Optional<String> reason = control.holdReason(train.name(), platform, tracker.snapshots(), store.network(), plan,
                clock.instant(), lookahead);
        if (reason.isEmpty() && settings.control().junctionPriority()) {
            reason = junctionReason(train.name());
        }
        String previous = holdReasons.put(train.name(), reason.orElse(""));
        if (!reason.orElse("").equals(previous)) {
            eventLog.hold(train.name(), platform, reason.orElse(null), clock.instant());
            if (debug) {
                logger.info("[debug] " + train.name() + (reason.isPresent() ? " held at " + platform + ": " + reason.get()
                        : " may leave " + platform));
            }
        }
        return reason;
    }

    /** A switch sign chose a direction its junction does not have. */
    public void noJunction(TrainHandle train, Heading heading) {
        if (debug) {
            logger.info("[debug] " + train.name() + ": the switch has no junction " + heading.word());
        }
    }

    /** The check whether a train may go threw, so the train is let go rather than kept for good. */
    public void holdFailed(TrainHandle train, String where, Throwable error) {
        logger.log(Level.WARNING, train.name() + " is let go at " + where + ": the hold check failed", error);
    }

    public void heldTooLong(TrainHandle train, PlatformRef platform, String reason) {
        logger.warning(train.name() + " was held at " + platform + " for " + Math.round(settings.control().rules().maxHoldSeconds())
                + " s (" + reason + ") and is let go; check the train ahead or lower control.max-hold-seconds");
    }

    /**
     * The direction an {@code atcs switch} sign sends a train: by its service and by the station
     * it reaches next on that service.
     */
    public Optional<Heading> switchHeading(TrainHandle train, SwitchRules rules) {
        return switchHeading(train, rules, null);
    }

    /** As {@link #switchHeading(TrainHandle, SwitchRules)}, honouring a direction a dispatcher set at the sign. */
    public Optional<Heading> switchHeading(TrainHandle train, SwitchRules rules, @Nullable BlockPos sign) {
        if (sign != null) {
            SwitchOverride override = switchOverrides.get(sign);
            if (override != null && override.until().isAfter(clock.instant())) {
                if (debug) {
                    logger.info("[debug] " + train.name() + " at a switch set by hand -> " + override.heading().word());
                }
                return Optional.of(override.heading());
            }
        }
        Network network = store.network();
        JourneySnapshot journey = tracker.snapshot(train.name()).orElse(null);
        ServiceKey key = journey != null && journey.service() != null
                ? journey.service()
                : ServiceResolver.resolve(train.info(), network).orElse(null);
        Stop ahead = stopAhead(key, journey, network);
        String next = ahead == null ? null : ahead.stationId();
        String nextPlatform = ahead == null ? null : track(train.name(), ahead);
        boolean toDepot = ServiceResolver.isDepotBound(train.info().tags());
        Optional<SwitchRules.Rule> rule = rules.pick(new SwitchRules.Context(key, next, toDepot,
                platform -> platformFree(platform, train.name()), nextPlatform), network);
        rule.flatMap(SwitchRules.Rule::freePlatform).ifPresent(platform ->
                reservations.put(platform, new Reservation(train.name(), clock.instant().plus(RESERVATION))));
        Optional<Heading> heading = rule.map(SwitchRules.Rule::heading);
        if (debug) {
            logger.info("[debug] " + train.name() + " at a switch (service " + key + ", next " + next
                    + (toDepot ? ", to the depot" : "") + ") -> " + rule.map(SwitchRules.Rule::format).orElse("no rule, left as is"));
        }
        return heading;
    }

    /**
     * The track a train is to use at a stop: the planned platform, or, where the stop names several
     * tracks, the one the train was given. A train is given one the first time this is asked, any
     * of the stop's tracks that is free (nothing standing there, no other train given it or sent
     * there), at random as at a real terminus, else the one the fewest other trains stand at or were
     * given, and of those the one given longest ago, so trains bound for a busy terminus take its
     * tracks in turn; it keeps it until it has called there. Null for a stop that names no platform.
     */
    @Nullable String track(String trainName, Stop stop) {
        if (!stop.hasChoice()) {
            return stop.platformId();
        }
        PlatformRef given = givenTracks.get(trainName);
        if (given != null && given.stationId().equals(stop.stationId()) && stop.platforms().contains(given.platformId())) {
            return given.platformId();
        }
        givenTracks.keySet().removeIf(name -> tracker.snapshot(name).isEmpty() && !name.equals(trainName));
        List<PlatformRef> free = stop.platforms().stream().map(platform -> new PlatformRef(stop.stationId(), platform))
                .filter(candidate -> platformFree(candidate, trainName)).toList();
        PlatformRef chosen = free.isEmpty() ? null : free.get(choice.applyAsInt(free.size()));
        if (chosen == null) {
            // Always choosing the first here would send every other train of a busy service to
            // the same track, close behind the one before.
            long fewest = Long.MAX_VALUE;
            long oldest = Long.MAX_VALUE;
            for (String platform : stop.platforms()) {
                PlatformRef candidate = new PlatformRef(stop.stationId(), platform);
                long users = givenTracks.entrySet().stream()
                        .filter(entry -> !entry.getKey().equals(trainName) && entry.getValue().equals(candidate))
                        .count()
                        + tracker.snapshots().stream()
                        .filter(journey -> !journey.trainId().equals(trainName) && candidate.equals(journey.platform())
                                && (journey.phase() == JourneyPhase.AT_STOP || journey.phase() == JourneyPhase.PASSING)
                                && !candidate.equals(givenTracks.get(journey.trainId())))
                        .count();
                long lastTime = lastGiven.getOrDefault(candidate, -1L);
                if (users < fewest || (users == fewest && lastTime < oldest)) {
                    chosen = candidate;
                    fewest = users;
                    oldest = lastTime;
                }
            }
        }
        if (chosen == null) {
            chosen = new PlatformRef(stop.stationId(), stop.platformId());
        }
        give(trainName, stop, chosen);
        return chosen.platformId();
    }

    private void give(String trainName, Stop stop, PlatformRef track) {
        givenTracks.put(trainName, track);
        lastGiven.put(track, ++tracksGiven);
        estimates = null;
        if (debug) {
            logger.info("[debug] " + trainName + " is given " + track + " of " + stop.format());
        }
    }

    /**
     * The next stop of a train, from where its journey is, or null at the end or without a service. At its last
     * stop that is the next one of the service it continues as: the signs just behind a terminus are passed before
     * the whole train has left the stop, which is when it changes over.
     */
    private static @Nullable Stop stopAhead(@Nullable ServiceKey key, @Nullable JourneySnapshot journey, Network network) {
        Service service = key == null ? null : network.service(key).orElse(null);
        if (service == null) {
            return null;
        }
        int index = journey == null || journey.phase() == JourneyPhase.IDLE ? service.nextIndex(-1)
                : journey.phase() == JourneyPhase.COMPLETED ? -1
                : service.nextIndex(journey.lastIndex());
        if (index >= 0) {
            return service.stop(index);
        }
        Service next = journey == null || journey.phase() == JourneyPhase.COMPLETED || service.continuesAs() == null ? null
                : network.service(service.continuesAs()).orElse(null);
        PlatformRef here = journey == null ? null : journey.lastPlatform();
        if (next == null || here == null) {
            return null;
        }
        for (int start = 0; start < next.size(); start++) {
            Stop first = next.stop(start);
            if (first.stationId().equals(here.stationId())) {
                if (first.platformId() != null && !first.platforms().contains(here.platformId())) {
                    return first; // it calls at the other side first
                }
                int after = next.nextIndex(start);
                return after < 0 ? null : next.stop(after);
            }
        }
        return null;
    }

    @Override
    public Optional<NextStop> nextStop(String trainName) {
        TrainHandle train = trains.train(trainName).orElse(null);
        if (train == null || ServiceResolver.isDepotBound(train.info().tags())) {
            return Optional.empty();
        }
        Network network = store.network();
        JourneySnapshot journey = tracker.snapshot(trainName).orElse(null);
        ServiceKey key = journey != null && journey.service() != null
                ? journey.service()
                : ServiceResolver.resolve(train.info(), network).orElse(null);
        Stop ahead = stopAhead(key, journey, network);
        return ahead == null ? Optional.empty() : Optional.of(new NextStop(ahead.stationId(), track(trainName, ahead)));
    }

    /** Which of so many free tracks a train is given, in place of chance (for tests). */
    void chooseTracks(IntUnaryOperator choice) {
        this.choice = choice;
    }

    /** The track a train was given at a station, or null. */
    public @Nullable String givenTrack(String trainName, String stationId) {
        PlatformRef given = givenTracks.get(trainName);
        return given != null && given.stationId().equals(stationId) ? given.platformId() : null;
    }

    /** Whether no train stands at the platform and no other train was given it or sent there lately. */
    boolean platformFree(PlatformRef platform, String forTrain) {
        for (Map.Entry<String, PlatformRef> given : givenTracks.entrySet()) {
            if (!given.getKey().equals(forTrain) && given.getValue().equals(platform) && tracker.snapshot(given.getKey()).isPresent()) {
                return false;
            }
        }
        for (JourneySnapshot journey : tracker.snapshots()) {
            if (!journey.trainId().equals(forTrain) && platform.equals(journey.platform())
                    && (journey.phase() == JourneyPhase.AT_STOP || journey.phase() == JourneyPhase.PASSING)) {
                return false;
            }
        }
        Reservation reservation = reservations.get(platform);
        return reservation == null || reservation.train().equals(forTrain) || !reservation.until().isAfter(clock.instant());
    }

    public boolean setsDestinations() {
        return settings.control().setDestinations();
    }

    /**
     * Keeps the train's TrainCarts destination at its next calling stop, named
     * {@code station:platform} like the station signs register themselves. The planned platform
     * is used, else the one the service's trains usually use, else the station's first platform.
     */
    private void updateDestination(TrainHandle train, Network network) {
        JourneySnapshot journey = tracker.snapshot(train.name()).orElse(null);
        if (journey == null || journey.service() == null) {
            return;
        }
        Service service = network.service(journey.service()).orElse(null);
        if (service == null) {
            return;
        }
        int next = journey.nextCallingIndex(service);
        if (next < 0) {
            return;
        }
        Stop stop = service.stop(next);
        // Not yet at any stop of its service: send it towards the planned track without booking one.
        String platform = journey.lastIndex() < 0 ? stop.platformId() : track(train.name(), stop);
        if (platform == null) {
            platform = times.usualPlatform(service, next).orElse(null);
        }
        if (platform == null) {
            platform = network.station(stop.stationId())
                    .flatMap(station -> station.platforms().keySet().stream().findFirst())
                    .orElse("1");
        }
        String destination = stop.stationId() + ":" + platform;
        if (!destination.equals(train.info().destination())) {
            train.setDestination(destination);
            if (debug) {
                logger.info("[debug] " + train.name() + " destination set to " + destination);
            }
        }
    }

    /**
     * TrainCarts is creating a train and has not set it up yet. Keep-chunks-loaded has to go on
     * here, before TrainCarts works out which chunks the train occupies: it holds those chunks only
     * for a train that already has the property. Switched on a tick later, a train still standing
     * at its spawn point (TrainCarts' only-when-moving rule) would occupy chunks that nothing
     * holds, and TrainCarts logs "unloaded unexpectedly" when they go.
     */
    public void trainCreating(TrainHandle train) {
        if ((settings.trains().keepChunksLoaded() || spawningForFleet) && !train.keepsChunksLoaded()) {
            train.keepChunksLoaded(true);
        }
    }

    /**
     * A train was created, by a TrainCarts spawn sign at {@code spawnSign} if known. Trains from a
     * spawn sign listed by a service are assigned to it, unless they already carry an assignment.
     */
    public void trainCreated(TrainHandle train, @Nullable BlockPos spawnSign) {
        trips.started(train.name(), spawnSign);
        if (debug) {
            logger.info("[debug] " + train.name() + " created" + (spawnSign == null ? "" : " by spawn sign at " + spawnSign.coordinates()));
        }
        Network network = store.network();
        Set<String> tags = train.info().tags();
        boolean assigned = ServiceResolver.taggedService(tags)
                .filter(key -> network.service(key).isPresent())
                .isPresent();
        if (spawnSign == null || assigned || ServiceResolver.isManual(tags)) {
            return;
        }
        network.serviceSpawnedAt(spawnSign).ifPresent(service -> assign(train, service));
    }

    /** A train that had been unloaded is loaded again: the same journey continues, no new trip. */
    public void trainReloaded(TrainHandle train) {
        tracker.touch(train.name(), clock.instant());
        if (debug) {
            logger.info("[debug] " + train.name() + " reloaded");
        }
    }

    /**
     * Assigns running trains created by a spawn sign that a service newly lists, so that binding a
     * spawn sign (or applying an import) takes effect immediately rather than with the next train.
     * Existing bindings are not re-applied: a train cleared on purpose stays cleared.
     */
    private void assignFromNewSpawnSigns(Network network) {
        Map<BlockPos, ServiceKey> current = network.spawnSigns();
        Map<BlockPos, ServiceKey> added = new HashMap<>();
        current.forEach((sign, service) -> {
            if (!service.equals(knownSpawnSigns.get(sign))) {
                added.put(sign, service);
            }
        });
        knownSpawnSigns = current;
        if (added.isEmpty()) {
            return;
        }
        for (TrainHandle train : trains.loadedTrains()) {
            BlockPos sign = trips.spawnSignOf(train.name());
            ServiceKey service = sign == null ? null : added.get(sign);
            if (service != null && ServiceResolver.resolve(train.info(), network).isEmpty()
                    && !ServiceResolver.isManual(train.info().tags())) {
                assign(train, service);
            }
        }
    }

    /**
     * Gives a train its track at its next calling stop as soon as that stop is known, where the stop
     * names several, so boards can show it and the switches on the way send the train there; the
     * track it had at the stop it has now called at is let go. Where the choice comes later on its
     * way the train is given one of those tracks ahead of time, but only a free one: with none free
     * that waits until the stop is next.
     */
    private void giveNextTrack(String trainName, Network network) {
        JourneySnapshot journey = tracker.snapshot(trainName).orElse(null);
        Service service = journey == null || journey.service() == null ? null : network.service(journey.service()).orElse(null);
        // A train not yet seen at any stop of its service, such as one just spawned part way
        // along, would take the service's first stop for its next one and book a track there.
        // One running round to the platform its trip starts at has been at a stop, the last of its trip before.
        boolean known = service != null && (journey.lastIndex() >= 0 || journey.segmentStart() != null);
        int next = known ? journey.nextCallingIndex(service) : -1;
        Stop stop = next < 0 ? null : service.stop(next);
        if (stop != null && stop.hasChoice()) {
            track(trainName, stop);
            return;
        }
        Stop later = known ? laterChoice(service, next, network) : null;
        PlatformRef given = givenTracks.get(trainName);
        if (later != null && given != null && given.stationId().equals(later.stationId()) && later.platforms().contains(given.platformId())) {
            return;
        }
        givenTracks.remove(trainName);
        if (later == null) {
            return;
        }
        List<PlatformRef> free = later.platforms().stream().map(platform -> new PlatformRef(later.stationId(), platform))
                .filter(candidate -> platformFree(candidate, trainName)).toList();
        if (!free.isEmpty()) {
            give(trainName, later, free.get(choice.applyAsInt(free.size())));
        }
    }

    /**
     * The first calling stop after {@code from} that names several tracks: on the rest of the trip,
     * or, for a train at its last stop ({@code from} is -1), on the trip it runs on with.
     */
    private static @Nullable Stop laterChoice(Service service, int from, Network network) {
        Service trip = service;
        int index = from;
        if (from < 0) {
            trip = service.continuesAs() == null ? null : network.service(service.continuesAs()).orElse(null);
            String here = service.stop(service.size() - 1).stationId();
            for (int start = 0; trip != null && index < 0 && start < trip.size(); start++) {
                index = trip.stop(start).stationId().equals(here) ? start : -1;
            }
        }
        for (int step = 0; trip != null && index >= 0 && step < trip.size(); step++) {
            index = trip.nextCallingIndex(index);
            if (index >= 0 && trip.stop(index).hasChoice()) {
                return trip.stop(index);
            }
        }
        return null;
    }

    public void trainRemoved(String name) {
        givenTracks.remove(name);
        offRouteVisits.remove(name);
        trips.ended(name);
        if (debug) {
            logger.info("[debug] " + name + " removed");
        }
        tracker.forget(name);
        samples.forget(name);
        control.left(name);
        control.releaseByHand(name);
        for (String freed : blocks.left(name)) {
            eventLog.block(name, freed, "exit", "train removed", clock.instant());
        }
        trainStates.remove(name);
        sentOn.remove(name);
        destinationsBeforeDepot.remove(name);
        holdReasons.remove(name);
        shortTurns.remove(name);
        reservations.values().removeIf(reservation -> reservation.train().equals(name));
        paths.forget(name);
        display.remove(name);
        recorder.trainRemoved(name);
        indicators.refresh(tracker.snapshots(), store.network(), block -> blocks.occupied(block, clock.instant()));
    }

    public void trainUnloaded(String name) {
        paths.forget(name);
        display.remove(name);
    }

    /** Whether the player may sit down on the train: automatic fares may refuse a paid ride. */
    public boolean mayBoard(TrainHandle train, Player player) {
        FareRides rides = fareRides;
        return rides == null || rides.mayBoard(train, player);
    }

    public void riderBoarded(TrainHandle train, Player player) {
        display.boarded(player, view(train.name()).orElse(null), store.network());
        if (fareRides != null) {
            fareRides.boarded(train, player);
        }
    }

    public void riderLeft(Player player) {
        display.removePlayer(player);
        if (fareRides != null) {
            fareRides.left(player);
        }
    }

    /** Whether head positions of this train are wanted for track-path recording. */
    public boolean recordingPath(String trainName) {
        return paths.isRecording(trainName);
    }

    public void headMoved(String trainName, String world, double x, double y, double z) {
        paths.sample(trainName, world, x, y, z);
    }

    // ---------------------------------------------------------------- commands and queries

    /** Assigns a service explicitly (command, ATCS sign, spawn sign) and stores it on the train. */
    /** How many trains each turn-taking service sign has assigned, to give the next its turn. */
    private final Map<BlockPos, Long> turns = new HashMap<>();

    /** The turn of the next train at a service sign that hands out services in turn, counting from 0. */
    public long nextTurn(BlockPos sign) {
        long turn = turns.getOrDefault(sign, 0L);
        turns.put(sign, turn + 1);
        return turn;
    }

    public List<JourneyEvent> assign(TrainHandle train, ServiceKey service) {
        return assign(train, service, false);
    }

    private List<JourneyEvent> assign(TrainHandle train, ServiceKey service, boolean inferred) {
        leaveDepotRun(train);
        if (!service.equals(tracker.snapshot(train.name()).map(JourneySnapshot::service).orElse(null))) {
            // A short turn was ordered for the service the train ran; it no longer does.
            shortTurns.remove(train.name());
        }
        train.setAssignment(service, inferred);
        settle(train, service);
        offRouteVisits.remove(train.name());
        List<JourneyEvent> events = tracker.assign(train.name(), service, store.network(), clock.instant());
        if (debug) {
            logger.info("[debug] " + train.name() + (inferred ? " inferred " : " assigned ") + service + " -> " + events);
        }
        handle(train, events);
        return events;
    }

    /**
     * Removes a train's service. With {@code manual} the train stays without one until an operator
     * assigns it again; otherwise spawn signs, match rules and route inference apply as usual.
     */
    public List<JourneyEvent> unassign(TrainHandle train, boolean manual) {
        leaveDepotRun(train);
        shortTurns.remove(train.name());
        train.clearAssignment(manual);
        offRouteVisits.remove(train.name());
        List<JourneyEvent> events = tracker.assign(train.name(), null, store.network(), clock.instant());
        if (debug) {
            logger.info("[debug] " + train.name() + (manual ? " set to manual" : " set to automatic") + " -> " + events);
        }
        handle(train, events);
        return events;
    }

    /**
     * A train sent to the depot that is put back in service, or taken off it by hand, gets back
     * the TrainCarts destination it had, when ATCS does not keep destinations itself: else its
     * switchers would keep routing it to the depot.
     */
    private void leaveDepotRun(TrainHandle train) {
        String before = destinationsBeforeDepot.remove(train.name());
        if (!ServiceResolver.isDepotBound(train.info().tags()) || settings.control().setDestinations()) {
            return;
        }
        if (settings.control().depotDestination().equalsIgnoreCase(train.info().destination())) {
            train.setDestination(before == null ? "" : before);
        }
    }

    /**
     * Gives a train without a service the one its recent stops identify, and re-infers a train
     * whose inferred service no longer explains where it goes.
     */
    private void inferService(TrainHandle train, Network network) {
        AtcsSettings.Assignment rules = settings.assignment();
        if (!rules.inferFromRoute()) {
            return;
        }
        Set<String> tags = train.info().tags();
        if (ServiceResolver.isManual(tags)) {
            return;
        }
        JourneySnapshot journey = tracker.snapshot(train.name()).orElse(null);
        if (journey == null) {
            return;
        }
        if (journey.service() != null && (!ServiceResolver.isInferred(tags)
                || offRouteVisits.getOrDefault(train.name(), 0) < rules.minStops())) {
            return;
        }
        Optional<ServiceKey> match = RouteMatcher.infer(
                trips.recentStations(train.name(), RouteMatcher.MAX_WINDOW), network, rules.minStops());
        if (match.isPresent()) {
            if (!match.get().equals(journey.service())) {
                assign(train, match.get(), true);
            }
        } else if (journey.service() != null) {
            unassign(train, false);
        }
    }

    public Optional<JourneySnapshot> journey(String trainName) {
        return tracker.snapshot(trainName);
    }

    public Optional<TrainView> view(String trainName) {
        Instant now = clock.instant();
        return tracker.snapshot(trainName)
                .flatMap(journey -> TrainView.of(journey, store.network(), times, estimator(now), context, now));
    }

    public List<Departures.Departure> departures(String stationId, Predicate<String> platformFilter) {
        return departures(stationId, platformFilter, tracker.snapshots());
    }

    private List<Departures.Departure> departures(String stationId, Predicate<String> platformFilter,
                                                  Collection<JourneySnapshot> journeys) {
        Instant now = clock.instant();
        return Departures.from(stationId, platformFilter, journeys, store.network(), times, estimator(now), now, this::givenTrack);
    }

    public TravelTimes times() {
        return times;
    }

    public ServiceRecorder recorder() {
        return recorder;
    }

    public TrackPaths paths() {
        return paths;
    }

    /** The rail graph merged from every recorded path, current for the network and paths of now. */
    public RailGraph railGraph() {
        Network network = store.network();
        if (graphPathsVersion != paths.version() || graphNetwork != network) {
            graph = RailGraph.build(network, paths);
            graphPathsVersion = paths.version();
            graphNetwork = network;
        }
        return graph;
    }

    /** Arrival estimates scored against real arrivals. */
    public EtaSamples timing() {
        return samples;
    }

    public TripLog trips() {
        return trips;
    }

    public Collection<JourneySnapshot> journeys() {
        return tracker.snapshots();
    }

    public @Nullable MapLayer map() {
        return map;
    }

    /** Where the website is written, when it is. */
    public Optional<Path> webFolder() {
        WebSite site = web;
        return site != null && site.ready() ? Optional.ofNullable(site.folder()) : Optional.empty();
    }

    public boolean webConfigured() {
        return web != null;
    }

    public boolean signLinkActive() {
        return signLink != null;
    }

    public boolean debug() {
        return debug;
    }

    public void setDebug(boolean enabled) {
        debug = enabled;
    }

    public void redrawMap() {
        mapDirty = true;
    }

    public void clearPaths(ServiceKey key) {
        paths.clear(key);
        mapDirty = true;
    }

    public StationLocator locator() {
        return new Locator(store.network());
    }

    private @Nullable Supplier<Map<String, Object>> fareSummary;

    /** What the website shows about fares; set by the plugin once the fare service exists. */
    public void setFareSummary(@Nullable Supplier<Map<String, Object>> supplier) {
        fareSummary = supplier;
        webDirty = true;
    }

    private @Nullable FareRides fareRides;

    /** Automatic fares, when the plugin set them up. */
    public void setFareRides(@Nullable FareRides rides) {
        fareRides = rides;
    }

    /** Fares were edited: the website's network data is written again. */
    public void fareTableChanged() {
        webDirty = true;
    }

    /** How far a place on the track from a stop to the next is from that stop; the straight line where no path is recorded. */
    public OptionalDouble along(Service service, int index, Location at) {
        Network network = store.network();
        Optional<TrackPaths.Path> path = paths.way(service, index, network);
        if (path.isPresent()) {
            return path.get().world().equals(at.getWorld().getName())
                    ? OptionalDouble.of(path.get().along(at.getX(), at.getY(), at.getZ())) : OptionalDouble.empty();
        }
        Optional<BlockPos> from = network.station(service.stop(index).stationId())
                .flatMap(station -> new Locator(network).stop(station, service.stop(index)));
        return from.isEmpty() || !from.get().world().equals(at.getWorld().getName()) ? OptionalDouble.empty()
                : OptionalDouble.of(Math.sqrt(Math.pow(from.get().x() + 0.5 - at.getX(), 2) + Math.pow(from.get().z() + 0.5 - at.getZ(), 2)));
    }

    /**
     * Track length from a stop to the next: along the recorded path where one exists, or that of the
     * way back, else the straight line between the two stops' positions, else unknown.
     */
    public RouteMeasure measure() {
        return (service, index) -> {
            Optional<TrackPaths.Path> path = paths.way(service, index, store.network());
            if (path.isPresent()) {
                return OptionalDouble.of(path.get().length());
            }
            int next = service.nextIndex(index);
            if (next < 0) {
                return OptionalDouble.empty();
            }
            Network network = store.network();
            Locator locator = new Locator(network);
            Optional<BlockPos> from = network.station(service.stop(index).stationId()).flatMap(station -> locator.stop(station, service.stop(index)));
            Optional<BlockPos> to = network.station(service.stop(next).stationId()).flatMap(station -> locator.stop(station, service.stop(next)));
            if (from.isEmpty() || to.isEmpty() || !from.get().world().equals(to.get().world())) {
                return OptionalDouble.empty();
            }
            return OptionalDouble.of(Math.sqrt(from.get().distanceSquared(to.get())));
        };
    }

    // ---------------------------------------------------------------- internals

    private void handle(TrainHandle train, List<JourneyEvent> events) {
        if (events.isEmpty()) {
            return;
        }
        Network network = store.network();
        for (JourneyEvent event : events) {
            times.record(event, network);
            trips.record(event);
            eventLog.journey(event);
            if (fareRides != null) {
                fareRides.journeyEvent(train.name(), event, network);
            }
            if (event instanceof JourneyEvent.Arrived arrived) {
                samples.arrived(train.name(), arrived.service(), arrived.stopIndex(), arrived.at());
            } else if (event instanceof JourneyEvent.ServiceChanged) {
                samples.forget(train.name());
            }
            switch (event) {
                case JourneyEvent.Passed passed when passed.stopIndex() < 0 ->
                        offRouteVisits.merge(train.name(), 1, Integer::sum);
                case JourneyEvent.Passed ignored -> offRouteVisits.remove(train.name());
                case JourneyEvent.Arrived ignored -> offRouteVisits.remove(train.name());
                default -> {
                }
            }
            if (settings.blueMap().recordTrackPaths()) {
                paths.onEvent(event, network);
            }
            if (event instanceof JourneyEvent.Departed departed) {
                control.departed(departed);
            } else if (event instanceof JourneyEvent.UnassignedDeparted) {
                control.left(train.name());
            }
            if (event instanceof JourneyEvent.Arrived arrived && stable(train, arrived, network)) {
                return;
            }
            estimates = null;
            if (event instanceof JourneyEvent.ServiceChanged changed && changed.to() != null) {
                network.service(changed.to()).map(Service::speed).ifPresent(speed -> {
                    if (Math.abs(train.speedLimit() - speed) > 1e-6) {
                        train.setSpeedLimit(speed);
                        if (debug) {
                            logger.info("[debug] " + train.name() + " speed limit set to " + speed + " for " + changed.to());
                        }
                    }
                });
                Set<String> tags = train.info().tags();
                Optional<ServiceKey> tagged = ServiceResolver.taggedService(tags);
                if (tagged.isPresent() && !tagged.get().equals(changed.to())) {
                    // Keep the train's tag in step when it continues as another service.
                    train.setAssignment(changed.to(), ServiceResolver.isInferred(tags));
                }
            }
        }
        inferService(train, network);
        giveNextTrack(train.name(), network);
        if (settings.control().setDestinations()) {
            updateDestination(train, network);
        }
        indicators.refresh(tracker.snapshots(), network, block -> blocks.occupied(block, clock.instant()));
        List<Player> riders = train.riders();
        if (riders.isEmpty()) {
            return;
        }
        // Only riders are told anything here: an empty train needs no view, and working one out
        // projects the estimates of the whole railway.
        TrainView view = view(train.name()).orElse(null);
        for (int index = 0; index < events.size(); index++) {
            JourneyEvent event = events.get(index);
            if (event instanceof JourneyEvent.Departed && laterArrival(events, index)) {
                continue;
            }
            display.announce(event, view, riders, network);
        }
        display.refresh(train.name(), view, riders, network);
    }

    private static boolean laterArrival(List<JourneyEvent> events, int index) {
        for (int later = index + 1; later < events.size(); later++) {
            if (events.get(later) instanceof JourneyEvent.Arrived
                    || events.get(later) instanceof JourneyEvent.UnassignedArrived) {
                return true;
            }
        }
        return false;
    }

    private void checkApproaches() {
        double distance = settings.passenger().approachDistance();
        if (distance <= 0 || !settings.passenger().enabled()) {
            return;
        }
        Network network = store.network();
        Locator locator = new Locator(network);
        double limit = distance * distance;
        Instant now = clock.instant();
        for (TrainHandle train : trains.loadedTrains()) {
            JourneySnapshot journey = tracker.snapshot(train.name()).orElse(null);
            if (journey == null || journey.service() == null
                    || (journey.phase() != JourneyPhase.IN_TRANSIT && journey.phase() != JourneyPhase.IDLE)) {
                continue;
            }
            Service service = network.service(journey.service()).orElse(null);
            if (service == null) {
                continue;
            }
            int next = journey.nextCallingIndex(service);
            Location head = next < 0 ? null : train.headLocation();
            if (head == null || head.getWorld() == null) {
                continue;
            }
            Stop stop = service.stop(next);
            boolean near = locator.positions(stop).stream().anyMatch(position ->
                    position.world().equals(head.getWorld().getName())
                            && position.distanceSquared(head.getX(), head.getY(), head.getZ()) <= limit);
            if (near) {
                tracker.markApproaching(train.name(), network, now).ifPresent(event -> {
                    if (debug) {
                        logger.info("[debug] " + train.name() + " approaching " + stop.stationId());
                    }
                    handle(train, List.of(event));
                });
            }
        }
    }

    /** Scores the estimates shown now against the arrivals that follow, and logs positions when asked. */
    private void observeTrains(Network network) {
        Instant now = clock.instant();
        tick++;
        Set<String> loaded = new HashSet<>();
        for (TrainHandle train : trains.loadedTrains()) {
            loaded.add(train.name());
            Location head = train.headLocation();
            if (head == null || head.getWorld() == null) {
                continue;
            }
            double speed = train.speed();
            TrainState previous = trainStates.get(train.name());
            Instant standingSince = speed >= STANDING_SPEED ? null
                    : previous != null && previous.standingSince() != null ? previous.standingSince() : now;
            TrainState state = new TrainState(head.getWorld().getName(), head.getX(), head.getY(), head.getZ(), speed, now, standingSince);
            trainStates.put(train.name(), state);
            JourneySnapshot journey = tracker.snapshot(train.name()).orElse(null);
            if (eventLog.positions() && tick % 2 == 0 && journey != null && journey.phase() == JourneyPhase.IN_TRANSIT) {
                eventLog.position(train.name(), journey.service() == null ? null : journey.service().toString(),
                        state.world(), state.x(), state.y(), state.z(), speed, now);
            }
        }
        trainStates.keySet().retainAll(loaded);
        Estimator shown = estimator(now);
        for (JourneySnapshot journey : tracker.snapshots()) {
            if (journey.service() == null || journey.phase() == JourneyPhase.COMPLETED) {
                continue;
            }
            Service service = network.service(journey.service()).orElse(null);
            if (service == null) {
                continue;
            }
            int next = journey.nextCallingIndex(service);
            if (next < 0) {
                continue;
            }
            shown.secondsUntil(journey, service, next, now)
                    .ifPresent(seconds -> samples.predicted(journey.trainId(), service.key(), next, seconds, now));
        }
    }

    private void refreshPassengers() {
        Network network = store.network();
        observeTrains(network);
        indicators.refresh(tracker.snapshots(), network, block -> blocks.occupied(block, clock.instant()));
        Set<String> loaded = new HashSet<>();
        for (TrainHandle train : trains.loadedTrains()) {
            loaded.add(train.name());
            List<Player> riders = train.riders();
            if (riders.isEmpty()) {
                display.remove(train.name());
                continue;
            }
            display.refresh(train.name(), view(train.name()).orElse(null), riders, network);
        }
        for (String name : display.trainsWithBars()) {
            if (!loaded.contains(name)) {
                display.remove(name);
            }
        }
    }

    /**
     * Refreshes the boards, sign texts and displays. Every station has its turn once per refresh
     * time, each on another tick, so the work never comes all at once. Signs wait while nobody is
     * online to read them. The displays go together and always: they only draw for who is near, and
     * what never changes is drawn ahead, so the first player does not wait for it.
     */
    private void refreshBoards() {
        int turns = settings.boards().refreshTicks();
        int turn = boardTurn = (boardTurn + 1) % turns;
        Network network = store.network();
        if (displays != null) {
            displays.drawWaiting(network, paths, () -> new Locator(network));
        }
        Set<String> stations = new HashSet<>();
        if (!plugin.getServer().getOnlinePlayers().isEmpty()) {
            int index = 0;
            for (String station : network.stations().keySet()) {
                if (index++ % turns == turn) {
                    stations.add(station);
                }
            }
        }
        if (turn != 0 && stations.isEmpty()) {
            return;
        }
        DisplayService displayService = displays;
        if (network.boards().isEmpty() && signLink == null && (displayService == null || network.displays().isEmpty())) {
            return;
        }
        Collection<JourneySnapshot> journeys = tracker.snapshots();
        Map<String, List<Departures.Departure>> byStation = new HashMap<>();
        try {
            boards.update(network, messages, stations::contains, (Board board, Integer count) -> departures(
                    board.stationId(), board::includesPlatform, journeys).stream().limit(count).toList());
            if (signLink != null) {
                signLink.publish(network, messages, settings.signLink().departuresPerStation(), stations::contains, stationId ->
                        byStation.computeIfAbsent(stationId, id -> departures(id, platform -> true, journeys)));
            }
            if (turn == 0 && displayService != null && !network.displays().isEmpty()) {
                displayService.tick(network, messages, paths, new Locator(network), (stationId, platformFilter, count) ->
                        departures(stationId, platformFilter, journeys).stream().limit(count).toList());
            }
        } catch (RuntimeException exception) {
            logger.log(Level.WARNING, "Could not update departure displays", exception);
        }
    }

    /** The website's live data: every tracked train and the next departures of every station. */
    public String liveJson(Instant now) {
        Network network = store.network();
        return WebModel.live(network, tracker.snapshots(), journey -> view(journey.trainId()),
                station -> departures(station, platform -> true), times, WEB_DEPARTURES, now);
    }

    /** What the network check needs from the running railway: seen triggers, signs in the world, learned segments. */
    public NetworkLint.Inputs lintInputs(dev.advancedtrains.atcs.fare.@Nullable FareTable fares,
                                         java.util.function.@Nullable BiPredicate<String, String> routeExists) {
        return new NetworkLint.Inputs(observedTriggers(), RailwayRuntime::signExists,
                service -> times.learnedSegments(service), fares, routeExists);
    }

    /** Whether a sign still stands at the position; true when its chunk is not loaded, so nothing is reported in error. */
    public static boolean signExists(BlockPos position) {
        org.bukkit.World world = org.bukkit.Bukkit.getWorld(position.world());
        if (world == null || !world.isChunkLoaded(position.chunkX(), position.chunkZ())) {
            return true;
        }
        return world.getBlockAt(position.x(), position.y(), position.z()).getState() instanceof org.bukkit.block.Sign;
    }

    /** Writes the website's data files: the network when it changed (and now and then for learned times), the trains always. */
    private void refreshWeb() {
        WebSite site = web;
        if (site == null || !site.ready()) {
            return;
        }
        Network network = store.network();
        Instant now = clock.instant();
        if (webDirty || webWrites % 20 == 0) {
            webDirty = false;
            Supplier<Map<String, Object>> fares = fareSummary;
            String json = WebModel.network(settings.web().title(), settings.web().refreshSeconds(), network,
                    new Locator(network), times, settings.boards().defaultDwellSeconds(), fares == null ? null : fares.get(),
                    savedLayout, now);
            writer.execute(() -> site.write("network.json", json));
        }
        webWrites++;
        String live = liveJson(now);
        writer.execute(() -> site.write("live.json", live));
    }

    private void refreshMap() {
        MapLayer layer = map;
        if (layer == null) {
            return;
        }
        Network network = store.network();
        try {
            if (mapDirty || drawnPathsVersion != paths.version() || layer.wantsNetwork()) {
                layer.showNetwork(network, paths, railGraph(), new Locator(network));
                mapDirty = false;
                drawnPathsVersion = paths.version();
            }
            List<MapLayer.TrainMarker> markers = new ArrayList<>();
            for (TrainHandle train : trains.loadedTrains()) {
                TrainView view = view(train.name()).orElse(null);
                Location head = view == null ? null : train.headLocation();
                if (head == null || head.getWorld() == null) {
                    continue;
                }
                String next = view.nextStationId().map(network::stationName).orElse("");
                String label = view.line().shortName() + " " + view.service().name() + " » " + view.destinationName(network);
                String detail = view.completed() ? "Not in service"
                        : view.atStop() && view.currentStationId().isPresent() ? "At " + network.stationName(view.currentStationId().get())
                        : next.isEmpty() ? "" : "Next: " + next
                                + (view.late() ? " (delayed)" : view.etaNext().isPresent()
                                ? " in " + (view.approximate() ? "about " : "") + plainDuration(view.etaNext().getAsDouble()) : "");
                markers.add(new MapLayer.TrainMarker(train.name(), head.getWorld().getName(),
                        head.getX(), head.getY(), head.getZ(), label, detail, view.line().color(), view.line().id(),
                        view.held() || view.holdReason() != null));
            }
            List<MapLayer.StationLive> stations = new ArrayList<>();
            for (Station station : network.stations().values()) {
                List<MapLayer.DepartureLine> lines = new ArrayList<>();
                for (Departures.Departure departure : departures(station.id(), platform -> true)) {
                    if (lines.size() >= 4) {
                        break;
                    }
                    Line line = network.line(departure.service().key().lineId()).orElse(null);
                    String time = departure.status() == Departures.Status.BOARDING ? "Boarding"
                            : departure.late() ? "Delayed"
                            : departure.etaSeconds().isPresent()
                                    ? (departure.approximate() ? "~" : "") + plainDuration(departure.etaSeconds().getAsDouble())
                            : "Expected";
                    lines.add(new MapLayer.DepartureLine(line == null ? "" : line.shortName(), line == null ? 0x888888 : line.color(),
                            departure.service().destinationFrom(departure.stopIndex()).map(stop -> network.stationName(stop.stationId()))
                                    .orElse(departure.service().name()), departure.platformId(), time));
                }
                stations.add(new MapLayer.StationLive(station.id(), lines));
            }
            layer.showLive(markers, stations);
        } catch (RuntimeException | LinkageError exception) {
            logger.log(Level.WARNING, layer.name() + " update failed; map output disabled until reload", exception);
            map = null;
            try {
                layer.close();
            } catch (RuntimeException | LinkageError ignored) {
                // Already failing; nothing more to do.
            }
        }
    }

    private String plainDuration(double seconds) {
        return net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText().serialize(messages.duration(seconds));
    }

    private void expireJourneys() {
        Set<String> loaded = trains.loadedTrains().stream().map(TrainHandle::name).collect(Collectors.toSet());
        tracker.expire(clock.instant().minus(JOURNEY_EXPIRY), loaded::contains);
    }

    /**
     * Keeps what holds trains apart over a plugin reload or a restart: which train is in each
     * block, and the dispatcher's holds. Without it the next ATCS would let a train waiting at a
     * block entry into a block another train is still in, and would let held trains go.
     */
    private void saveDispatchState() {
        List<Map<String, Object>> inside = new ArrayList<>();
        blocks.all().forEach((block, occupancy) -> inside.add(Map.of("block", block, "train", occupancy.trainId(),
                "since", occupancy.since().toString())));
        List<Map<String, Object>> held = new ArrayList<>();
        control.manualHolds().forEach((train, reason) -> held.add(Map.of("train", train, "reason", reason)));
        List<Map<String, Object>> trips = new ArrayList<>();
        for (JourneyTracker.Running running : tracker.running()) {
            Map<String, Object> trip = new java.util.LinkedHashMap<>();
            trip.put("train", running.trainId());
            trip.put("service", running.service().toString());
            putText(trip, "resolved", running.resolved());
            trip.put("completed", running.completed());
            trip.put("index", running.lastIndex());
            putText(trip, "platform", running.lastPlatform());
            putText(trip, "station", running.lastStation());
            putText(trip, "departed", running.departedAt());
            putText(trip, "timed-from", running.segmentStart());
            trip.put("at-start", running.startPending());
            trip.put("skips", List.copyOf(running.skips()));
            putText(trip, "track", givenTracks.get(running.trainId()));
            trips.add(trip);
        }
        try {
            if (inside.isEmpty() && held.isEmpty() && trips.isEmpty()) {
                Files.deleteIfExists(dispatchFile);
                return;
            }
            YamlConfiguration yaml = new YamlConfiguration();
            yaml.options().setHeader(List.of("Blocks, dispatcher holds and trains between two stops when ATCS stopped; read once when it starts again."));
            yaml.set("saved", clock.instant().toString());
            yaml.set("blocks", inside);
            yaml.set("holds", held);
            yaml.set("trips", trips);
            Files2.writeAtomically(dispatchFile, yaml.saveToString());
        } catch (IOException exception) {
            logger.log(Level.WARNING, "Could not save " + dispatchFile.getFileName(), exception);
        }
    }

    private static void putText(Map<String, Object> map, String key, @Nullable Object value) {
        if (value != null) {
            map.put(key, value.toString());
        }
    }

    private static @Nullable String text(Map<?, ?> map, String key) {
        Object value = map.get(key);
        return value == null ? null : value.toString();
    }

    private static @Nullable Instant instant(Map<?, ?> map, String key) {
        String value = text(map, key);
        try {
            return value == null ? null : Instant.parse(value);
        } catch (java.time.format.DateTimeParseException exception) {
            return null;
        }
    }

    /**
     * Takes up the trips of trains that were between two stops. Without this a train is on no trip until its next stop,
     * and whoever asks for its next stop at a junction is told the first one of its service, back where it came from.
     */
    private void loadTrips(YamlConfiguration yaml) {
        Instant now = clock.instant();
        Instant saved = instant(Map.of("saved", yaml.getString("saved", "")), "saved");
        boolean timed = saved != null && Duration.between(saved, now).compareTo(TIMED_GAP) < 0;
        Network network = store.network();
        int taken = 0;
        for (Map<?, ?> entry : yaml.getMapList("trips")) {
            String train = text(entry, "train");
            String service = text(entry, "service");
            if (train == null || service == null || !trains.nameTaken(train)) {
                continue;
            }
            try {
                String resolved = text(entry, "resolved");
                String platform = text(entry, "platform");
                Set<String> skips = entry.get("skips") instanceof List<?> list ? list.stream().map(String::valueOf).collect(Collectors.toSet()) : Set.of();
                JourneyTracker.Running running = new JourneyTracker.Running(train, ServiceKey.parse(service), resolved == null ? null : ServiceKey.parse(resolved),
                        Boolean.parseBoolean(text(entry, "completed")), entry.get("index") instanceof Number index ? index.intValue() : -1,
                        platform == null ? null : PlatformRef.parse(platform), text(entry, "station"), instant(entry, "departed"),
                        timed ? instant(entry, "timed-from") : null, Boolean.parseBoolean(text(entry, "at-start")), skips);
                if (tracker.resume(running, network, now)) {
                    taken++;
                    String track = text(entry, "track");
                    if (track != null) {
                        givenTracks.put(train, PlatformRef.parse(track));
                    }
                }
            } catch (IllegalArgumentException exception) {
                logger.warning("Could not take up the trip of " + train + ": " + exception.getMessage());
            }
        }
        if (taken > 0) {
            logger.info("Took up the trips of " + taken + " train(s) between two stops");
        }
    }

    /** Takes back the blocks, holds and trips of trains that are still there, once; see {@link #saveDispatchState}. */
    private void loadDispatchState() {
        if (!Files.exists(dispatchFile)) {
            return;
        }
        YamlConfiguration yaml = readYaml(dispatchFile);
        for (Map<?, ?> entry : yaml.getMapList("blocks")) {
            Object block = entry.get("block");
            Object train = entry.get("train");
            if (block == null || train == null || !trains.nameTaken(train.toString())) {
                continue;
            }
            Instant since;
            try {
                since = Instant.parse(String.valueOf(entry.get("since")));
            } catch (java.time.format.DateTimeParseException exception) {
                since = clock.instant();
            }
            blocks.force(block.toString(), train.toString(), since);
        }
        for (Map<?, ?> entry : yaml.getMapList("holds")) {
            Object train = entry.get("train");
            if (train != null && trains.nameTaken(train.toString())) {
                Object reason = entry.get("reason");
                control.holdByHand(train.toString(), reason == null ? "" : reason.toString());
            }
        }
        loadTrips(yaml);
        try {
            Files.delete(dispatchFile);
        } catch (IOException exception) {
            logger.log(Level.WARNING, "Could not remove " + dispatchFile.getFileName(), exception);
        }
    }

    private void loadData() {
        times.load(readYaml(timingsFile));
        paths.load(readYaml(pathsFile));
        trips.load(readYaml(tripsFile));
        samples.load(readYaml(samplesFile));
        savedLayout = readLayout();
    }

    /**
     * The saved diagram layout: {@code stations: {id: [column, row]}} and {@code arrangement}, as
     * the website or the editor saved it, so the diagram starts from where it was.
     */
    private @Nullable Map<String, Object> readLayout() {
        if (!Files.exists(layoutFile)) {
            return null;
        }
        YamlConfiguration yaml = readYaml(layoutFile);
        Map<String, Object> layout = new LinkedHashMap<>();
        Map<String, Object> stations = new LinkedHashMap<>();
        ConfigurationSection section = yaml.getConfigurationSection("stations");
        if (section != null) {
            for (String id : section.getKeys(false)) {
                List<Integer> cell = section.getIntegerList(id);
                if (cell.size() == 2) {
                    stations.put(id, List.of(cell.get(0), cell.get(1)));
                }
            }
        }
        if (stations.isEmpty()) {
            return null;
        }
        layout.put("stations", stations);
        if (yaml.isList("arrangement")) {
            layout.put("arrangement", yaml.getList("arrangement"));
        }
        return layout;
    }

    /** The saved diagram layout ({@code stations: {id: [column, row]}, arrangement}), or null. */
    public @Nullable Map<String, Object> savedLayout() {
        return savedLayout;
    }

    /** Writes the diagram layout the editor sends, and hands it to the website on its next refresh. */
    public void saveLayout(Map<String, List<Integer>> stations, @Nullable List<Object> arrangement) throws IOException {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.options().setHeader(List.of("The website's diagram layout, saved so adding a station moves one station, not the whole",
                "diagram. Written by the web editor; safe to delete."));
        ConfigurationSection section = yaml.createSection("stations");
        stations.forEach(section::set);
        if (arrangement != null) {
            yaml.set("arrangement", arrangement);
        }
        Files.createDirectories(layoutFile.getParent());
        Files.writeString(layoutFile, yaml.saveToString(), StandardCharsets.UTF_8);
        savedLayout = readLayout();
        webDirty = true;
    }

    private YamlConfiguration readYaml(Path file) {
        YamlConfiguration yaml = new YamlConfiguration();
        if (Files.exists(file)) {
            try {
                yaml.loadFromString(Files.readString(file, StandardCharsets.UTF_8));
            } catch (IOException | InvalidConfigurationException exception) {
                logger.warning("Ignoring unreadable " + file.getFileName() + " (it will be relearned): "
                        + exception.getMessage());
            }
        }
        return yaml;
    }

    private void saveData(boolean async) {
        Map<Path, String> pending = new HashMap<>();
        if (times.dirty()) {
            YamlConfiguration yaml = new YamlConfiguration();
            yaml.options().setHeader(List.of("Learned automatically by ATCS. Safe to delete; it is relearned."));
            times.save(yaml);
            pending.put(timingsFile, yaml.saveToString());
        }
        if (paths.dirty()) {
            YamlConfiguration yaml = new YamlConfiguration();
            yaml.options().setHeader(List.of("Recorded automatically by ATCS. Safe to delete; it is recorded again."));
            paths.save(yaml);
            pending.put(pathsFile, yaml.saveToString());
        }
        if (trips.dirty()) {
            YamlConfiguration yaml = new YamlConfiguration();
            yaml.options().setHeader(List.of("Train trips observed by ATCS, used by /atcs import services. Safe to delete."));
            trips.save(yaml);
            pending.put(tripsFile, yaml.saveToString());
        }
        if (samples.dirty()) {
            YamlConfiguration yaml = new YamlConfiguration();
            yaml.options().setHeader(List.of("Arrival estimates scored against real arrivals, for /atcs timing report. Safe to delete."));
            samples.save(yaml);
            pending.put(samplesFile, yaml.saveToString());
        }
        if (pending.isEmpty()) {
            return;
        }
        Runnable write = () -> pending.forEach((file, content) -> {
            try {
                Files2.writeAtomically(file, content);
            } catch (IOException exception) {
                logger.log(Level.WARNING, "Could not save " + file.getFileName(), exception);
            }
        });
        if (async && !writer.isShutdown()) {
            writer.execute(write);
        } else {
            write.run();
        }
    }

    /** Positions of stations and stops, from bound triggers and observed ATCS stop signs. */
    private final class Locator implements StationLocator {
        private final Network network;

        private Locator(Network network) {
            this.network = network;
        }

        @Override
        public Optional<BlockPos> station(Station station) {
            Optional<BlockPos> configured = station.markerPosition();
            if (configured.isPresent()) {
                return configured;
            }
            Set<BlockPos> observed = observedTriggers.get(station.id());
            return observed == null || observed.isEmpty() ? Optional.empty() : Optional.of(observed.iterator().next());
        }

        @Override
        public Optional<BlockPos> stop(Station station, Stop stop) {
            if (stop.platformId() != null) {
                Optional<BlockPos> platform = station.platform(stop.platformId())
                        .flatMap(value -> value.triggers().stream().findFirst());
                if (platform.isPresent()) {
                    return platform;
                }
            }
            return station(station);
        }

        private List<BlockPos> positions(Stop stop) {
            Station station = network.station(stop.stationId()).orElse(null);
            if (station == null) {
                return List.of();
            }
            List<BlockPos> result = new ArrayList<>();
            for (Platform platform : station.platforms().values()) {
                if (stop.platformId() == null || stop.platforms().contains(platform.id())) {
                    result.addAll(platform.triggers());
                }
            }
            if (result.isEmpty()) {
                result.addAll(observedTriggers.getOrDefault(station.id(), Set.of()));
            }
            return result;
        }
    }
}
