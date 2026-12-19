package dev.advancedtrains.atcs.network;

import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.ArrayList;

/**
 * What a service is to riders, read from the stop patterns of its line: an express runs through a
 * station that another service of the same line calls at between two of its own stops, going the
 * same way. The S express that leaves out 42 St South and Loop South is one; its locals are not.
 * Displays mark an express with a diamond bullet, as New York does.
 */
public final class ServicePatterns {
    /** Worked out once per network: networks are replaced, never changed. */
    private static final Map<Network, Set<ServiceKey>> EXPRESSES = Collections.synchronizedMap(new WeakHashMap<>());

    private ServicePatterns() {
    }

    public static boolean express(Network network, ServiceKey service) {
        return EXPRESSES.computeIfAbsent(network, ServicePatterns::expresses).contains(service);
    }

    static Set<ServiceKey> expresses(Network network) {
        Set<ServiceKey> expresses = new HashSet<>();
        for (Line line : network.lines().values()) {
            for (Service service : line.services().values()) {
                for (Service other : line.services().values()) {
                    if (other != service && skips(service, other)) {
                        expresses.add(service.key());
                        break;
                    }
                }
            }
        }
        return Set.copyOf(expresses);
    }

    /**
     * Whether {@code service} goes straight from one of its stops to the next past a station {@code other} calls at between them,
     * one that {@code service} never calls at: an express leaves stations out. Two loops running opposite ways reach each
     * other's next stop only the long way round, past stations both call at, and are not expresses.
     */
    static boolean skips(Service service, Service other) {
        List<Integer> mine = calling(service);
        Set<String> mineStations = new HashSet<>();
        for (int index : mine) {
            mineStations.add(service.stop(index).stationId());
        }
        int pairs = service.circular() ? mine.size() : mine.size() - 1;
        for (int pair = 0; pair < pairs; pair++) {
            String from = service.stop(mine.get(pair)).stationId();
            String to = service.stop(mine.get((pair + 1) % mine.size())).stationId();
            if (callsBetween(other, from, to, mineStations)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether the service calls at a station after calling at {@code from} and before calling at {@code to}, in its own order,
     * that the other service ({@code calledByOther} are its stations) never calls at.
     */
    private static boolean callsBetween(Service service, String from, String to, Set<String> calledByOther) {
        List<Integer> calls = calling(service);
        for (int start = 0; start < calls.size(); start++) {
            if (!service.stop(calls.get(start)).stationId().equals(from)) {
                continue;
            }
            int limit = service.circular() ? calls.size() : calls.size() - start;
            boolean left = false;
            for (int step = 1; step < limit; step++) {
                int at = start + step;
                if (!service.circular() && at >= calls.size()) {
                    break;
                }
                String station = service.stop(calls.get(at % calls.size())).stationId();
                if (station.equals(to)) {
                    if (left) {
                        return true;
                    }
                    break;
                }
                if (station.equals(from)) {
                    break;
                }
                if (!calledByOther.contains(station)) {
                    left = true;
                }
            }
        }
        return false;
    }

    private static List<Integer> calling(Service service) {
        List<Integer> indices = new ArrayList<>();
        for (int index = 0; index < service.size(); index++) {
            if (service.stop(index).stops()) {
                indices.add(index);
            }
        }
        return indices;
    }
}
