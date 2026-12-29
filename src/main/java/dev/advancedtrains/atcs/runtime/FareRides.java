package dev.advancedtrains.atcs.runtime;

import dev.advancedtrains.atcs.config.Messages;
import dev.advancedtrains.atcs.fare.BillingLedger;
import dev.advancedtrains.atcs.fare.FareCalculator;
import dev.advancedtrains.atcs.fare.FarePayment;
import dev.advancedtrains.atcs.fare.FareTable;
import dev.advancedtrains.atcs.fare.RideBilling;
import dev.advancedtrains.atcs.network.Network;
import dev.advancedtrains.atcs.network.Service;
import dev.advancedtrains.atcs.operation.JourneyEvent;
import dev.advancedtrains.atcs.operation.JourneyPhase;
import dev.advancedtrains.atcs.operation.JourneySnapshot;
import dev.advancedtrains.atcs.operation.RouteMeasure;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.Location;
import org.bukkit.Server;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Automatic fares on the server: tells {@link RideBilling} who boards and leaves which train and
 * where trains go, refuses paid boardings it would not accept, and tells passengers what they paid.
 */
public final class FareRides {
    /** Someone who gets off this few blocks after a stop is taken to have got off at it. */
    private static final double AT_THE_STOP = 24;
    /** Slower than this, in blocks per tick, a train stands. */
    private static final double STANDING = 0.01;

    /** How far along the track from a stop to the next a place is, in blocks. */
    @FunctionalInterface
    public interface Along {
        OptionalDouble blocks(Service service, int fromIndex, Location at);
    }

    private final Plugin plugin;
    private final RideBilling billing;
    private final FarePayment payment;
    private final TrainSource trains;
    private final Function<String, Optional<JourneySnapshot>> journeys;
    private final Along along;
    private final Supplier<Network> networks;
    private final Supplier<Messages> messages;
    private final Clock clock;
    private final Logger logger;
    /** Where riders were a moment ago: when they are found to have got off, they may be anywhere. */
    private final Map<UUID, Location> places = new HashMap<>();
    /** The stop each rider was last found able to pay on from. */
    private final Map<UUID, String> looked = new HashMap<>();
    private @Nullable BukkitTask task;

    /**
     * @param tariffs the fares new journeys begin with; billing must come back disabled while
     *                fares.yml has errors
     * @throws IOException when the ledger cannot be read, which leaves automatic fares off
     */
    public FareRides(Plugin plugin, BillingLedger ledger, Supplier<FareTable> tariffs, FarePayment payment,
                     TrainSource trains, Function<String, Optional<JourneySnapshot>> journeys, Supplier<Network> networks,
                     RouteMeasure measure, Along along, Supplier<Messages> messages, Clock clock) throws IOException {
        this.plugin = plugin;
        this.payment = payment;
        this.trains = trains;
        this.journeys = journeys;
        this.along = along;
        this.networks = networks;
        this.messages = messages;
        this.clock = clock;
        this.logger = plugin.getLogger();
        billing = new RideBilling(ledger, networks, tariffs, measure, payment, this::receipt, clock.millis());
    }

    /** Ticket-gate plugins that charge at their gates as well; with automatic fares on, passengers pay twice. */
    public static List<String> gatePlugins(Server server) {
        List<String> found = new ArrayList<>();
        for (Plugin plugin : server.getPluginManager().getPlugins()) {
            if (plugin.getName().toLowerCase(Locale.ROOT).contains("essencard")) {
                found.add(plugin.getName());
            }
        }
        return found;
    }

    public RideBilling billing() {
        return billing;
    }

    public FarePayment payment() {
        return payment;
    }

    public void start() {
        task = plugin.getServer().getScheduler().runTaskTimer(plugin, this::tick, 20L, 20L);
    }

    public void stop() {
        if (task != null) {
            task.cancel();
            task = null;
        }
        run("save the fare ledger", billing::flush);
    }

    /** Whether the player may sit down on the train; they are told why when not. */
    public boolean mayBoard(TrainHandle train, Player player) {
        Service service = service(train.name()).orElse(null);
        if (service == null || billing.ride(player.getUniqueId()).map(ride -> train.name().equals(ride.train())).orElse(false)) {
            return true;
        }
        try {
            Trip trip = tripFrom(train.name(), service);
            RideBilling.Refusal refusal = trip == null
                    ? billing.admission(player.getUniqueId(), service.key().lineId(), clock.millis())
                    : billing.admission(player.getUniqueId(), trip.service(), trip.index(), clock.millis());
            if (refusal == null) {
                return true;
            }
            String key = switch (refusal.reason()) {
                case BALANCE -> "fare.refused-balance";
                case DEBT -> "fare.refused-debt";
                case REVIEW -> "fare.refused-review";
            };
            send(player, key, Placeholder.unparsed("fare", format(refusal.currency(), refusal.amount())),
                    Placeholder.unparsed("receipt", refusal.receipt() == null ? "" : refusal.receipt()));
            return false;
        } catch (IOException | RuntimeException exception) {
            logger.log(Level.SEVERE, "Automatic fares: could not check " + player.getName() + " before boarding", exception);
            return true;
        }
    }

    public void boarded(TrainHandle train, Player player) {
        JourneySnapshot journey = journeys.apply(train.name()).orElse(null);
        Service service = service(train.name()).orElse(null);
        if (journey == null || service == null) {
            return;
        }
        int index = journey.lastIndex() < service.size() ? journey.lastIndex() : -1;
        int start = start(train.name(), service);
        if (start < 0) {
            return;
        }
        String station = service.stop(start).stationId();
        run("record " + player.getName() + " boarding " + train.name(), () -> {
            RideBilling.Boarding boarding = billing.board(player.getUniqueId(), player.getName(), train.name(), service,
                    index, station, clock.millis());
            if (boarding == RideBilling.Boarding.CONTINUED) {
                billing.ride(player.getUniqueId()).ifPresent(ride -> send(player, "fare.transfer",
                        Placeholder.unparsed("from", networks.get().stationName(ride.origin()))));
            }
        });
    }

    /** What a train does next: the trip it makes, and the stop of it the train is at. */
    private record Trip(Service service, int index) {
    }

    /** The trip a rider aboard now pays for next; at the end of a line the one the train goes back on. */
    private @Nullable Trip tripFrom(String train, Service service) {
        int start = start(train, service);
        if (start < 0) {
            return null;
        }
        if (service.nextCallingIndex(start) < 0 && service.continuesAs() != null) {
            Service next = networks.get().service(service.continuesAs()).orElse(null);
            if (next != null && next.stop(0).stationId().equals(service.stop(start).stationId())) {
                return new Trip(next, 0);
            }
        }
        return new Trip(service, start);
    }

    /**
     * Puts a rider off a train that stands at a stop when they cannot pay for the way to the next one: people may
     * ride on for as long as they like, but not on money they do not have. Looked at once for every stop.
     */
    private void rideOn(TrainHandle train, Player player) {
        UUID id = player.getUniqueId();
        BillingLedger.Ride ride = billing.ride(id).orElse(null);
        JourneySnapshot journey = journeys.apply(train.name()).orElse(null);
        if (ride == null || journey == null || journey.phase() != JourneyPhase.AT_STOP || train.speed() > STANDING) {
            return;
        }
        String stop = ride.id() + "@" + ride.visitAt();
        if (stop.equals(looked.put(id, stop))) {
            return;
        }
        Trip trip = service(train.name()).map(service -> tripFrom(train.name(), service)).orElse(null);
        RideBilling.Refusal refusal = trip == null ? null : billing.onward(id, trip.service(), trip.index());
        if (refusal == null) {
            return;
        }
        String next = trip.service().stop(trip.service().nextCallingIndex(trip.index())).stationId();
        send(player, refusal.reason() == RideBilling.Reason.DEBT ? "fare.refused-debt" : "fare.put-off",
                Placeholder.unparsed("fare", format(refusal.currency(), refusal.amount())),
                Placeholder.unparsed("to", networks.get().stationName(next)));
        Location platform = platform(player);
        player.leaveVehicle();
        if (platform != null) {
            // TrainCarts sets them down on the rails first.
            plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
                if (player.isOnline() && !player.isInsideVehicle()) {
                    player.teleport(platform);
                }
            }, 2L);
        }
    }

    /** Where on the platform beside their cart a rider can stand, looking the way they look now. */
    private static @Nullable Location platform(Player player) {
        Entity cart = player;
        while (cart.getVehicle() != null) {
            cart = cart.getVehicle();
        }
        Block rail = cart.getLocation().getBlock();
        for (int down = 0; down < 2 && !Tag.RAILS.isTagged(rail.getType()); down++) {
            rail = rail.getRelative(BlockFace.DOWN);
        }
        if (!Tag.RAILS.isTagged(rail.getType())) {
            return null;
        }
        World world = rail.getWorld();
        PlatformSpot.Spot spot = PlatformSpot.beside(rail.getX(), rail.getY(), rail.getZ(), (x, y, z) ->
                clear(world.getBlockAt(x, y, z)) && clear(world.getBlockAt(x, y + 1, z)) && ground(world.getBlockAt(x, y - 1, z)));
        return spot == null ? null : new Location(world, spot.x() + 0.5, spot.y(), spot.z() + 0.5,
                player.getLocation().getYaw(), player.getLocation().getPitch());
    }

    private static boolean clear(Block block) {
        return (block.isPassable() || Tag.WOOL_CARPETS.isTagged(block.getType())) && !block.isLiquid()
                && !Tag.RAILS.isTagged(block.getType());
    }

    private static boolean ground(Block block) {
        return !block.isPassable() && !Tag.WOOL_CARPETS.isTagged(block.getType()) && !Tag.FENCES.isTagged(block.getType())
                && !Tag.WALLS.isTagged(block.getType());
    }

    /** The stop a ride boarded now begins at: the last one reached, or before the first one the next. */
    private int start(String train, Service service) {
        JourneySnapshot journey = journeys.apply(train).orElse(null);
        return journey == null ? -1 : journey.lastIndex() >= 0 && journey.lastIndex() < service.size() ? journey.lastIndex()
                : journey.nextCallingIndex(service);
    }

    /** How far a rider's train had come from its last stop when they were last seen on it, or 0 at a stop. */
    private double since(BillingLedger.Ride ride, @Nullable Location at) {
        JourneySnapshot journey = ride.train() == null || at == null ? null : journeys.apply(ride.train()).orElse(null);
        if (journey == null || journey.phase() != JourneyPhase.IN_TRANSIT || journey.service() == null || journey.lastIndex() < 0
                || journey.lastIndex() != ride.lastIndex() || !journey.service().toString().equals(ride.service())) {
            return 0;
        }
        double blocks = networks.get().service(journey.service())
                .map(service -> along.blocks(service, journey.lastIndex(), at).orElse(0)).orElse(0.0);
        return blocks > AT_THE_STOP ? blocks : 0;
    }

    public void left(Player player) {
        UUID id = player.getUniqueId();
        double blocks = billing.ride(id).map(ride -> since(ride, places.get(id))).orElse(0.0);
        places.remove(id);
        billing.leave(id, clock.millis(), blocks).ifPresent(ride -> {
            int window = billing.tariff(ride).billing().transferWindowSeconds();
            try {
                FareCalculator.Quote quote = billing.fareSoFar(ride);
                Messages current = messages.get();
                if (quote.fare() > 0 && window > 0 && current.has("fare.journey-pending")) {
                    TagResolver[] resolvers = {Placeholder.unparsed("fare", billing.tariff(ride).format(quote.fare())),
                            Placeholder.unparsed("seconds", Integer.toString(window)),
                            Placeholder.unparsed("from", networks.get().stationName(ride.origin())),
                            Placeholder.unparsed("to", networks.get().stationName(ride.destination()))};
                    Component text = current.render("fare.journey-pending", resolvers);
                    // A separate message, so files written before it get the button too.
                    if (current.has("fare.end-trip")) {
                        text = text.appendSpace().append(current.render("fare.end-trip", resolvers));
                    }
                    player.sendMessage(text);
                }
            } catch (RuntimeException exception) {
                logger.log(Level.WARNING, "Automatic fares: could not price " + player.getName() + "'s journey so far", exception);
            }
        });
    }

    /** Carries riders along with their train, before anything else may cut the handling short. */
    public void journeyEvent(String train, JourneyEvent event, Network network) {
        switch (event) {
            case JourneyEvent.Arrived arrived -> network.service(arrived.service())
                    .ifPresent(service -> run("bring riders along", () ->
                            billing.visit(train, service, arrived.stopIndex(), arrived.at().toEpochMilli())));
            case JourneyEvent.Passed passed when passed.stopIndex() >= 0 -> network.service(passed.service())
                    .ifPresent(service -> run("bring riders along", () ->
                            billing.visit(train, service, passed.stopIndex(), passed.at().toEpochMilli())));
            case JourneyEvent.ServiceChanged changed when changed.to() != null -> network.service(changed.to())
                    .ifPresent(service -> run("bring riders along", () ->
                            billing.serviceChanged(train, service, changed.at().toEpochMilli())));
            default -> {
            }
        }
    }

    private void tick() {
        if (billing.active()) {
            look();
        }
        run("charge finished journeys", () -> billing.tick(clock.millis(), ride -> places.containsKey(ride.player())));
    }

    /**
     * Finds who is on which train. Someone who got off without a word is taken off, and someone on a train without a
     * ride gets one: they sat down before the train had a service, or stayed on while ATCS was loaded anew.
     */
    private void look() {
        Map<UUID, String> riding = new HashMap<>();
        for (Player player : plugin.getServer().getOnlinePlayers()) {
            if (!player.isInsideVehicle()) {
                continue;
            }
            trains.trainOf(player).ifPresent(train -> {
                riding.put(player.getUniqueId(), train.name());
                if (billing.ride(player.getUniqueId()).map(ride -> !train.name().equals(ride.train())).orElse(true)) {
                    boarded(train, player);
                }
                run("see whether " + player.getName() + " can ride on", () -> rideOn(train, player));
            });
        }
        for (BillingLedger.Ride ride : billing.rides()) {
            if (ride.train() == null || ride.train().equals(riding.get(ride.player()))) {
                continue;
            }
            Player player = plugin.getServer().getPlayer(ride.player());
            if (player != null) {
                left(player);
            } else {
                double blocks = since(ride, places.get(ride.player()));
                billing.leave(ride.player(), clock.millis(), blocks);
            }
        }
        places.keySet().retainAll(riding.keySet());
        looked.keySet().retainAll(riding.keySet());
        riding.keySet().forEach(id -> {
            Player player = plugin.getServer().getPlayer(id);
            if (player != null) {
                places.put(id, player.getLocation());
            }
        });
    }

    private void receipt(BillingLedger.Charge charge) {
        String key = switch (charge.status()) {
            case PAID -> charge.amount() > 0 ? "fare.paid" : "fare.free";
            case DUE -> "fare.declined";
            case UNCERTAIN -> "fare.uncertain";
            default -> null;
        };
        if (charge.status() == BillingLedger.Status.UNCERTAIN) {
            logger.warning("Automatic fares: the payment of " + format(charge.currency(), charge.amount()) + " by " + charge.name()
                    + " (receipt " + charge.id() + ") could not be confirmed. Check their balance, then /atcs fare resolve "
                    + charge.id() + " paid, or retry if the money was not taken.");
        }
        Player player = plugin.getServer().getPlayer(charge.player());
        if (key == null || player == null) {
            return;
        }
        Network network = networks.get();
        send(player, key, Placeholder.unparsed("fare", format(charge.currency(), charge.amount())),
                Placeholder.unparsed("from", network.stationName(charge.from())),
                Placeholder.unparsed("to", network.stationName(charge.to())),
                Placeholder.unparsed("receipt", charge.id()));
        // Free journeys are not kept, so there is no receipt to itemize.
        if (charge.amount() > 0 && !charge.details().isEmpty()) {
            charge.details().stream().limit(10).forEach(detail ->
                    send(player, "fare.detail", Placeholder.unparsed("detail", detail)));
            send(player, "fare.details", Placeholder.unparsed("receipt", charge.id()),
                    Placeholder.component("link", Component.text("[Receipt " + charge.id() + "]")
                            .clickEvent(ClickEvent.runCommand("/atcs fare receipt " + charge.id()))));
        }
    }

    private Optional<Service> service(String train) {
        return journeys.apply(train).flatMap(journey -> journey.service() == null
                ? Optional.empty() : networks.get().service(journey.service()));
    }

    private void send(Player player, String key, TagResolver... resolvers) {
        Messages current = messages.get();
        if (current.has(key)) {
            player.sendMessage(current.render(key, resolvers));
        }
    }

    private static String format(String currency, double amount) {
        return FareTable.EMPTY.withCurrency(currency).format(amount);
    }

    private interface Step {
        void run() throws IOException;
    }

    private void run(String what, Step step) {
        try {
            step.run();
        } catch (IOException | RuntimeException exception) {
            logger.log(Level.SEVERE, "Automatic fares: could not " + what
                    + (billing.healthy() ? "" : "; fares are off until the ledger can be written and the server restarts"), exception);
        }
    }
}
