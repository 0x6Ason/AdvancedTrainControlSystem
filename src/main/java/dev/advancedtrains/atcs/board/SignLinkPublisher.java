package dev.advancedtrains.atcs.board;

import com.bergerkiller.bukkit.sl.API.Variables;
import dev.advancedtrains.atcs.config.Messages;
import dev.advancedtrains.atcs.network.Network;
import dev.advancedtrains.atcs.network.Station;
import dev.advancedtrains.atcs.operation.Departures;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Publishes upcoming departures as SignLink variables with names short enough to type on a sign,
 * for example {@code %gb.1t%} or {@code %gb.p3.1d%} (see {@link DepartureVariables}). Only loaded
 * when SignLink is installed.
 */
public final class SignLinkPublisher {
    private static final PlainTextComponentSerializer PLAIN = PlainTextComponentSerializer.plainText();
    /** The value of every variable that is set, by the station it is about. */
    private final Map<String, Map<String, String>> published = new HashMap<>();

    /** @param stations the stations whose variables are set this time */
    public void publish(Network network, Messages messages, int perList, Predicate<String> stations,
                        Function<String, List<Departures.Departure>> departures) {
        for (Station station : network.stations().values()) {
            if (stations.test(station.id())) {
                set(station.id(), DepartureVariables.values(network, station, perList, departures,
                        seconds -> PLAIN.serialize(messages.duration(seconds))));
            }
        }
        for (String gone : published.keySet().stream().filter(id -> network.station(id).isEmpty()).toList()) {
            set(gone, Map.of());
        }
    }

    public void clear() {
        published.values().forEach(values -> values.keySet().forEach(name -> Variables.get(name).set("")));
        published.clear();
    }

    /** Sets what changed; variables of platforms or ranks that no longer exist are emptied. */
    private void set(String stationId, Map<String, String> values) {
        Map<String, String> before = published.getOrDefault(stationId, Map.of());
        before.keySet().stream().filter(name -> !values.containsKey(name)).forEach(name -> Variables.get(name).set(""));
        values.forEach((name, value) -> {
            if (!value.equals(before.get(name))) {
                Variables.get(name).set(value);
            }
        });
        if (values.isEmpty()) {
            published.remove(stationId);
        } else {
            published.put(stationId, values);
        }
    }
}
