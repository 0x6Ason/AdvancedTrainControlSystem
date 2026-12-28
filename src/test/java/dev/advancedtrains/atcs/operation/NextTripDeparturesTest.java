package dev.advancedtrains.atcs.operation;

import dev.advancedtrains.atcs.network.Network;
import dev.advancedtrains.atcs.network.PlatformRef;
import dev.advancedtrains.atcs.network.ServiceKey;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import static dev.advancedtrains.atcs.TestNetworks.network;
import static dev.advancedtrains.atcs.TestNetworks.service;
import static dev.advancedtrains.atcs.TestNetworks.trigger;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Trains that wait at the end of their line, or run to it, are on the boards of the stations they come back to. */
class NextTripDeparturesTest {
    private static final ServiceKey OUT = ServiceKey.parse("b/out");
    private static final ServiceKey BACK = ServiceKey.parse("b/back");
    private static final Predicate<String> ANY = platform -> true;
    private static final int RUN = 50;
    private static final int STOP = 30;
    private static final int END = 80;

    private final JourneyTracker tracker = new JourneyTracker();
    private final TravelTimes times = new TravelTimes(0.5);
    private final EtaCalculator eta = new EtaCalculator(times, 10);
    private Instant now = Instant.parse("2026-12-28T12:00:00Z");
    private Network network = network(3,
            service("b/out", "s1:1", "s2:1", "s3:1/2").withContinuesAs(BACK),
            service("b/back", "s3:1/2", "s2:2", "s1:1").withContinuesAs(OUT));

    private void enter(String train, String station, String platform, ServiceKey resolved) {
        tracker.observe(StopObservation.enter(train, new PlatformRef(station, platform), trigger(station, platform), now), resolved, network)
                .forEach(event -> times.record(event, network));
    }

    private void leave(String train, String station, String platform, ServiceKey resolved) {
        tracker.observe(StopObservation.leave(train, new PlatformRef(station, platform), trigger(station, platform), now), resolved, network)
                .forEach(event -> times.record(event, network));
    }

    private void advance(int seconds) {
        now = now.plusSeconds(seconds);
    }

    /** Two round trips, so every time is learned; the train ends up standing at s1 again, just arrived. */
    private void roundTrip(String train) {
        oneRoundTrip(train);
        oneRoundTrip(train);
    }

    private void oneRoundTrip(String train) {
        enter(train, "s1", "1", OUT);
        advance(END);
        leave(train, "s1", "1", OUT);
        advance(RUN);
        enter(train, "s2", "1", OUT);
        advance(STOP);
        leave(train, "s2", "1", OUT);
        advance(RUN);
        enter(train, "s3", "1", OUT);
        advance(END);
        leave(train, "s3", "1", OUT);
        advance(RUN);
        enter(train, "s2", "2", OUT);
        advance(STOP);
        leave(train, "s2", "2", OUT);
        advance(RUN);
        enter(train, "s1", "1", OUT);
    }

    private List<Departures.Departure> board(String station, Predicate<String> platforms, Map<String, PlatformRef> given) {
        return Departures.from(station, platforms, tracker.snapshots(), network, times,
                ConsistentEstimates.compute(tracker.snapshots(), network, eta, now), now, (train, at) -> {
                    PlatformRef track = given.get(train);
                    return track != null && track.stationId().equals(at) ? track.platformId() : null;
                });
    }

    private Departures.Departure one(String station, Predicate<String> platforms) {
        List<Departures.Departure> board = board(station, platforms, Map.of());
        assertEquals(1, board.size(), () -> station + ": " + board);
        return board.get(0);
    }

    @Test
    void aTrainWaitingAtTheEndOfItsLineIsListedWithTheTimeItComes() {
        roundTrip("t");
        advance(20);
        Departures.Departure at2 = one("s2", ANY);
        assertEquals(OUT, at2.service().key());
        assertEquals("1", at2.platformId());
        assertEquals(Departures.Status.EN_ROUTE, at2.status());
        assertEquals(END - 20 + RUN, at2.etaSeconds().orElseThrow(), 0.1, "the rest of its stand and the way");
        assertFalse(at2.approximate());

        // The time runs on without a jump when it sets off.
        advance(END - 20);
        leave("t", "s1", "1", OUT);
        assertEquals(RUN, one("s2", ANY).etaSeconds().orElseThrow(), 0.1);
    }

    @Test
    void aTrainOnItsWayToTheEndIsListedForItsWayBack() {
        roundTrip("t");
        advance(END);
        leave("t", "s1", "1", OUT);
        advance(RUN);
        enter("t", "s2", "1", OUT);
        assertEquals(Departures.Status.BOARDING, one("s2", ANY).status(), "once, and as it stands there now");
        Departures.Departure back = one("s2", "2"::equals);
        assertEquals(BACK, back.service().key());
        assertEquals(STOP + RUN + END + RUN, back.etaSeconds().orElseThrow(), 0.1, "the other platform's board has its way back");
        advance(STOP);
        leave("t", "s2", "1", OUT);
        advance(10);
        Departures.Departure later = one("s2", ANY);
        assertEquals(BACK, later.service().key());
        assertEquals("2", later.platformId());
        assertEquals(RUN - 10 + END + RUN, later.etaSeconds().orElseThrow(), 0.1);
    }

    @Test
    void theEndOfTheNextTripIsADepartureOfTheOneAfterAndKeepsTheTrackOpen() {
        roundTrip("t");
        List<Departures.Departure> board = board("s3", ANY, Map.of());
        assertEquals(1, board.size());
        assertEquals(BACK, board.get(0).service().key(), "it leaves s3 as the way back");
        assertNull(board.get(0).platformId(), "no track given yet");
        assertEquals(END + RUN + STOP + RUN, board.get(0).etaSeconds().orElseThrow(), 0.1);
        assertEquals(0, board("s3", "2"::equals, Map.of()).size(), "a board of one track does not promise it");
        assertEquals(1, board("s3", List.of("1", "2")::contains, Map.of()).size(), "a board of both does");
        assertEquals("2", board("s3", "2"::equals, Map.of("t", new PlatformRef("s3", "2"))).get(0).platformId());
        assertEquals(0, board("s3", "1"::equals, Map.of("t", new PlatformRef("s3", "2"))).size());
    }

    @Test
    void aTrainThatGoesNoFurtherIsNotListed() {
        network = network(3, service("b/out", "s1:1", "s2:1", "s3:1"), service("b/back", "s3:1", "s2:2", "s1:1"));
        enter("t", "s1", "1", OUT);
        leave("t", "s1", "1", OUT);
        enter("t", "s2", "1", OUT);
        leave("t", "s2", "1", OUT);
        enter("t", "s3", "1", OUT);
        assertEquals(0, board("s2", ANY, Map.of()).size());
        assertEquals(0, board("s3", ANY, Map.of()).size());
    }

    @Test
    void theRunRoundALoopIsLearnedAndCounted() {
        network = network(3,
                service("b/out", "s1:1", "s2:1", "s3:1").withContinuesAs(BACK),
                service("b/back", "s3:2", "s2:2", "s1:1").withContinuesAs(OUT));
        for (int round = 0; round < 2; round++) {
            enter("t", "s1", "1", OUT);
            advance(END);
            leave("t", "s1", "1", OUT);
            advance(RUN);
            enter("t", "s2", "1", OUT);
            advance(STOP);
            leave("t", "s2", "1", OUT);
            advance(RUN);
            enter("t", "s3", "1", OUT);
            Departures.Departure waiting = one("s2", "2"::equals);
            if (round == 1) {
                assertEquals(20 + 12 + 25 + RUN, waiting.etaSeconds().orElseThrow(), 0.1, "its stand, the loop, the stop there and the way");
            }
            assertEquals(round == 1, waiting.etaSeconds().isPresent() && !waiting.approximate(), "no sure time until a train has shown the way round");
            advance(20);
            leave("t", "s3", "1", OUT);
            advance(5);
            Departures.Departure turning = one("s2", "2"::equals);
            if (round == 1) {
                assertEquals(12 - 5 + 25 + RUN, turning.etaSeconds().orElseThrow(), 0.1, "still counting down in the loop");
            }
            advance(7);
            enter("t", "s3", "2", OUT);
            advance(25);
            leave("t", "s3", "2", OUT);
            advance(RUN);
            enter("t", "s2", "2", OUT);
            advance(STOP);
            leave("t", "s2", "2", OUT);
            advance(RUN);
        }
    }

    @Test
    void theStandAtTheEndIsLearnedAndSaved() {
        roundTrip("t");
        assertEquals(END, times.dwellSeconds(network.service(OUT).orElseThrow(), 2).orElseThrow(), 0.1);
        YamlConfiguration saved = new YamlConfiguration();
        times.save(saved);
        TravelTimes again = new TravelTimes(0.5);
        again.load(saved);
        assertEquals(END, again.dwellSeconds(network.service(OUT).orElseThrow(), 2).orElseThrow(), 0.1);
    }

    @Test
    void aTrainBesideAnotherAtTheEndIsNotHeldUpByIt() {
        roundTrip("t");
        advance(END);
        leave("t", "s1", "1", OUT);
        advance(RUN);
        enter("t", "s2", "1", OUT);
        advance(STOP);
        leave("t", "s2", "1", OUT);
        enter("u", "s2", "1", OUT);
        advance(STOP);
        leave("u", "s2", "1", OUT);
        advance(RUN - STOP);
        enter("t", "s3", "1", OUT);
        // u is due at s3 in 30 s; t stands there for 80 s more, on another track.
        List<Departures.Departure> board = board("s3", ANY, Map.of("u", new PlatformRef("s3", "2")));
        assertEquals("u", board.get(1).trainId());
        assertTrue(board.get(1).etaSeconds().orElseThrow() < 31, "due " + board.get(1).etaSeconds());
    }
}
