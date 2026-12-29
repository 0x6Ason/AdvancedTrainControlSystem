package dev.advancedtrains.atcs.passenger;

import dev.advancedtrains.atcs.config.Messages;
import dev.advancedtrains.atcs.network.Network;
import dev.advancedtrains.atcs.network.PlatformRef;
import dev.advancedtrains.atcs.network.ServiceKey;
import dev.advancedtrains.atcs.operation.JourneyPhase;
import dev.advancedtrains.atcs.operation.JourneySnapshot;
import dev.advancedtrains.atcs.operation.TrainView;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.OptionalDouble;
import java.util.logging.Logger;

import static dev.advancedtrains.atcs.TestNetworks.network;
import static dev.advancedtrains.atcs.TestNetworks.service;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Someone who gets on is told where the train goes, also where it turns back. */
class BoardingMessageTest {
    private static final ServiceKey OUT = ServiceKey.parse("b/out");
    private static final ServiceKey BACK = ServiceKey.parse("b/back");
    private static final java.time.Instant NOW = java.time.Instant.parse("2026-12-29T16:00:00Z");

    private final YamlConfiguration texts = new YamlConfiguration();
    private final Network turnsBack = network(3,
            service("b/out", "s1:1", "s2:1", "s3:1").withContinuesAs(BACK),
            service("b/back", "s3:1", "s2:2", "s1:1").withContinuesAs(OUT));

    private String told(Network network, ServiceKey key, int stop) {
        texts.setDefaults(YamlConfiguration.loadConfiguration(new InputStreamReader(Objects.requireNonNull(
                Messages.class.getResourceAsStream("/messages.yml")), StandardCharsets.UTF_8)));
        texts.options().copyDefaults(true);
        Messages messages = Messages.read(texts, Logger.getLogger("test"));
        var service = network.service(key).orElseThrow();
        String station = service.stop(stop).stationId();
        JourneySnapshot journey = new JourneySnapshot("t", key, JourneyPhase.AT_STOP, stop, new PlatformRef(station, "1"),
                NOW, null, null, NOW);
        TrainView view = new TrainView(network.line(key.lineId()).orElseThrow(), service, journey,
                stop + 1 < service.size() ? stop + 1 : -1, OptionalDouble.empty(), 0, false, null, false, false);
        Component told = PassengerDisplay.boarding(view, network, messages);
        return PlainTextComponentSerializer.plainText().serialize(told);
    }

    @Test
    void atTheEndOfTheLineItIsWhereTheTrainGoesNext() {
        assertEquals("This is a Line B Local service to Station S3", told(turnsBack, OUT, 0));
        assertEquals("This is a Line B Local service to Station S3", told(turnsBack, OUT, 1));
        assertEquals("This is a Line B Local service to Station S1", told(turnsBack, OUT, 2), "not the station it stands at");
        assertEquals("This is a Line B Local service to Station S3", told(turnsBack, BACK, 2));
    }

    @Test
    void aTrainThatEndsSaysSo() {
        assertEquals("This train terminates here", told(network(3, service("b/out", "s1:1", "s2:1", "s3:1")), OUT, 2));
    }

    @Test
    void aMessageTurnedOffStaysOff() {
        texts.set("passenger.boarding", "");
        assertEquals("", told(turnsBack, OUT, 2));
        assertEquals("", told(network(3, service("b/out", "s1:1", "s2:1", "s3:1")), OUT, 2));
    }
}
