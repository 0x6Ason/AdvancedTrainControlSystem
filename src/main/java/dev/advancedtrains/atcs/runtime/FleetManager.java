package dev.advancedtrains.atcs.runtime;

import dev.advancedtrains.atcs.network.Network;
import dev.advancedtrains.atcs.network.Service;
import dev.advancedtrains.atcs.network.ServiceKey;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Decides when a service with a fleet needs another train: when fewer than the configured number
 * exist and the spacing interval has passed since the last spawn attempt.
 */
public final class FleetManager {
    private final Map<ServiceKey, Instant> lastAttempt = new HashMap<>();

    /** Services that are short of trains and allowed to spawn now. */
    public List<Service> due(Network network, Map<ServiceKey, Integer> trainsInService, Instant now) {
        return due(network, trainsInService, now, java.time.LocalTime.MIDNIGHT.plusHours(12));
    }

    /** Services that are short of trains for this time of day and allowed to spawn now. */
    public List<Service> due(Network network, Map<ServiceKey, Integer> trainsInService, Instant now, java.time.LocalTime timeOfDay) {
        List<Service> due = new ArrayList<>();
        for (Service service : network.services()) {
            if (service.fleet() == null) {
                continue;
            }
            if (count(network, service, trainsInService) >= service.fleet().target(timeOfDay)) {
                continue;
            }
            Instant last = lastAttempt.get(service.key());
            if (last != null && last.plus(service.fleet().every()).isAfter(now)) {
                continue;
            }
            due.add(service);
        }
        return due;
    }

    /**
     * The services whose trains a fleet counts: its own, and, where the services it continues as
     * lead back to it (trips that turn round for ever, such as a line with a loop at each end),
     * every service of that round. A fleet whose trains end their trips elsewhere counts its own.
     */
    public static Set<ServiceKey> members(Network network, Service service) {
        Set<ServiceKey> round = new LinkedHashSet<>();
        round.add(service.key());
        ServiceKey next = service.continuesAs();
        while (next != null && !round.contains(next)) {
            round.add(next);
            next = network.service(next).map(Service::continuesAs).orElse(null);
        }
        return Objects.equals(next, service.key()) ? round : Set.of(service.key());
    }

    /** How many of the counted trains belong to the fleet of {@code service}. */
    public static int count(Network network, Service service, Map<ServiceKey, Integer> trainsInService) {
        int total = 0;
        for (ServiceKey key : members(network, service)) {
            total += trainsInService.getOrDefault(key, 0);
        }
        return total;
    }

    /** Whether the service has more trains running than this time of day asks for. */
    public static boolean surplus(Service service, int running, java.time.LocalTime timeOfDay) {
        return service.fleet() != null && running > service.fleet().target(timeOfDay);
    }

    /** Records a spawn, or a failed attempt, so the next one waits for the interval. */
    public void attempted(ServiceKey service, Instant now) {
        lastAttempt.put(service, now);
    }

    public void forget(ServiceKey service) {
        lastAttempt.remove(service);
    }
}
