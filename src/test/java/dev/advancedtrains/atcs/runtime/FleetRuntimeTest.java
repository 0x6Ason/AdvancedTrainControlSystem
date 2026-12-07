package dev.advancedtrains.atcs.runtime;

import dev.advancedtrains.atcs.network.BlockPos;
import dev.advancedtrains.atcs.network.Fleet;
import dev.advancedtrains.atcs.network.Line;
import dev.advancedtrains.atcs.network.Network;
import dev.advancedtrains.atcs.network.Service;
import dev.advancedtrains.atcs.network.ServiceKey;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static dev.advancedtrains.atcs.TestNetworks.network;
import static dev.advancedtrains.atcs.TestNetworks.service;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FleetRuntimeTest {
    private static final ServiceKey CW = ServiceKey.parse("5/cw");
    private static final ServiceKey CCW = ServiceKey.parse("5/ccw");
    private static final Instant T0 = Instant.parse("2026-10-11T12:00:00Z");

    private final Fleet fleet = new Fleet(2, Duration.ofSeconds(35), new BlockPos("world", 0, 64, 0), Fleet.Direction.EAST, "4m");
    private final Network network = network(3,
            service("5/cw", "s1", "s2", "s3").withCircular(true).withFleet(fleet),
            service("5/ccw", "s3", "s2", "s1").withCircular(true),
            service("a/north", "s1", "s2"));

    @Test
    void spawnsOnlyForShortFleetsAndSpacesThemOut() {
        FleetManager manager = new FleetManager();
        assertEquals(List.of(CW), manager.due(network, Map.of(), T0).stream().map(Service::key).toList(),
                "only the service with a fleet is considered");
        manager.attempted(CW, T0);
        assertTrue(manager.due(network, Map.of(CW, 1), T0.plusSeconds(20)).isEmpty(), "too soon");
        assertEquals(1, manager.due(network, Map.of(CW, 1), T0.plusSeconds(35)).size());
        assertTrue(manager.due(network, Map.of(CW, 2), T0.plusSeconds(100)).isEmpty(), "at strength");
        manager.forget(CW);
        assertEquals(1, manager.due(network, Map.of(CW, 0), T0).size());
    }

    @Test
    void aFleetWhoseTripsTurnRoundForEverCountsTheWholeRound() {
        ServiceKey east = ServiceKey.parse("7/east");
        ServiceKey west = ServiceKey.parse("7/west");
        ServiceKey north = ServiceKey.parse("s/north");
        Network loops = network(3,
                service("7/east", "s1:2", "s2:2", "s3:2").withContinuesAs(west).withFleet(fleet),
                service("7/west", "s3:1", "s2:1", "s1:1").withContinuesAs(east),
                service("s/north", "s1", "s3").withContinuesAs(ServiceKey.parse("s/south")).withFleet(fleet),
                service("s/south", "s3", "s1"));
        FleetManager manager = new FleetManager();
        assertEquals(Set.of(east, west), FleetManager.members(loops, loops.service(east).orElseThrow()));
        assertEquals(Set.of(north), FleetManager.members(loops, loops.service(north).orElseThrow()),
                "trips that end elsewhere: only the fleet's own service counts");
        List<ServiceKey> due = manager.due(loops, Map.of(east, 1, west, 1, ServiceKey.parse("s/south"), 3), T0).stream()
                .map(Service::key).toList();
        assertEquals(List.of(north), due, "one train each way is the loop line's two; s/north still has none of its own");
    }

    @Test
    void aSpawnBlockedOnlyByATrainOnTheTrackCountsAsBusy() {
        assertTrue(TrainSpawner.Result.busy("the track at 0 64 0 is occupied").busy(), "tried again at the next check");
        assertTrue(!TrainSpawner.Result.failed("there is no rail at 0 64 0").busy(), "waits the whole interval");
        assertTrue(!new TrainSpawner.Result(null, "x").busy());
    }

    @Test
    void namesTrainsAfterTheirServiceAndSkipsTakenNames() {
        Line line = network.line("5").orElseThrow().withShortName("5");
        Service service = network.service(CW).orElseThrow();
        assertEquals("5-cw-1", TrainNamer.name(AtcsSettingsFormat.DEFAULT, line, service, 1));
        assertEquals("5-cw-3", TrainNamer.firstFree(AtcsSettingsFormat.DEFAULT, line, service, Set.of("5-cw-1", "5-cw-2")::contains));
        Line spaced = network.line("a").orElseThrow().withShortName("Line A+");
        assertEquals("Line-A-north-7", TrainNamer.name("<line>-<service>-<n>", spaced,
                network.service(ServiceKey.parse("a/north")).orElseThrow(), 7));
        assertEquals("train", TrainNamer.sanitize("!!!"));
    }

    private static final class AtcsSettingsFormat {
        private static final String DEFAULT = "<line>-<service>-<n>";
    }
}
