package dev.advancedtrains.atcs.fare;

import dev.advancedtrains.atcs.network.Network;
import dev.advancedtrains.atcs.network.Service;
import dev.advancedtrains.atcs.operation.RouteMeasure;
import dev.advancedtrains.atcs.operation.RoutePlanner;
import dev.advancedtrains.atcs.operation.TravelTimes;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static dev.advancedtrains.atcs.fare.BillingLedger.Charge;
import static dev.advancedtrains.atcs.fare.BillingLedger.Ride;
import static dev.advancedtrains.atcs.fare.BillingLedger.Status;

/**
 * Charges passengers for the rides they take, without gates: a journey starts when a player boards a
 * train running a service, follows the stops the train reaches, and is charged once the player has
 * been off trains for the transfer window, or at once when they end it themselves. Boarding another
 * train within the window, at the same station or one connected by a transfer, continues the journey.
 *
 * <p>Billing is active only while the ledger is healthy, billing is enabled and an economy is
 * available. Otherwise nobody is refused or tracked, and journeys in progress end without a charge.
 * A payment intent is on disk before money moves, and a debit interrupted by a crash is left for
 * staff to check instead of being tried again. Not thread-safe: call it from the server thread.
 */
public final class RideBilling {
    /** Why a paid boarding was refused. */
    public enum Reason { BALANCE, DEBT, REVIEW }

    /**
     * @param amount  the balance needed, or the amount owed
     * @param receipt the charge to settle, when there is one
     */
    public record Refusal(Reason reason, double amount, String currency, @Nullable String receipt) {
    }

    public enum Boarding { UNTRACKED, STARTED, CONTINUED, SAME_TRAIN }

    /** Settled receipts kept for {@code /atcs fare receipts}; outstanding ones are always kept. */
    static final int KEPT_RECEIPTS = 1000;
    /** A journey with more rides than this is charged and a new one begun, also for riders who never get off. */
    static final int MAX_LEGS = 64;
    /** The same for a rider going round and round on a circular service, which is one ride. */
    static final int MAX_PATH = 256;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final BillingLedger ledger;
    private final BillingLedger.State state;
    private final Supplier<Network> networks;
    private final Supplier<FareTable> tariffs;
    private final RouteMeasure measure;
    private final FarePayment payment;
    private final Consumer<Charge> receipts;
    private boolean failed;
    private boolean dirty;

    /**
     * @param tariffs  the fares to begin new journeys with; journeys keep the fares they began with
     * @param receipts told of every finished journey: paid, free, declined (still DUE) or UNCERTAIN
     */
    public RideBilling(BillingLedger ledger, Supplier<Network> networks, Supplier<FareTable> tariffs,
                       RouteMeasure measure, FarePayment payment, Consumer<Charge> receipts, long now) throws IOException {
        this.ledger = ledger;
        this.networks = networks;
        this.tariffs = tariffs;
        this.measure = measure;
        this.payment = payment;
        this.receipts = receipts;
        state = ledger.load();
        boolean interrupted = false;
        for (Map.Entry<String, Charge> entry : state.charges().entrySet()) {
            // Vault has no idempotency key: after a crash we cannot know whether an in-flight debit ran.
            if (entry.getValue().status() == Status.PROCESSING) {
                entry.setValue(entry.getValue().withStatus(Status.UNCERTAIN, entry.getValue().at()));
                interrupted = true;
            }
        }
        // Nobody is still on a train the server was stopped under; give them the window to board again.
        state.rides().replaceAll((player, ride) -> ride.train() == null ? ride : left(ride, now));
        pruneTariffs();
        if (interrupted) {
            save(true);
        } else if (!state.rides().isEmpty()) {
            save(false);
        }
    }

    public boolean healthy() {
        return !failed;
    }

    /** Whether journeys are being tracked and charged right now. */
    public boolean active() {
        return !failed && tariffs.get().billing().enabled() && payment.available();
    }

    public List<Ride> rides() {
        return List.copyOf(state.rides().values());
    }

    public Optional<Ride> ride(UUID player) {
        return Optional.ofNullable(state.rides().get(player));
    }

    public List<Charge> charges() {
        return List.copyOf(state.charges().values());
    }

    public Optional<Charge> charge(String id) {
        return Optional.ofNullable(state.charges().get(id));
    }

    public FareTable tariff(Ride ride) {
        return state.tariffs().get(ride.tariff());
    }

    /**
     * Whether a player may board a paid train: what they owe is collected first, then they need the
     * journey minimum. Free lines, and every boarding while billing is inactive, are always allowed.
     */
    public @Nullable Refusal admission(UUID player, String line, long now) throws IOException {
        if (!active()) {
            return null;
        }
        FareTable table = tariffs.get();
        if (table.billing().freeLines().contains(line)) {
            return null;
        }
        retry(player, now);
        double due = 0;
        String first = null;
        for (Charge charge : state.charges().values()) {
            if (!charge.player().equals(player) || !charge.outstanding()) {
                continue;
            }
            if (charge.status() != Status.DUE) {
                return new Refusal(Reason.REVIEW, charge.amount(), charge.currency(), charge.id());
            }
            due += charge.amount();
            first = first == null ? charge.id() : first;
        }
        if (first != null) {
            return new Refusal(Reason.DEBT, due, table.currency(), first);
        }
        double minimum = Math.max(table.billing().minimum(), table.formula().minimum());
        if (minimum > 0 && !payment.has(player, minimum)) {
            return new Refusal(Reason.BALANCE, minimum, table.currency(), null);
        }
        return null;
    }

    /**
     * Whether a player may board a train here: as {@link #admission(UUID, String, long)}, and with enough
     * money for the ride to the next stop, on top of the journey they are continuing.
     *
     * @param index the stop of {@code service} the ride begins at
     */
    public @Nullable Refusal admission(UUID player, Service service, int index, long now) throws IOException {
        String line = service.key().lineId();
        Refusal refusal = admission(player, line, now);
        if (refusal != null || !active() || tariffs.get().billing().freeLines().contains(line)) {
            return refusal;
        }
        int next = service.nextCallingIndex(index);
        Way way = next < 0 ? null : way(service, index, next);
        if (way == null) {
            return null;
        }
        String station = service.stop(index).stationId();
        Ride before = state.rides().get(player);
        boolean continued = before != null && before.legs().size() < MAX_LEGS && connects(before, station, now);
        FareTable table = continued ? tariff(before) : tariffs.get();
        List<FareCalculator.RideLeg> legs = new ArrayList<>(continued ? before.legs() : List.of());
        List<String> path = new ArrayList<>(List.of(station));
        path.addAll(way.stations());
        legs.add(new FareCalculator.RideLeg(line, station, path.getLast(), way.stops(), way.blocks(), path));
        double fare = calculator(table).quoteRide(legs).fare();
        return fare <= 0 || payment.has(player, fare) ? null : new Refusal(Reason.BALANCE, fare, table.currency(), null);
    }

    /**
     * Whether a rider may stay on their train to its next stop: they need the money for the journey so far and
     * the way there, and owe nothing for an earlier one. Null as well for someone who has no ride.
     *
     * @param service the trip the train makes from here, which may be the one after the trip it just ended
     * @param index   the stop of {@code service} the train stands at
     */
    public @Nullable Refusal onward(UUID player, Service service, int index) {
        Ride ride = state.rides().get(player);
        String line = service.key().lineId();
        if (!active() || ride == null || ride.train() == null || tariffs.get().billing().freeLines().contains(line)) {
            return null;
        }
        int next = service.nextCallingIndex(index);
        Way way = next < 0 ? null : way(service, index, next);
        if (way == null) {
            return null;
        }
        FareTable table = tariff(ride);
        double due = 0;
        String first = null;
        for (Charge charge : state.charges().values()) {
            if (charge.player().equals(player) && charge.status() == Status.DUE) {
                due += charge.amount();
                first = first == null ? charge.id() : first;
            }
        }
        List<FareCalculator.RideLeg> legs = new ArrayList<>(ride.legs());
        FareCalculator.RideLeg last = service.key().toString().equals(ride.service()) ? legs.removeLast()
                : new FareCalculator.RideLeg(line, ride.destination(), ride.destination(), 0, 0);
        List<String> path = new ArrayList<>(last.path());
        path.addAll(way.stations());
        legs.add(new FareCalculator.RideLeg(line, last.from(), path.getLast(), Math.addExact(last.stops(), way.stops()),
                last.blocks() + way.blocks(), path));
        double fare = calculator(table).quoteRide(legs).fare();
        if (first != null && !payment.has(player, due + fare)) {
            return new Refusal(Reason.DEBT, due, table.currency(), first);
        }
        return fare <= 0 || payment.has(player, fare) ? null : new Refusal(Reason.BALANCE, fare, table.currency(), null);
    }

    /**
     * A player sat down on a train running {@code service}.
     *
     * @param index   the stop of {@code service} the train last reached, or -1 before the first one
     * @param station where the ride begins: that stop's station, or before the first one the next stop's
     */
    public Boarding board(UUID player, String name, String train, Service service, int index, String station,
                          long now) throws IOException {
        if (!active()) {
            return Boarding.UNTRACKED;
        }
        Ride previous = state.rides().get(player);
        if (previous != null && train.equals(previous.train())) {
            return Boarding.SAME_TRAIN;
        }
        if (previous != null && previous.train() != null) {
            // The exit from the last train was missed; treat it as having happened now.
            previous = left(previous, now);
            state.rides().put(player, previous);
        }
        boolean continued = previous != null && previous.legs().size() < MAX_LEGS && connects(previous, station, now);
        if (previous != null && !continued) {
            finish(player, now);
        }
        String tariff = continued ? previous.tariff() : intern(tariffs.get());
        List<FareCalculator.RideLeg> legs = new ArrayList<>(continued ? previous.legs() : List.of());
        legs.add(new FareCalculator.RideLeg(service.key().lineId(), station, station, 0, 0));
        state.rides().put(player, new Ride(continued ? previous.id() : newId(), player, name,
                train, service.key().toString(), index, now, continued ? previous.startedAt() : now, 0, tariff, legs));
        dirty = true;
        return continued ? Boarding.CONTINUED : Boarding.STARTED;
    }

    /**
     * Whether boarding at {@code station} now continues the journey: it must be boarded before the
     * window closes, where the last ride ended or across a transfer from there, and not back at the
     * station the journey began from, which starts a new one.
     */
    boolean connects(Ride ride, String station, long now) {
        if (ride.train() != null || now >= ride.expiresAt()) {
            return false;
        }
        if (tariff(ride).pricing() == FareTable.Pricing.LEGACY && station.equals(ride.origin())
                && ride.legs().stream().anyMatch(FareCalculator.RideLeg::moved)) {
            return false;
        }
        return ride.destination().equals(station) || networks.get().transfer(ride.destination(), station).isPresent();
    }

    /**
     * A train reached stop {@code index} of {@code service}, calling or passing. Every rider on it is
     * carried there along the service, counting the calling stops and track distance on the way; an
     * event missed in between still counts, but never more than one lap of a circular service.
     */
    public void visit(String train, Service service, int index, long at) throws IOException {
        if (!active() || index < 0 || index >= service.size()) {
            return;
        }
        String station = service.stop(index).stationId();
        for (Ride ride : rides()) {
            if (!train.equals(ride.train()) || !service.key().toString().equals(ride.service())
                    || at < ride.visitAt() || index == ride.lastIndex()) {
                continue;
            }
            List<FareCalculator.RideLeg> legs = new ArrayList<>(ride.legs());
            FareCalculator.RideLeg last = legs.removeLast();
            Way way = way(service, ride.lastIndex(), index);
            if (way == null) {
                // Boarded before the first stop, or the train left its route: count this stop alone,
                // never a distance that was not seen.
                boolean here = station.equals(last.to());
                way = new Way(here || !service.stop(index).stops() ? 0 : 1, 0, here ? List.of() : List.of(station));
            }
            List<String> path = new ArrayList<>(last.path());
            path.addAll(way.stations());
            legs.add(new FareCalculator.RideLeg(last.line(), last.from(), station,
                    Math.addExact(last.stops(), way.stops()), last.blocks() + way.blocks(), path));
            state.rides().put(ride.player(), new Ride(ride.id(), ride.player(), ride.name(), ride.train(),
                    ride.service(), index, at, ride.startedAt(), 0, ride.tariff(), legs));
            dirty = true;
            if (path.size() > MAX_PATH) {
                chargeAboard(ride.player(), service, index, at);
            }
        }
    }

    /** Charges a rider for the journey so far and begins a new one here, without them getting off. */
    private void chargeAboard(UUID player, Service service, int index, long at) throws IOException {
        Ride ride = state.rides().get(player);
        String station = ride.destination();
        finish(player, at);
        String tariff = intern(tariffs.get());
        state.rides().put(player, new Ride(newId(), player, ride.name(), ride.train(), service.key().toString(), index, at,
                at, 0, tariff, List.of(new FareCalculator.RideLeg(service.key().lineId(), station, station, 0, 0))));
        dirty = true;
    }

    /** What lies between two stops of a service: calling stops and stations up to the last one, and the track. */
    private record Way(int stops, double blocks, List<String> stations) {
    }

    /** The way on from one stop to another, at most a lap; null when the train does not get there. */
    private @Nullable Way way(Service service, int from, int to) {
        int stops = 0;
        double blocks = 0;
        List<String> stations = new ArrayList<>();
        int cursor = from;
        for (int step = 0; step < service.size() && cursor >= 0 && cursor < service.size(); step++) {
            double distance = measure.segmentBlocks(service, cursor).orElse(0);
            if (Double.isFinite(distance) && distance > 0) {
                blocks += distance;
            }
            cursor = service.nextIndex(cursor);
            if (cursor < 0) {
                return null;
            }
            stations.add(service.stop(cursor).stationId());
            if (service.stop(cursor).stops()) {
                stops++;
            }
            if (cursor == to) {
                return new Way(stops, blocks, stations);
            }
        }
        return null;
    }

    /** A train changed service with its riders aboard, for example continuing as the return service. */
    public void serviceChanged(String train, Service service, long at) throws IOException {
        if (!active()) {
            return;
        }
        for (Ride ride : rides()) {
            if (!train.equals(ride.train()) || ride.service().equals(service.key().toString())) {
                continue;
            }
            String station = ride.destination();
            int index = -1;
            for (int i = 0; i < service.size(); i++) {
                if (service.stop(i).stationId().equals(station)) {
                    index = i;
                    break;
                }
            }
            if (ride.legs().size() >= MAX_LEGS) {
                chargeAboard(ride.player(), service, index, at);
                continue;
            }
            List<FareCalculator.RideLeg> legs = new ArrayList<>(ride.legs());
            legs.add(new FareCalculator.RideLeg(service.key().lineId(), station, station, 0, 0));
            state.rides().put(ride.player(), new Ride(ride.id(), ride.player(), ride.name(), train,
                    service.key().toString(), index, at, ride.startedAt(), 0, ride.tariff(), legs));
            dirty = true;
        }
    }

    /** A player got off at a stop; the journey is charged once the transfer window closes. Returns the journey. */
    public Optional<Ride> leave(UUID player, long now) {
        return leave(player, now, 0);
    }

    /**
     * A player got off, perhaps between two stops: then they pay for the track they rode since the last one, and for
     * the stop they were on the way to. Otherwise jumping off just before a station would make the way there free.
     *
     * @param blocks how far the train had come from its last stop, or 0 when it had not left it
     */
    public Optional<Ride> leave(UUID player, long now, double blocks) {
        Ride ride = state.rides().get(player);
        if (ride == null || ride.train() == null) {
            return Optional.empty();
        }
        Ride off = left(ride, now);
        if (Double.isFinite(blocks) && blocks > 0) {
            List<FareCalculator.RideLeg> legs = new ArrayList<>(ride.legs());
            String line = legs.getLast().line();
            legs.add(new FareCalculator.RideLeg(line, ride.destination(), ride.destination(), 1, blocks));
            off = new Ride(off.id(), off.player(), off.name(), null, off.service(), off.lastIndex(), off.visitAt(),
                    off.startedAt(), off.expiresAt(), off.tariff(), legs);
        }
        state.rides().put(player, off);
        dirty = true;
        return Optional.of(off);
    }

    /** What the journey would cost if it ended now. */
    public FareCalculator.Quote fareSoFar(Ride ride) {
        return calculator(tariff(ride)).quoteRide(ride.legs());
    }

    /**
     * Ends rides of players no longer on their train, charges journeys whose window has closed and
     * writes changes out. While billing is inactive, journeys in progress are dropped uncharged.
     *
     * @param riding whether the player of a ride is still online and on the ride's train
     */
    public void tick(long now, Predicate<Ride> riding) throws IOException {
        if (failed) {
            return;
        }
        if (!active()) {
            if (!state.rides().isEmpty()) {
                state.rides().clear();
                pruneTariffs();
                dirty = true;
            }
        } else {
            for (Ride ride : rides()) {
                if (ride.train() != null && !riding.test(ride)) {
                    state.rides().put(ride.player(), left(ride, now));
                    dirty = true;
                } else if (ride.train() == null && now >= ride.expiresAt()) {
                    finish(ride.player(), now);
                }
            }
        }
        flush();
    }

    public void flush() throws IOException {
        if (dirty && !failed) {
            save(false);
        }
    }

    /**
     * Ends a journey between trains now, as the rider asked, instead of when the window closes, and
     * charges it. Empty when billing is inactive or the player has no journey or is still on its train.
     */
    public Optional<Charge> end(UUID player, long now) throws IOException {
        Ride ride = state.rides().get(player);
        if (!active() || ride == null || ride.train() != null) {
            return Optional.empty();
        }
        return Optional.ofNullable(finish(player, now));
    }

    /**
     * Charges a journey now. Its bill is on disk before the debit, so it can never be charged twice.
     * Returns the receipt as it stands after collecting, or {@code null} when there was no journey.
     */
    @Nullable Charge finish(UUID player, long now) throws IOException {
        Ride ride = state.rides().get(player);
        if (ride == null) {
            return null;
        }
        FareTable tariff = tariff(ride);
        FareCalculator.Quote quote = calculator(tariff).quoteRide(ride.legs());
        double amount = BigDecimal.valueOf(quote.fare()).setScale(2, RoundingMode.HALF_UP).doubleValue();
        Charge charge = new Charge(ride.id(), player, ride.name(), ride.origin(), ride.destination(), tariff.currency(),
                amount, amount > 0 ? Status.DUE : Status.PAID, now,
                tariff.pricing() == FareTable.Pricing.LEGACY ? List.of() : quote.reasoning());
        state.rides().remove(player);
        pruneTariffs();
        dirty = true;
        if (amount <= 0) {
            receipts.accept(charge);
            return charge;
        }
        if (state.charges().containsKey(charge.id())) {
            return state.charges().get(charge.id());
        }
        state.charges().put(charge.id(), charge);
        pruneReceipts();
        save(true);
        Charge result = collect(charge.id(), now);
        receipts.accept(result);
        return result;
    }

    /** Collects what a player owes when the economy says they can pay; receipts only for what was paid. */
    public void retry(UUID player, long now) throws IOException {
        if (!active()) {
            return;
        }
        for (Charge charge : charges()) {
            if (charge.player().equals(player) && charge.status() == Status.DUE) {
                Charge result = collect(charge.id(), now);
                if (result.status() == Status.PAID) {
                    receipts.accept(result);
                }
            }
        }
    }

    private Charge collect(String id, long now) throws IOException {
        Charge charge = state.charges().get(id);
        if (charge.status() != Status.DUE || !payment.available() || !payment.has(charge.player(), charge.amount())) {
            return charge;
        }
        state.charges().put(id, charge.withStatus(Status.PROCESSING, now));
        save(true);
        FarePayment.Result result;
        try {
            result = payment.withdraw(charge.player(), charge.amount());
        } catch (RuntimeException exception) {
            result = FarePayment.Result.UNCERTAIN;
        }
        Charge updated = charge.withStatus(switch (result) {
            case PAID -> Status.PAID;
            case DECLINED -> Status.DUE;
            case UNCERTAIN -> Status.UNCERTAIN;
        }, now);
        state.charges().put(id, updated);
        save(true);
        return updated;
    }

    /**
     * Settles an outstanding receipt by hand: {@code PAID} when the money did leave the account,
     * {@code WAIVED} to forgive it, {@code DUE} to collect it again at the next boarding, only once
     * the account shows it was not taken. Never moves money itself.
     */
    public Charge resolve(String id, Status status, long now) throws IOException {
        Charge charge = state.charges().get(id);
        if (charge == null || !charge.outstanding()) {
            throw new IllegalArgumentException("No outstanding receipt " + id);
        }
        if (status != Status.PAID && status != Status.WAIVED && status != Status.DUE) {
            throw new IllegalArgumentException("A receipt can be marked paid, waived or due again");
        }
        requireHealthy();
        Charge updated = charge.withStatus(status, now);
        state.charges().put(id, updated);
        save(true);
        return updated;
    }

    private Ride left(Ride ride, long now) {
        long window = tariff(ride).billing().transferWindowSeconds() * 1000L;
        return new Ride(ride.id(), ride.player(), ride.name(), null, ride.service(), ride.lastIndex(), ride.visitAt(),
                ride.startedAt(), now + window, ride.tariff(), ride.legs());
    }

    private FareCalculator calculator(FareTable tariff) {
        Network network = networks.get();
        return new FareCalculator(tariff, network, RoutePlanner.of(network, new TravelTimes(0.3), measure));
    }

    /** A receipt number short enough to read out: eight hex digits, unique among those kept. */
    private String newId() {
        while (true) {
            String id = String.format("%08x", RANDOM.nextInt());
            if (!state.charges().containsKey(id) && state.rides().values().stream().noneMatch(ride -> ride.id().equals(id))) {
                return id;
            }
        }
    }

    /** Journeys share a stored copy of the fares they began under instead of each carrying one. */
    private String intern(FareTable table) {
        for (Map.Entry<String, FareTable> entry : state.tariffs().entrySet()) {
            if (entry.getValue().equals(table)) {
                return entry.getKey();
            }
        }
        String id = UUID.randomUUID().toString();
        state.tariffs().put(id, table);
        return id;
    }

    private void pruneTariffs() {
        Set<String> used = new HashSet<>();
        state.rides().values().forEach(ride -> used.add(ride.tariff()));
        state.tariffs().keySet().retainAll(used);
    }

    private void pruneReceipts() {
        long settled = state.charges().values().stream().filter(charge -> !charge.outstanding()).count();
        Iterator<Charge> iterator = state.charges().values().iterator();
        while (settled > KEPT_RECEIPTS && iterator.hasNext()) {
            if (!iterator.next().outstanding()) {
                iterator.remove();
                settled--;
            }
        }
    }

    private void requireHealthy() throws IOException {
        if (failed) {
            throw new IOException("The fare ledger could not be written; automatic fares are stopped until a restart");
        }
    }

    private void save(boolean durable) throws IOException {
        requireHealthy();
        try {
            ledger.save(state, durable);
            dirty = false;
        } catch (IOException exception) {
            failed = true;
            throw exception;
        }
    }
}
