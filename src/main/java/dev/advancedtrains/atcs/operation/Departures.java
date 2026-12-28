package dev.advancedtrains.atcs.operation;

import dev.advancedtrains.atcs.network.Network;
import dev.advancedtrains.atcs.network.Service;
import dev.advancedtrains.atcs.network.Stop;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.function.Predicate;

/** Builds the list of upcoming departures from a station. */
public final class Departures {

    public enum Status {
        /** The train is standing at the platform. */
        BOARDING,
        /** The train is on its way. */
        EN_ROUTE
    }

    /**
     * One upcoming departure.
     *
     * @param platformId  the platform the train stands at, is planned for, or was last seen using
     * @param etaSeconds  seconds until the train arrives, empty when not yet known
     * @param approximate the estimate is partly a guess from track distance
     * @param late        the train is overdue: it has been on its way longer than trains usually take
     */
    public record Departure(
            String trainId,
            Service service,
            int stopIndex,
            @Nullable String platformId,
            OptionalDouble etaSeconds,
            Status status,
            boolean approximate,
            boolean late) {

        public Departure(String trainId, Service service, int stopIndex, @Nullable String platformId,
                         OptionalDouble etaSeconds, Status status) {
            this(trainId, service, stopIndex, platformId, etaSeconds, status, false, false);
        }
    }

    private static final Comparator<Departure> ORDER = Comparator
            .comparingDouble((Departure departure) -> departure.etaSeconds().orElse(Double.MAX_VALUE))
            .thenComparing(Departure::trainId);

    private Departures() {
    }

    /**
     * Departures from {@code stationId}, soonest first: every train once, at its next call at a
     * platform the filter takes. A train that does not call there any more on its present trip but
     * runs on as another service that does is listed on that next trip, from the end of the line
     * and on the way there. A train that ends its trip at the station is not a departure unless it
     * continues as another service.
     */
    public static List<Departure> from(
            String stationId,
            Predicate<String> platformFilter,
            Collection<JourneySnapshot> journeys,
            Network network,
            TravelTimes times,
            Estimator eta,
            Instant now) {
        return from(stationId, platformFilter, journeys, network, times, eta, now, (train, station) -> null);
    }

    /**
     * As above, where a stop names several tracks: {@code given} answers the track a train was given
     * at a station, or null while it has none (the departure then shows no track yet, and only on
     * a board for all the tracks it may be given).
     */
    public static List<Departure> from(
            String stationId,
            Predicate<String> platformFilter,
            Collection<JourneySnapshot> journeys,
            Network network,
            TravelTimes times,
            Estimator eta,
            Instant now,
            java.util.function.BiFunction<String, String, @Nullable String> given) {
        List<Departure> result = new ArrayList<>();
        Search search = new Search(stationId, platformFilter, network, times, eta, now, given);
        for (JourneySnapshot journey : journeys) {
            if (journey.service() == null || journey.phase() == JourneyPhase.COMPLETED) {
                continue;
            }
            Service service = network.service(journey.service()).orElse(null);
            if (service == null) {
                continue;
            }
            search.thisTrip(journey, service).or(() -> search.nextTrip(journey, service)).ifPresent(result::add);
        }
        result.sort(ORDER);
        return result;
    }

    /** Finds the call of one train that a board shows. */
    private record Search(
            String stationId,
            Predicate<String> platformFilter,
            Network network,
            TravelTimes times,
            Estimator eta,
            Instant now,
            java.util.function.BiFunction<String, String, @Nullable String> given) {

        /** The train's call at the station on the trip it is on. */
        Optional<Departure> thisTrip(JourneySnapshot journey, Service service) {
            int target = targetIndex(journey, service, stationId);
            if (target < 0) {
                return Optional.empty();
            }
            boolean there = journey.phase() == JourneyPhase.AT_STOP && journey.lastIndex() == target
                    && journey.platform() != null && journey.platform().stationId().equals(stationId);
            return call(journey, service, target, there ? journey.platform().platformId() : null,
                    () -> eta.estimate(journey, service, target, now));
        }

        /**
         * The train's call at the station on its next trip, for one that runs on as another service:
         * it stands at the end of its line, or is on the way there, and comes back this way.
         */
        Optional<Departure> nextTrip(JourneySnapshot journey, Service service) {
            Service next = service.continuesAs() == null || service.circular() || journey.phase() == JourneyPhase.IDLE
                    ? null : network.service(service.continuesAs()).orElse(null);
            if (next == null) {
                return Optional.empty();
            }
            int index = JourneyTracker.locate(next, service.stop(service.size() - 1).stationId(), -1);
            for (int step = 0; index >= 0 && step < next.size(); step++) {
                index = next.nextIndex(index);
                if (index >= 0 && next.stop(index).stops() && next.stop(index).stationId().equals(stationId)) {
                    int target = index;
                    return call(journey, next, target, null, () -> eta.estimateNextTrip(journey, service, next, target, now));
                }
            }
            return Optional.empty();
        }

        /**
         * One call as a departure, or empty when nothing leaves from there or the board is not for
         * its platform.
         *
         * @param standing the platform the train stands at when it is at this call now
         */
        private Optional<Departure> call(JourneySnapshot journey, Service service, int target, @Nullable String standing,
                                         java.util.function.Supplier<Optional<Estimator.Estimate>> estimator) {
            // At its terminus a train departs as the service it continues as, if any.
            Service listed = service;
            int listedIndex = target;
            if (service.isTerminus(target)) {
                Service continuation = service.continuesAs() == null
                        ? null : network.service(service.continuesAs()).orElse(null);
                int start = continuation == null ? -1 : JourneyTracker.locate(continuation, stationId, -1);
                if (start < 0) {
                    return Optional.empty();
                }
                listed = continuation;
                listedIndex = start;
            }
            Stop arrival = service.stop(target);
            Stop departure = listed.stop(listedIndex);
            // Standing at the end of its trip, it may start the next one from another platform
            // (round a loop): list it there, not as boarding where it stands.
            boolean boarding = standing != null
                    && (listed == service || departure.platformId() == null || departure.platforms().contains(standing));
            String platformId;
            if (boarding) {
                platformId = standing;
            } else if (arrival.hasChoice() || departure.hasChoice()) {
                platformId = given.apply(journey.trainId(), stationId);
                if (platformId == null && !(departure.hasChoice() ? departure : arrival).platforms().stream().allMatch(platformFilter)) {
                    // It has no track yet and may well leave from one this board is not for.
                    return Optional.empty();
                }
            } else if (departure.platformId() != null) {
                platformId = departure.platformId();
            } else {
                Optional<String> usual = times.usualPlatform(service, target);
                platformId = (usual.isPresent() ? usual : times.usualPlatform(listed, listedIndex)).orElse(null);
                if (platformId == null && !platformFilter.test("")) {
                    return Optional.empty();
                }
            }
            if (platformId != null && !platformFilter.test(platformId)) {
                return Optional.empty();
            }
            Optional<Estimator.Estimate> estimate = boarding ? Optional.of(new Estimator.Estimate(0, false, false)) : estimator.get();
            return Optional.of(new Departure(journey.trainId(), listed, listedIndex, platformId,
                    estimate.map(value -> OptionalDouble.of(value.seconds())).orElse(OptionalDouble.empty()),
                    boarding ? Status.BOARDING : Status.EN_ROUTE,
                    estimate.map(Estimator.Estimate::approximate).orElse(false),
                    estimate.map(Estimator.Estimate::late).orElse(false)));
        }
    }

    /** The next calling stop at the station from the train's current position, or -1. */
    public static int targetIndex(JourneySnapshot journey, Service service, String stationId) {
        int last = journey.lastIndex() < service.size() ? journey.lastIndex() : -1;
        if (journey.phase() == JourneyPhase.AT_STOP && last >= 0
                && service.stop(last).stationId().equals(stationId)) {
            return last;
        }
        int index = journey.phase() == JourneyPhase.IDLE ? -1 : last;
        for (int step = 0; step < service.size(); step++) {
            index = service.nextIndex(index);
            if (index < 0) {
                return -1;
            }
            if (service.stop(index).stops() && service.stop(index).stationId().equals(stationId)) {
                return index;
            }
        }
        return -1;
    }
}
