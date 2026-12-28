package dev.advancedtrains.atcs.display;

import dev.advancedtrains.atcs.network.Display;
import dev.advancedtrains.atcs.network.Line;
import dev.advancedtrains.atcs.network.Network;
import dev.advancedtrains.atcs.network.Platform;
import dev.advancedtrains.atcs.network.Service;
import dev.advancedtrains.atcs.network.Station;
import dev.advancedtrains.atcs.network.Stop;
import dev.advancedtrains.atcs.network.Transfer;
import org.jspecify.annotations.Nullable;

import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Works out what a wayfinding sign says from the network, so signs follow the railway as lines
 * and services change, and draws it with {@link WayfindingRenderer}:
 * <ul>
 *     <li>{@code platform}: the lines whose services stop at the sign's platforms and where they
 *     go from here, with what the platforms are called; before any service calls, just that. At a
 *     station where a train line may come in at any of several tracks, the name of the track with
 *     the bullets of its lines small under it;</li>
 *     <li>{@code lines}: every line at the station with its destinations and platforms, then the
 *     transfers to other stations with their lines and walking time;</li>
 *     <li>{@code exit}: "Exit" and the operator's note;</li>
 *     <li>{@code text}: the operator's words, {@code {line}} becoming that line's bullet and
 *     {@code |} starting the smaller second line.</li>
 * </ul>
 * A platform given a name of its own ("Track 13") is called by it. One known only by its number, as
 * at a subway station, is called by the lines that stop there: a subway platform is the uptown 1,
 * not "Platform 1".
 */
public final class WayfindingSigns {
    private static final Pattern TOKEN = Pattern.compile("\\{([^}]+)}");

    private WayfindingSigns() {
    }

    /** What a sign shows: its mode word. */
    public static String mode(Display display) {
        for (String mode : List.of("lines", "exit", "text", "pair", "platform")) {
            if (display.option(mode)) {
                return mode;
            }
        }
        return display.platforms().isEmpty() ? "lines" : "platform";
    }

    public static WayfindingRenderer.Arrow arrow(Display display) {
        for (WayfindingRenderer.Arrow arrow : WayfindingRenderer.Arrow.values()) {
            if (arrow != WayfindingRenderer.Arrow.NONE && display.option(arrow.key())) {
                return arrow;
            }
        }
        return WayfindingRenderer.Arrow.NONE;
    }

    public static BufferedImage draw(Display display, Network network, Station station, int width, int height) {
        WayfindingRenderer.Arrow arrow = arrow(display);
        return switch (mode(display)) {
            case "exit" -> WayfindingRenderer.direction(arrow, List.of(), "Exit", display.note(), width, height);
            case "text" -> text(network, display.note() == null ? station.name() : display.note(), arrow, width, height);
            case "platform" -> platform(network, station, display.platforms(), arrow, width, height);
            case "pair" -> pair(network, station, display.platforms(), width, height);
            default -> WayfindingRenderer.panel(station.name(), network.transfersAt(station.id()).isEmpty() ? "Lines" : "Lines and transfers",
                    lines(network, station), width, height);
        };
    }

    // ---------------------------------------------------------------- platform

    static BufferedImage platform(Network network, Station station, List<String> platforms, WayfindingRenderer.Arrow arrow,
                                  int width, int height) {
        if (split(station, platforms, width, height)) {
            return WayfindingRenderer.split(arrow, side(network, station, platforms.get(0), platforms, width, height),
                    side(network, station, platforms.get(1), platforms, width, height), width, height);
        }
        WayfindingRenderer.Side content = platformContent(network, station, platforms);
        return WayfindingRenderer.direction(arrow, content, width, height);
    }

    /**
     * Whether a sign to two tracks with names of their own ("Track 13", "Track 14"), long enough,
     * shows each on its own half, the first on the left as the rider sees them: so the empty track
     * is still named and the line plainly belongs to its track. Subway platforms, known by their
     * lines, keep one row.
     */
    static boolean split(Station station, List<String> platforms, int width, int height) {
        return platforms.size() == 2 && platforms.stream().allMatch(id -> named(station, id)) && (double) width / height >= 3.0;
    }

    /** What a platform sign shows: the bullets, "to" its destinations (or its name) and the track names under it. */
    static WayfindingRenderer.Side platformContent(Network network, Station station, List<String> platforms) {
        if (shared(network, station, platforms)) {
            return new WayfindingRenderer.Side(callingMarks(network, station.id(), platforms, List.of(), null), platformNames(station, platforms), null, true);
        }
        Set<String> lineIds = new LinkedHashSet<>();
        Set<String> destinations = new LinkedHashSet<>();
        Set<String> used = new LinkedHashSet<>();
        for (Service service : network.services()) {
            int index = callingIndex(service, station.id(), platforms);
            if (index < 0 || !nameable(network, service, station.id(), platforms)) {
                continue;
            }
            lineIds.add(service.key().lineId());
            service.stop(index).platforms().stream().filter(platforms::contains).forEach(used::add);
            service.destinationFrom(index).filter(stop -> !stop.stationId().equals(station.id()))
                    .ifPresent(stop -> destinations.add(network.stationName(stop.stationId())));
        }
        List<WayfindingRenderer.Mark> marks = callingMarks(network, station.id(), platforms, null);
        // A sign over the stairs to two tracks, only one of them in use, names that one: "Tracks 13
        // & 14" under "to 1st Street St." would send riders for an empty track.
        List<String> named = used.isEmpty() ? platforms : platforms.stream().filter(used::contains).toList();
        String label = label(network, station, named, lineIds);
        if (marks.isEmpty() || destinations.isEmpty()) {
            return new WayfindingRenderer.Side(marks, label.isEmpty() ? station.name() : label, null);
        }
        return new WayfindingRenderer.Side(marks, "to " + joinAnd(new ArrayList<>(destinations)), label.isEmpty() ? null : label);
    }

    /** Whether a platform has a name of its own ("Track 13") rather than only its number. */
    static boolean named(Station station, String platformId) {
        return station.platform(platformId).map(platform -> !platform.name().isEmpty()).orElse(false);
    }

    /**
     * What a sign calls these platforms: the names given to them ("Tracks 13 & 14"); for platforms
     * known only by their numbers, the names of the lines that stop there ("Line 1 Underground");
     * before any line stops there, "Platforms 1 & 2". Nothing for no platforms (the whole station).
     */
    static String label(Network network, Station station, List<String> platforms, Set<String> lineIds) {
        if (platforms.isEmpty()) {
            return "";
        }
        List<String> named = platforms.stream().filter(id -> named(station, id)).toList();
        if (!named.isEmpty()) {
            return platformNames(station, named);
        }
        List<String> lines = lineNames(network, lineIds);
        if (!lines.isEmpty()) {
            return joinAnd(lines);
        }
        return joinNames(platforms.stream().map(id -> "Platform " + station.platform(id).map(Platform::displayName).orElse(id)).toList());
    }

    private static List<String> lineNames(Network network, Set<String> lineIds) {
        List<String> names = new ArrayList<>();
        for (Line line : network.lines().values()) {
            if (lineIds.contains(line.id())) {
                names.add(line.name().isBlank() ? line.shortName() : line.name());
            }
        }
        return names;
    }

    /**
     * Whether a sign may name this service at the tracks it points to. A train line whose stop names
     * several tracks (gc:11/12/13) comes in at any of them, so a sign to one of them would send its
     * riders to the wrong track as often as not: they find it on the departure board, and the sign
     * keeps to the track's name. A sign covering all of them, or the whole station, may name it. A
     * subway line that alternates between two tracks is still named at both.
     */
    static boolean nameable(Network network, Service service, String stationId, List<String> platforms) {
        if (platforms.isEmpty() || !network.line(service.key().lineId()).map(line -> line.kind() == Line.Kind.TRAIN).orElse(false)) {
            return true;
        }
        int index = callingIndex(service, stationId, platforms);
        return index < 0 || !service.stop(index).hasChoice() || platforms.containsAll(service.stop(index).platforms());
    }

    /**
     * Whether a sign to these tracks says only which track it is, with the bullets of the lines that may come in
     * there small under its name. So it is at a station where some train line takes any of several tracks and the
     * sign does not cover all of them: which track the next train has, and where it goes, is on the departure board.
     * Every sign to a track there looks the same, also where one line has the track to itself.
     */
    static boolean shared(Network network, Station station, List<String> platforms) {
        if (platforms.isEmpty() || !platforms.stream().allMatch(id -> named(station, id))) {
            return false;
        }
        for (Service service : network.services()) {
            if (network.line(service.key().lineId()).map(line -> line.kind() != Line.Kind.TRAIN).orElse(true)) {
                continue;
            }
            for (int index = 0; index < service.size(); index++) {
                Stop stop = service.stop(index);
                if (stop.stops() && stop.stationId().equals(station.id()) && stop.hasChoice() && !platforms.containsAll(stop.platforms())) {
                    return true;
                }
            }
        }
        return false;
    }

    /** The index of the service's first call at the station on one of the platforms, or -1. */
    static int callingIndex(Service service, String stationId, List<String> platforms) {
        for (int index = 0; index < service.size(); index++) {
            Stop stop = service.stop(index);
            if (!stop.stops() || !stop.stationId().equals(stationId)) {
                continue;
            }
            // A stop naming several tracks (gc:14/15) calls at each of them, not only the first.
            if (platforms.isEmpty() || stop.platforms().stream().anyMatch(platforms::contains)) {
                return index;
            }
        }
        return -1;
    }

    private static final Pattern NUMBERED = Pattern.compile("(?i)^(track|platform|stand|bay)\\s+(\\S+)$");

    /** "Track 13" and "Track 14" read "Tracks 13 & 14"; other names are joined with "&". */
    static String platformNames(Station station, List<String> platforms) {
        List<String> names = new ArrayList<>();
        for (String id : platforms) {
            station.platform(id).map(Platform::displayName).ifPresent(names::add);
        }
        return joinNames(names);
    }

    /** "Track 13" and "Track 14" read "Tracks 13 & 14"; other names are joined with "&". */
    static String joinNames(List<String> names) {
        if (names.size() > 1) {
            String word = null;
            List<String> numbers = new ArrayList<>();
            for (String name : names) {
                Matcher m = NUMBERED.matcher(name);
                if (!m.matches() || (word != null && !word.equalsIgnoreCase(m.group(1)))) {
                    word = null;
                    break;
                }
                word = m.group(1);
                numbers.add(m.group(2));
            }
            if (word != null) {
                return word + "s " + joinAnd(numbers);
            }
        }
        return joinAnd(names);
    }

    /** The number of a "Track 21" style name, for narrow signs; the whole name otherwise. */
    static String shortName(String name) {
        Matcher m = NUMBERED.matcher(name);
        return m.matches() ? m.group(2) : name;
    }

    static String joinAnd(List<String> names) {
        if (names.size() <= 2) {
            return String.join(" & ", names);
        }
        return String.join(", ", names.subList(0, names.size() - 1)) + " & " + names.get(names.size() - 1);
    }

    // ---------------------------------------------------------------- pair

    /** Two platforms, the first to the left and the second to the right, as over an island. */
    static BufferedImage pair(Network network, Station station, List<String> platforms, int width, int height) {
        WayfindingRenderer.Side left = side(network, station, platforms.isEmpty() ? null : platforms.get(0), platforms, width, height);
        WayfindingRenderer.Side right = side(network, station, platforms.size() < 2 ? null : platforms.get(1), platforms, width, height);
        return WayfindingRenderer.pair(left, right, width, height);
    }

    static WayfindingRenderer.Side side(Network network, Station station, @Nullable String platform, int width, int height) {
        return side(network, station, platform, platform == null ? List.of() : List.of(platform), width, height);
    }

    /** One half of a sign to {@code covered}: what it says of {@code platform}. */
    static WayfindingRenderer.Side side(Network network, Station station, @Nullable String platform, List<String> covered,
                                        int width, int height) {
        if (platform == null) {
            return new WayfindingRenderer.Side(List.of(), "", null);
        }
        String number = station.platform(platform).map(Platform::displayName).orElse(platform);
        boolean own = named(station, platform);
        boolean narrow = (double) width / height < 3.0;
        if (!narrow && shared(network, station, covered)) {
            return new WayfindingRenderer.Side(callingMarks(network, station.id(), List.of(platform), List.of(), null), number, null, true);
        }
        Set<String> lineIds = new LinkedHashSet<>();
        Set<String> destinations = new LinkedHashSet<>();
        for (Service service : network.services()) {
            int index = callingIndex(service, station.id(), List.of(platform));
            if (index < 0 || !nameable(network, service, station.id(), covered)) {
                continue;
            }
            lineIds.add(service.key().lineId());
            service.destinationFrom(index).filter(stop -> !stop.stationId().equals(station.id()))
                    .ifPresent(stop -> destinations.add(network.stationName(stop.stationId())));
        }
        List<WayfindingRenderer.Mark> marks = callingMarks(network, station.id(), List.of(platform), covered, null);
        String name = label(network, station, List.of(platform), lineIds);
        if (narrow) {
            // A pylon has room for one thing each way: the track's number, or a subway platform's bullet.
            List<WayfindingRenderer.Mark> first = marks.size() > 1 ? marks.subList(0, 1) : marks;
            return new WayfindingRenderer.Side(first, own ? shortName(name) : marks.isEmpty() ? number : "", null);
        }
        if (destinations.isEmpty()) {
            return new WayfindingRenderer.Side(marks, name, null);
        }
        return new WayfindingRenderer.Side(marks, "to " + joinAnd(new ArrayList<>(destinations)), name);
    }

    // ---------------------------------------------------------------- lines and transfers

    static List<WayfindingRenderer.Row> lines(Network network, Station station) {
        List<WayfindingRenderer.Row> rows = new ArrayList<>();
        for (Line line : network.linesCallingAt(station.id())) {
            Set<String> destinations = new LinkedHashSet<>();
            // Only platforms with names of their own are listed: the row is already the line.
            Set<String> platformIds = new LinkedHashSet<>();
            for (Service service : line.services().values()) {
                int index = callingIndex(service, station.id(), List.of());
                if (index < 0) {
                    continue;
                }
                for (String platform : service.stop(index).platforms()) {
                    if (named(station, platform)) {
                        platformIds.add(platform);
                    }
                }
                service.destinationFrom(index).filter(next -> !next.stationId().equals(station.id()))
                        .ifPresent(next -> destinations.add("to " + network.stationName(next.stationId())));
            }
            String text = destinations.isEmpty() ? line.name() : "to " + joinAnd(destinations.stream().map(d -> d.substring(3)).toList());
            rows.add(new WayfindingRenderer.Row(callingMarks(network, station.id(), List.of(), line.id()), text,
                    platformIds.isEmpty() ? null : platformNames(station, new ArrayList<>(platformIds)), false));
        }
        List<Transfer> transfers = network.transfersAt(station.id());
        if (!transfers.isEmpty()) {
            rows.add(WayfindingRenderer.Row.heading("Transfer"));
            for (Transfer transfer : transfers) {
                String other = transfer.other(station.id());
                List<WayfindingRenderer.Mark> marks = callingMarks(network, other, List.of(), null);
                String note = transfer.walk() == null ? null
                        : Math.max(1, (int) Math.ceil(transfer.walk() / 60.0)) + " min walk" + (transfer.outside() ? ", outside" : "");
                rows.add(new WayfindingRenderer.Row(marks, network.stationName(other), note, false));
            }
        }
        if (rows.isEmpty()) {
            rows.add(new WayfindingRenderer.Row(List.of(), "No trains call here yet", null, false));
        }
        return rows;
    }

    // ---------------------------------------------------------------- text

    static BufferedImage text(Network network, String words, WayfindingRenderer.Arrow arrow, int width, int height) {
        Set<String> lineIds = new LinkedHashSet<>();
        Matcher matcher = TOKEN.matcher(words);
        StringBuilder plain = new StringBuilder();
        while (matcher.find()) {
            line(network, matcher.group(1)).ifPresent(line -> lineIds.add(line.id()));
            matcher.appendReplacement(plain, "");
        }
        matcher.appendTail(plain);
        String[] parts = plain.toString().split("\\|", 2);
        String main = parts[0].strip().replaceAll("\\s+", " ");
        String note = parts.length > 1 && !parts[1].isBlank() ? parts[1].strip().replaceAll("\\s+", " ") : null;
        return WayfindingRenderer.direction(arrow, marks(network, lineIds), main, note, width, height);
    }

    private static java.util.Optional<Line> line(Network network, String reference) {
        String wanted = reference.strip().toLowerCase(Locale.ROOT);
        java.util.Optional<Line> byId = network.line(wanted);
        if (byId.isPresent()) {
            return byId;
        }
        return network.lines().values().stream().filter(line -> line.shortName().equalsIgnoreCase(wanted)).findFirst();
    }

    // ---------------------------------------------------------------- bullets

    private static List<WayfindingRenderer.Mark> marks(Network network, Set<String> lineIds) {
        List<WayfindingRenderer.Mark> marks = new ArrayList<>();
        for (Line line : network.lines().values()) {
            if (lineIds.contains(line.id())) {
                marks.add(mark(line));
            }
        }
        return marks;
    }

    private static WayfindingRenderer.Mark mark(Line line) {
        return new WayfindingRenderer.Mark(line.shortName(), line.color());
    }

    /**
     * The bullets of the lines whose trains call at these platforms of the station (any platform
     * when none are given; one line only when {@code lineId} is given): a disc where its locals
     * stop, a diamond where its expresses do, both where both do, as on New York's signs.
     */
    static List<WayfindingRenderer.Mark> callingMarks(Network network, String stationId, List<String> platforms,
                                                      @Nullable String lineId) {
        return callingMarks(network, stationId, platforms, platforms, lineId);
    }

    /** As above, on a sign that points to {@code covered} and speaks of {@code platforms} here. */
    private static List<WayfindingRenderer.Mark> callingMarks(Network network, String stationId, List<String> platforms,
                                                              List<String> covered, @Nullable String lineId) {
        java.util.Map<String, boolean[]> kinds = new java.util.HashMap<>();
        for (Service service : network.services()) {
            if (lineId != null && !service.key().lineId().equals(lineId) || callingIndex(service, stationId, platforms) < 0
                    || !nameable(network, service, stationId, covered)) {
                continue;
            }
            boolean express = dev.advancedtrains.atcs.network.ServicePatterns.express(network, service.key());
            kinds.computeIfAbsent(service.key().lineId(), ignored -> new boolean[2])[express ? 1 : 0] = true;
        }
        List<WayfindingRenderer.Mark> marks = new ArrayList<>();
        for (Line line : network.lines().values()) {
            boolean[] kind = kinds.get(line.id());
            if (kind == null) {
                continue;
            }
            if (kind[0]) {
                marks.add(mark(line));
            }
            if (kind[1]) {
                marks.add(new WayfindingRenderer.Mark(line.shortName(), line.color(), true));
            }
        }
        return marks;
    }

    /** Words a sign's note may hold, for the command's help. */
    public static @Nullable String describe(Display display) {
        return mode(display) + (arrow(display) == WayfindingRenderer.Arrow.NONE ? "" : ", " + arrow(display).key());
    }
}
