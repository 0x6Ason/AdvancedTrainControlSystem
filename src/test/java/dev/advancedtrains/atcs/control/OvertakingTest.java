package dev.advancedtrains.atcs.control;

import dev.advancedtrains.atcs.network.PlatformRef;
import dev.advancedtrains.atcs.network.ServiceKey;
import dev.advancedtrains.atcs.operation.JourneyPhase;
import dev.advancedtrains.atcs.operation.JourneySnapshot;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An express held at a station so it never runs up behind a local it cannot pass: the S with a
 * passing track at Loop South (the express runs through on platform 3, the local stands at 2) and
 * none at 42 St South, timed as measured on the live server.
 */
class OvertakingTest {
    private static final Instant T0 = Instant.parse("2026-12-06T15:00:00Z");
    private static final ServiceKey EXPRESS = ServiceKey.parse("s/express-to-grand-central");
    private static final ServiceKey LOCAL = ServiceKey.parse("s/to-grand-central");
    private static final ServiceKey BACK = ServiceKey.parse("s/to-1st-street");
    private static final PlatformRef BAY_AREA = new PlatformRef("bay-area", "2");

    private static StationControl.Visit stop(String station, String platform, double arrive, double dwell) {
        return new StationControl.Visit(station, platform, true, arrive, arrive + dwell);
    }

    private static StationControl.Visit pass(String station, String platform, double at) {
        return new StationControl.Visit(station, platform, false, at, at);
    }

    /** The express's way on from Bay Area: through 42 St South and Loop South (on its own track there), to Grand Central. */
    private static List<StationControl.Visit> expressRoute(String loopTrack) {
        return List.of(pass("42-st-south", "2", 17), pass("loop-south", loopTrack, 42.4), stop("grand-central", "14", 61.7, 20));
    }

    /** A local that left Bay Area {@code ago} seconds ago: it stands 9.5 s at 42 St South and Loop South. */
    private static List<StationControl.Visit> localLeft(double ago) {
        double t = -ago;
        return List.of(stop("42-st-south", "2", t + 19.4, 9.5), stop("loop-south", "2", t + 58.1, 9.5),
                stop("grand-central", "15", t + 89.1, 20));
    }

    private static JourneySnapshot journey(String train, ServiceKey service, JourneyPhase phase, int lastIndex) {
        return new JourneySnapshot(train, service, phase, lastIndex, null, null, null, null, T0);
    }

    private static StationControl.Lookahead lookahead(List<StationControl.Visit> route, Map<String, List<StationControl.Visit>> others) {
        return new StationControl.Lookahead() {
            @Override
            public OptionalDouble untilNextStation(JourneySnapshot journey) {
                return OptionalDouble.empty();
            }

            @Override
            public OptionalDouble untilArrivalAt(JourneySnapshot journey, PlatformRef platform) {
                return OptionalDouble.empty();
            }

            @Override
            public List<StationControl.Visit> visitsAhead(JourneySnapshot journey, int count) {
                return others.getOrDefault(journey.trainId(), List.of());
            }

            @Override
            public List<StationControl.Visit> route(ServiceKey service, int index, int count) {
                return route;
            }
        };
    }

    /** The express has stood its 10 s at Bay Area; how much longer the control keeps it. */
    private static double hold(StationControl.Lookahead lookahead, JourneySnapshot... others) {
        StationControl control = new StationControl(ZoneOffset.UTC);
        StationControl.Plan plan = StationControl.Plan.of(StopOptions.parse("10s overtake"), StationControl.Rules.DEFAULT);
        assertTrue(plan.overtaking() && plan.mayHold());
        control.standing("x", BAY_AREA, plan, T0);
        List<JourneySnapshot> journeys = new java.util.ArrayList<>(List.of(others));
        journeys.add(journey("x", EXPRESS, JourneyPhase.AT_STOP, 2));
        Instant now = T0.plusSeconds(10);
        double remaining = control.remainingStop("x", journeys, now, lookahead).orElseThrow();
        Optional<String> reason = control.holdReason("x", BAY_AREA, journeys, null, plan, now, lookahead);
        assertEquals(remaining > 0.5, reason.isPresent(), "the reason and the estimate agree: " + reason);
        return remaining;
    }

    @Test
    void anExpressWaitsSoItPassesTheLocalWhereItCanInsteadOfRunningUpBehindIt() {
        JourneySnapshot local = journey("l", LOCAL, JourneyPhase.IN_TRANSIT, 2);
        // Leaving at once it would reach 42 St South while the local still stands there, on the same track.
        // 13 s later it runs through 42 St South 6 s after the local left and passes it standing at Loop South.
        assertEquals(13, hold(lookahead(expressRoute("3"), Map.of("l", localLeft(5))), local), 0.01);
    }

    @Test
    void withoutAPassingTrackTheExpressKeepsClearAllTheWay() {
        JourneySnapshot local = journey("l", LOCAL, JourneyPhase.IN_TRANSIT, 2);
        // On the local's own track at Loop South as well, it has to reach Loop South after the local left it.
        assertEquals(27, hold(lookahead(expressRoute("2"), Map.of("l", localLeft(5))), local), 0.01, "26.2 s, in whole seconds");
    }

    @Test
    void aLocalFarEnoughAheadOrATrainTheOtherWayHoldsNothing() {
        JourneySnapshot far = journey("l", LOCAL, JourneyPhase.IN_TRANSIT, 2);
        assertEquals(0, hold(lookahead(expressRoute("3"), Map.of("l", localLeft(30))), far), 0.01);
        JourneySnapshot back = journey("b", BACK, JourneyPhase.IN_TRANSIT, 1);
        List<StationControl.Visit> southbound = List.of(stop("loop-south", "2", 3, 9.5), stop("42-st-south", "2", 41.5, 9.5),
                stop("bay-area", "1", 70, 9.5));
        assertEquals(0, hold(lookahead(expressRoute("2"), Map.of("b", southbound)), back), 0.01,
                "a train running the other way is no train ahead, even on a shared platform name");
    }

    @Test
    void theRulesOfKeepingClear() {
        List<StationControl.Visit> route = expressRoute("3");
        assertFalse(StationControl.keepsClear(route, 0, localLeft(5)), "stuck behind it at 42 St South");
        assertTrue(StationControl.keepsClear(route, 13, localLeft(5)), "through 42 St South after it, past it at Loop South");
        assertTrue(StationControl.keepsClear(route, 0, localLeft(-30)), "gets everywhere first: the local is behind");
        assertTrue(StationControl.sameWay(route, localLeft(5)));
        assertFalse(StationControl.sameWay(route, List.of(stop("loop-south", "2", 3, 9.5), stop("42-st-south", "2", 41, 9.5))));
        assertFalse(StationControl.sameWay(route, List.of(stop("grand-central", "15", 3, 9.5))), "one station in common says nothing");
    }

    @Test
    void theOptionReadsOnTheSign() {
        assertEquals(Boolean.TRUE, StopOptions.parse("8s overtake").overtaking());
        assertEquals(Boolean.FALSE, StopOptions.parse("noovertake").overtaking());
        assertEquals(null, StopOptions.parse("8s").overtaking());
        assertFalse(StationControl.Plan.of(StopOptions.parse("8s"), StationControl.Rules.DEFAULT).overtaking());
        assertTrue(StopOptions.parse("8s overtake").describe().contains("overtake the train ahead"));
    }
}
