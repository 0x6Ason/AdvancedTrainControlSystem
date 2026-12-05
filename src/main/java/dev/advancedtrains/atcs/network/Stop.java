package dev.advancedtrains.atcs.network;

import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One entry in a service's stop list.
 *
 * <p>Text form: {@code station}, {@code station:platform}, and a leading {@code ~} for a station
 * the service runs through without stopping, for example {@code ~nerdy}. A stop may name several
 * tracks a train can be given, the way a terminus gives each arriving train a free one:
 * {@code gc:11-18} for a run of numbered tracks or {@code gc:11/12/14}; the first is the one a
 * train takes when all are free.
 *
 * @param stationId  the station
 * @param platformId the planned platform (the first of several), or {@code null} for any platform of the station
 * @param pass       {@code true} when the service runs through without stopping
 * @param others     further platforms a train may be given instead of {@code platformId}
 */
public record Stop(String stationId, @Nullable String platformId, boolean pass, List<String> others) {

    private static final Pattern RANGE = Pattern.compile("(\\d+)-(\\d+)");
    /** A run of tracks may name at most this many. */
    static final int MAX_TRACKS = 64;

    public Stop {
        stationId = Ids.normalize("station", stationId);
        if (platformId != null) {
            platformId = Ids.normalize("platform", platformId);
        }
        List<String> normalized = new ArrayList<>();
        for (String other : others == null ? List.<String>of() : others) {
            String id = Ids.normalize("platform", other);
            if (!id.equals(platformId) && !normalized.contains(id)) {
                normalized.add(id);
            }
        }
        if (platformId == null && !normalized.isEmpty()) {
            throw new IllegalArgumentException("A stop naming other tracks needs a first one");
        }
        others = List.copyOf(normalized);
    }

    public Stop(String stationId, @Nullable String platformId, boolean pass) {
        this(stationId, platformId, pass, List.of());
    }

    public static Stop of(String stationId) {
        return new Stop(stationId, null, false);
    }

    public static Stop parse(String text) {
        Objects.requireNonNull(text, "text");
        String value = text.strip();
        boolean pass = value.startsWith("~");
        if (pass) {
            value = value.substring(1).strip();
        }
        int colon = value.indexOf(':');
        if (colon < 0) {
            return new Stop(value, null, pass);
        }
        String station = value.substring(0, colon);
        String platforms = value.substring(colon + 1).strip();
        List<String> tracks = new ArrayList<>();
        for (String part : platforms.split("/")) {
            Matcher range = RANGE.matcher(part.strip());
            if (range.matches()) {
                int from = Integer.parseInt(range.group(1));
                int to = Integer.parseInt(range.group(2));
                if (to < from || to - from >= MAX_TRACKS) {
                    throw new IllegalArgumentException("'" + part + "' is not a run of tracks, for example 11-18");
                }
                for (int track = from; track <= to; track++) {
                    tracks.add(Integer.toString(track));
                }
            } else if (!part.isBlank()) {
                tracks.add(part.strip());
            }
        }
        if (tracks.isEmpty()) {
            return new Stop(station, null, pass);
        }
        return new Stop(station, tracks.get(0), pass, tracks.subList(1, tracks.size()));
    }

    /** The platforms a train calling here may use, the planned one first; empty for any. */
    public List<String> platforms() {
        if (platformId == null) {
            return List.of();
        }
        List<String> all = new ArrayList<>();
        all.add(platformId);
        all.addAll(others);
        return all;
    }

    /** Whether trains here are given one of several tracks. */
    public boolean hasChoice() {
        return !others.isEmpty();
    }

    /** Whether a train observed at {@code platform} is at this stop. Any platform of the station counts. */
    public boolean isAt(PlatformRef platform) {
        return stationId.equals(platform.stationId());
    }

    public boolean stops() {
        return !pass;
    }

    public String format() {
        return (pass ? "~" : "") + stationId + (platformId == null ? "" : ":" + formatPlatforms());
    }

    /** {@code 11-18} for a run of numbered tracks in order, else the tracks joined by {@code /}. */
    private String formatPlatforms() {
        List<String> all = platforms();
        if (all.size() > 2 && all.stream().allMatch(id -> id.matches("\\d+") && !id.startsWith("0"))) {
            boolean run = true;
            for (int index = 1; index < all.size() && run; index++) {
                run = Integer.parseInt(all.get(index)) == Integer.parseInt(all.get(index - 1)) + 1;
            }
            if (run) {
                return all.get(0) + "-" + all.get(all.size() - 1);
            }
        }
        return String.join("/", all);
    }

    @Override
    public String toString() {
        return format();
    }
}
