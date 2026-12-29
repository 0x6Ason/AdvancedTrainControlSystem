package dev.advancedtrains.atcs.fare;

import dev.advancedtrains.atcs.network.Ids;
import dev.advancedtrains.atcs.network.Network;
import dev.advancedtrains.atcs.network.Service;
import dev.advancedtrains.atcs.operation.RoutePlanner;
import org.jspecify.annotations.Nullable;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalDouble;

/** Works a fare out from the table and, for the formula, from the route the planner finds. */
public final class FareCalculator {

    public enum Layer { PAIR, ZONE, FORMULA, NONE, COMBINED }

    /** One observed ride, not a route inferred by the planner; stations need not differ for a loop ride. */
    public record RideLeg(String line, String from, String to, int stops, double blocks, List<String> path) {
        public RideLeg(String line, String from, String to, int stops, double blocks) {
            this(line, from, to, stops, blocks, null);
        }

        public RideLeg {
            line = Ids.normalize("line", line);
            from = Ids.normalize("station", from);
            to = Ids.normalize("station", to);
            if (stops < 0) {
                throw new IllegalArgumentException("ride stops: cannot be negative");
            }
            FareTable.nonnegative("ride blocks", blocks);
            // Old ledgers did not record intermediate stations. Never invent their missing path.
            path = path == null ? (from.equals(to) ? List.of(from) : List.of(from, to))
                    : path.stream().map(station -> Ids.normalize("station", station)).toList();
            if (path.isEmpty() || !path.getFirst().equals(from) || !path.getLast().equals(to)) {
                throw new IllegalArgumentException("ride path must start and end at its recorded stations");
            }
        }

        public boolean moved() {
            return stops > 0 || blocks > 0 || !from.equals(to);
        }
    }

    /**
     * @param reasoning why, in lines an operator can read
     * @param route     the route the formula assumed, when it was used
     */
    public record Quote(double fare, Layer layer, List<String> reasoning, RoutePlanner.@Nullable Route route) {
        public Quote {
            reasoning = List.copyOf(reasoning);
        }
    }

    private final FareTable table;
    private final Network network;
    private final RoutePlanner planner;
    private final FareExpression expression;
    /** How many stops a hop from one station to the next counts for, by line and stations. */
    private final Map<String, Integer> hops = new HashMap<>();

    public FareCalculator(FareTable table, Network network, RoutePlanner planner) {
        this.table = table;
        this.network = network;
        this.planner = planner;
        this.expression = FareExpression.compile(table.expression());
    }

    public FareTable table() {
        return table;
    }

    public RoutePlanner planner() {
        return planner;
    }

    /** The fare between two stations, or empty when a station is unknown or the formula finds no route. */
    public Optional<Quote> quote(String from, String to) {
        if (network.station(from).isEmpty() || network.station(to).isEmpty()) {
            return Optional.empty();
        }
        if (from.equals(to)) {
            return Optional.of(new Quote(0, Layer.NONE, List.of("same station"), null));
        }
        if (table.pricing() != FareTable.Pricing.LEGACY || table.billing().hasPricingRules()) {
            Optional<RoutePlanner.Route> planned = planner.route(from, to);
            if (planned.isPresent()) {
                RoutePlanner.Route route = planned.get();
                List<RideLeg> legs = route.legs().stream().filter(leg -> !leg.walk())
                        .map(leg -> new RideLeg(leg.service().lineId(), leg.from(), leg.to(), leg.stops(), leg.blocks(), leg.path()))
                        .toList();
                Quote quote = quoteRide(legs);
                List<String> reasoning = new ArrayList<>();
                reasoning.add("planned route: " + describe(route)
                        + (route.distanceKnown() ? "" : " (distance not fully recorded)"));
                reasoning.addAll(quote.reasoning());
                return Optional.of(new Quote(quote.fare(), quote.layer(), reasoning, route));
            }
        }
        if (table.pricing() != FareTable.Pricing.LEGACY) {
            return Optional.empty();
        }
        Quote legacy = quoteLegacy(from, to);
        double fare = Math.max(legacy.fare(), table.billing().minimum());
        if (fare == legacy.fare()) {
            return Optional.of(legacy);
        }
        List<String> reasoning = new ArrayList<>(legacy.reasoning());
        reasoning.add("billing minimum " + table.format(fare));
        return Optional.of(new Quote(fare, legacy.layer(), reasoning, legacy.route()));
    }

    private Quote quoteLegacy(String from, String to) {
        Optional<FareTable.Pair> pair = table.pair(from, to);
        if (pair.isPresent()) {
            return new Quote(pair.get().fare(), Layer.PAIR, List.of("explicit fare for "
                    + network.stationName(from) + " and " + network.stationName(to)
                    + (pair.get().keep() ? " (set by hand)" : " (from the last apply)")), null);
        }
        Optional<Double> zoneFare = table.zoneFare(from, to);
        if (zoneFare.isPresent()) {
            return new Quote(zoneFare.get(), Layer.ZONE, List.of("zone fare " + table.zone(from).orElse("?")
                    + " to " + table.zone(to).orElse("?")), null);
        }
        FareTable.Formula formula = table.formula();
        Optional<RoutePlanner.Route> route = planner.route(from, to);
        if (route.isEmpty()) {
            return new Quote(formula.finish(formula.flat()), Layer.NONE,
                    List.of("no route between the stations; the flat fare applies"), null);
        }
        RoutePlanner.Route found = route.get();
        List<String> reasoning = new ArrayList<>();
        double fare = formula.flat();
        int stops = formula.countPassed() ? found.legs().stream().filter(leg -> !leg.walk())
                .mapToInt(leg -> stops(leg.service().lineId(), leg.stops(), leg.path())).sum() : found.stops();
        reasoning.add("route: " + describe(found) + " (" + stops + " stops, " + found.changes() + " changes"
                + (found.distanceKnown() ? ", " + Math.round(found.blocks()) + " blocks" : ", distance not fully recorded") + ")");
        if (formula.flat() > 0) {
            reasoning.add("flat " + table.format(formula.flat()));
        }
        if (formula.perStop() > 0) {
            fare += formula.perStop() * stops;
            reasoning.add(stops + " stops at " + table.format(formula.perStop()) + " = " + table.format(formula.perStop() * stops));
        }
        if (formula.perChange() > 0 && found.changes() > 0) {
            fare += formula.perChange() * found.changes();
            reasoning.add(found.changes() + " changes at " + table.format(formula.perChange()) + " = " + table.format(formula.perChange() * found.changes()));
        }
        if (formula.usesDistance()) {
            double distance = formula.distanceFare(found.blocks());
            fare += distance;
            reasoning.add("distance of " + Math.round(found.blocks()) + " blocks: " + table.format(cents(distance))
                    + (found.distanceKnown() ? "" : " (part of the track is not recorded yet)"));
        }
        for (RoutePlanner.Leg leg : found.legs()) {
            FareTable.LineFare own = leg.walk() ? null : table.lineFares().get(leg.service().lineId());
            if (own != null) {
                fare += own.of(leg.blocks());
                reasoning.add(describe(leg.service().lineId(), own, 1, leg.blocks()));
            }
        }
        double finished = formula.finish(fare);
        if (finished != fare) {
            reasoning.add(String.format(Locale.ROOT, "%s rounded to %s", table.format(fare), table.format(finished)));
        }
        return new Quote(finished, Layer.FORMULA, reasoning, found);
    }

    /**
     * Prices an observed journey without consulting the planner or requiring its stations to still exist.
     * The caller groups legs into one journey using the transfer window; these legs carry no timestamps.
     * Continuous same-line rides merge before pair/zone/formula lookup. Each formula leg is rounded, but
     * its minimum is deferred until after all discounts. A different paid line gets
     * {@code max(0, legFare * (1 - percent / 100) - fixedDiscount)}. Free rides and stationary seat hops
     * never create transfer eligibility, and a hop that did not travel costs nothing by itself. Billing's
     * minimum, and the formula minimum when used, floor the paid journey once, including one that only
     * boarded and left a paid train at the same station; a journey containing only free lines costs zero.
     */
    public Quote quoteRide(List<RideLeg> legs) {
        if (table.pricing() != FareTable.Pricing.LEGACY) {
            return combined(legs);
        }
        FareTable.Billing billing = table.billing();
        FareTable.Formula formula = table.formula();
        List<String> reasoning = new ArrayList<>();
        String lastPaidLine = null;
        boolean stationaryPaid = legs.stream().anyMatch(leg -> !leg.moved() && !billing.freeLines().contains(leg.line()));
        boolean paidRide = false;
        boolean usedFormula = false;
        double total = 0;
        Layer layer = Layer.NONE;
        for (RideLeg leg : mergeRides(legs)) {
            String description = leg.line() + " " + leg.from() + " to " + leg.to();
            if (billing.freeLines().contains(leg.line())) {
                reasoning.add(description + ": free line");
                continue;
            }
            paidRide = true;
            boolean transfer = lastPaidLine != null && !lastPaidLine.equals(leg.line());
            Optional<FareTable.Pair> pair = table.pair(leg.from(), leg.to());
            Optional<Double> zone = table.zoneFare(leg.from(), leg.to());
            double fare;
            Layer legLayer;
            if (pair.isPresent()) {
                fare = pair.get().fare();
                legLayer = Layer.PAIR;
            } else if (zone.isPresent()) {
                fare = zone.get();
                legLayer = Layer.ZONE;
            } else {
                FareTable.LineFare own = table.lineFares().get(leg.line());
                fare = formula.round(formula.flat() + formula.perStop() * leg.stops() + formula.distanceFare(leg.blocks())
                        + (own == null ? 0 : own.of(leg.blocks())) + (transfer ? formula.perChange() : 0));
                legLayer = Layer.FORMULA;
                usedFormula = true;
            }
            reasoning.add(description + ": " + legLayer.name().toLowerCase(Locale.ROOT) + " " + table.format(fare)
                    + " (" + leg.stops() + " stops, " + Math.round(leg.blocks()) + " blocks)"
                    + (transfer && legLayer == Layer.FORMULA && formula.perChange() > 0
                    ? "; includes change " + table.format(formula.perChange()) : ""));
            if (transfer) {
                double discounted = Math.max(0, fare * (1 - billing.transferDiscountPercent() / 100) - billing.transferDiscount());
                if (discounted != fare) {
                    reasoning.add("transfer from " + lastPaidLine + ": " + table.format(fare) + " -> " + table.format(discounted));
                }
                fare = discounted;
            }
            total += fare;
            FareTable.nonnegative("journey fare", total);
            if (legLayer.ordinal() < layer.ordinal()) {
                layer = legLayer;
            }
            lastPaidLine = leg.line();
        }
        if (!paidRide && !stationaryPaid) {
            if (reasoning.isEmpty()) {
                reasoning.add("no paid ride");
            }
            return new Quote(0, Layer.NONE, reasoning, null);
        }
        if (!paidRide) {
            reasoning.add("boarded and left a paid train without travelling");
        }
        double minimum = Math.max(billing.minimum(), usedFormula || !paidRide ? formula.minimum() : 0);
        if (total < minimum) {
            reasoning.add("journey minimum " + table.format(minimum));
            total = minimum;
        }
        return new Quote(total, layer, reasoning, null);
    }

    /** Components describe the whole observed journey, never just its endpoints. */
    private Quote combined(List<RideLeg> rides) {
        FareTable.Formula formula = table.formula();
        FareTable.Billing billing = table.billing();
        Map<String, Double> amounts = new LinkedHashMap<>();
        Map<String, Integer> zoneCounts = new LinkedHashMap<>(), pairCounts = new LinkedHashMap<>();
        Map<String, Integer> lineRides = new LinkedHashMap<>();
        Map<String, Double> lineBlocks = new LinkedHashMap<>();
        double lineFares = 0;
        List<String> reasoning = new ArrayList<>();
        int stops = 0, changes = 0;
        double blocks = 0, discounts = 0, subtotal = 0;
        String lastPaid = null;
        boolean paid = rides.stream().anyMatch(ride -> !billing.freeLines().contains(ride.line()));
        for (RideLeg ride : mergeRides(rides)) {
            if (billing.freeLines().contains(ride.line())) {
                continue;
            }
            boolean transfer = lastPaid != null && !lastPaid.equals(ride.line());
            stops = Math.addExact(stops, ride.stops());
            blocks += ride.blocks();
            FareTable.nonnegative("journey distance", blocks);
            if (transfer) {
                changes++;
            }
            put(amounts, "base", formula.flat(), formula.flat() > 0);
            put(amounts, "stops", stops * formula.perStop(), formula.perStop() > 0);
            put(amounts, "changes", changes * formula.perChange(), formula.perChange() > 0 && changes > 0);
            FareTable.LineFare own = table.lineFares().get(ride.line());
            if (own != null) {
                lineFares += own.of(ride.blocks());
                lineRides.merge(ride.line(), 1, Integer::sum);
                lineBlocks.merge(ride.line(), ride.blocks(), Double::sum);
            }
            put(amounts, "distance", formula.distanceFare(blocks) + lineFares, formula.usesDistance() || !lineRides.isEmpty());
            String zone = table.zone(ride.path().getFirst()).orElse(null);
            for (int index = 1; index < ride.path().size(); index++) {
                String from = ride.path().get(index - 1), to = ride.path().get(index);
                // A station nobody put in a zone yet counts as being in the one before it, so that the
                // way from one zone into another costs the same with it in between.
                String next = table.zone(to).orElse(null);
                Double crossing = zone == null || next == null ? null : table.zoneFares().get(FareTable.zoneKey(zone, next));
                if (crossing != null) {
                    add(amounts, "zones", crossing);
                    zoneCounts.merge(FareTable.zoneKey(zone, next), 1, Math::addExact);
                }
                zone = next == null ? zone : next;
                table.pair(from, to).ifPresent(pair -> {
                    add(amounts, "pairs", pair.fare());
                    pairCounts.merge(FareTable.pairKey(from, to), 1, Math::addExact);
                });
            }
            double formulaFare = amounts.getOrDefault("base", 0.0) + amounts.getOrDefault("stops", 0.0)
                    + amounts.getOrDefault("changes", 0.0) + amounts.getOrDefault("distance", 0.0);
            put(amounts, "formula", formulaFare, amounts.containsKey("base") || amounts.containsKey("stops")
                    || amounts.containsKey("changes") || amounts.containsKey("distance"));
            double next = expression.evaluate(amounts);
            if (transfer) {
                // Discount only the new paid line's contribution, never the journey already ridden.
                double contribution = Math.max(0, next - subtotal);
                discounts += Math.min(contribution, contribution * billing.transferDiscountPercent() / 100 + billing.transferDiscount());
                FareTable.nonnegative("transfer discounts", discounts);
            }
            subtotal = next;
            lastPaid = ride.line();
        }
        if (paid && lastPaid == null) {
            put(amounts, "base", formula.flat(), formula.flat() > 0);
            put(amounts, "formula", formula.flat(), formula.flat() > 0);
            subtotal = expression.evaluate(amounts);
        }
        if (amounts.containsKey("base")) {
            reasoning.add("Base fare (once): " + table.format(amounts.get("base")));
        }
        if (amounts.containsKey("stops")) {
            reasoning.add("Stops: " + stops + " × " + table.format(formula.perStop()) + " = " + table.format(amounts.get("stops")));
        }
        if (amounts.containsKey("changes")) {
            reasoning.add("Paid-line changes: " + changes + " × " + table.format(formula.perChange()) + " = " + table.format(amounts.get("changes")));
        }
        if (amounts.containsKey("distance")) {
            if (formula.usesDistance()) {
                double distance = formula.distanceFare(blocks);
                reasoning.add((formula.bands().isEmpty() ? "Distance: " + Math.round(blocks) + " blocks × "
                        + table.format(formula.per100Blocks()) + " per 100 = " : "Distance band (" + Math.round(blocks) + " recorded blocks): ")
                        + table.format(cents(distance)));
            }
            lineRides.forEach((line, count) -> reasoning.add(describe(line, table.lineFares().get(line), count, lineBlocks.get(line))));
        }
        zoneCounts.forEach((key, count) -> reasoning.add("Zone " + key + ": " + count + " × "
                + table.format(table.zoneFares().get(key)) + " = " + table.format(count * table.zoneFares().get(key))));
        pairCounts.forEach((key, count) -> {
            List<String> stations = FareTable.stationsOf(key);
            double fare = table.pairs().get(key).fare();
            reasoning.add("Station supplement " + network.stationName(stations.getFirst()) + " ↔ "
                    + network.stationName(stations.getLast()) + ": " + count + " × " + table.format(fare)
                    + " = " + table.format(count * fare));
        });
        double discount = Math.min(subtotal, discounts);
        double discounted = subtotal - discount;
        double rounded = formula.round(discounted);
        double minimum = paid ? Math.max(billing.minimum(), formula.minimum()) : 0;
        double total = Math.max(rounded, minimum);
        double money = BigDecimal.valueOf(total).setScale(2, RoundingMode.HALF_UP).doubleValue();
        boolean added = table.pricing() == FareTable.Pricing.CUMULATIVE;
        if (!paid) {
            reasoning.add("Free journey: no paid lines");
        } else if (!added) {
            reasoning.add("Rule: " + table.expression());
        }
        // Added-up amounts already make the total unless something below adjusts it.
        if (paid && (!added || money != subtotal)) {
            reasoning.add("Subtotal: " + table.format(subtotal));
        }
        if (discount > 0) {
            reasoning.add("Transfer discount: −" + table.format(discount));
        }
        if (rounded != discounted) {
            reasoning.add("Rounding: " + table.format(discounted) + " → " + table.format(rounded));
        }
        if (total > rounded) {
            reasoning.add("Minimum adjustment: +" + table.format(total - rounded) + " (minimum " + table.format(minimum) + ")");
        }
        if (money != total) {
            reasoning.add("Currency rounding: " + table.format(money));
        }
        reasoning.add("Total: " + table.format(money));
        for (RideLeg ride : mergeRides(rides)) {
            String label = "Route (" + ride.line() + (billing.freeLines().contains(ride.line()) ? ", free" : "") + "): ";
            // Keep each chat line readable without discarding stations on long or repeated loops.
            for (int index = 0; index < ride.path().size(); index += 7) {
                reasoning.add(label + String.join(" → ", ride.path().subList(index, Math.min(index + 8, ride.path().size()))
                        .stream().map(network::stationName).toList()));
                if (index + 8 >= ride.path().size()) {
                    break;
                }
            }
        }
        return new Quote(money, Layer.COMBINED, reasoning, null);
    }

    private static void put(Map<String, Double> amounts, String component, double amount, boolean applicable) {
        FareTable.nonnegative(component, amount);
        if (applicable) {
            amounts.put(component, amount);
        }
    }

    private static void add(Map<String, Double> amounts, String component, double amount) {
        put(amounts, component, amounts.getOrDefault(component, 0.0) + amount, true);
    }

    /** What a line costs on top, for a receipt. */
    private String describe(String line, FareTable.LineFare own, int rides, double blocks) {
        List<String> parts = new ArrayList<>();
        if (own.boarding() > 0) {
            parts.add((rides > 1 ? rides + " × " : "") + table.format(own.boarding()));
        }
        if (own.per100Blocks() > 0) {
            parts.add(Math.round(blocks) + " blocks × " + table.format(own.per100Blocks()) + " per 100");
        }
        return network.line(line).map(known -> known.name()).orElse("Line " + line) + ": " + String.join(" + ", parts) + " = "
                + table.format(cents(rides * own.boarding() + own.per100Blocks() * blocks / 100));
    }

    private static double cents(double money) {
        return BigDecimal.valueOf(money).setScale(2, RoundingMode.HALF_UP).doubleValue();
    }

    /** The stops a ride is charged for: those it called at, or with passed stops counted, those a train calling everywhere has. */
    private int stops(String line, int called, List<String> path) {
        if (!table.formula().countPassed()) {
            return called;
        }
        int all = 0;
        for (int index = 1; index < path.size(); index++) {
            all += hop(line, path.get(index - 1), path.get(index));
        }
        return Math.max(called, all);
    }

    /**
     * How many stops lie on the way from a station to the next one of a service, that one included. Services of the
     * line that go the same way, over about the same length of track, may call at stations this one does not list.
     */
    private int hop(String line, String from, String to) {
        if (from.equals(to)) {
            return 0;
        }
        return hops.computeIfAbsent(line + " " + from + " " + to, key -> {
            double direct = Double.MAX_VALUE;
            List<Way> ways = new ArrayList<>();
            for (Service service : network.line(line).map(known -> known.services().values()).orElse(List.of())) {
                for (int start = 0; start < service.size(); start++) {
                    Way way = service.stop(start).stationId().equals(from) ? way(service, start, to) : null;
                    if (way != null && way.blocks() > 0) {
                        ways.add(way);
                        direct = way.stops() == 1 ? Math.min(direct, way.blocks()) : direct;
                    }
                }
            }
            double longest = direct == Double.MAX_VALUE ? 0 : direct * SAME_WAY + 32;
            return ways.stream().filter(way -> way.blocks() <= longest).mapToInt(Way::stops).max().orElse(1);
        });
    }

    /** Tracks of one line between the same stations differ by less than this; the other way round a circle is longer. */
    private static final double SAME_WAY = 1.25;

    private record Way(int stops, double blocks) {
    }

    /** The way along a service from one of its stops to the next at a station, or null when it does not get there or is not measured. */
    private @Nullable Way way(Service service, int start, String to) {
        double blocks = 0;
        int cursor = start;
        for (int step = 1; step <= service.size(); step++) {
            OptionalDouble length = planner.measure().segmentBlocks(service, cursor);
            cursor = service.nextIndex(cursor);
            if (cursor < 0 || length.isEmpty() || !Double.isFinite(length.getAsDouble())) {
                return null;
            }
            blocks += length.getAsDouble();
            if (service.stop(cursor).stationId().equals(to)) {
                return new Way(step, blocks);
            }
        }
        return null;
    }

    private List<RideLeg> mergeRides(List<RideLeg> rides) {
        List<RideLeg> merged = new ArrayList<>();
        for (RideLeg ridden : rides) {
            // A seat hop that went nowhere cannot split a continuous ride into two fares.
            if (!ridden.moved()) {
                continue;
            }
            RideLeg leg = new RideLeg(ridden.line(), ridden.from(), ridden.to(), stops(ridden.line(), ridden.stops(), ridden.path()),
                    ridden.blocks(), ridden.path());
            if (!merged.isEmpty()) {
                RideLeg last = merged.get(merged.size() - 1);
                if (last.line().equals(leg.line()) && last.to().equals(leg.from())) {
                    List<String> path = new ArrayList<>(last.path());
                    path.addAll(leg.path().subList(1, leg.path().size()));
                    merged.set(merged.size() - 1, new RideLeg(last.line(), last.from(), leg.to(),
                            Math.addExact(last.stops(), leg.stops()), last.blocks() + leg.blocks(), path));
                    continue;
                }
            }
            merged.add(leg);
        }
        return merged;
    }

    private String describe(RoutePlanner.Route route) {
        List<String> parts = new ArrayList<>();
        for (RoutePlanner.Leg leg : route.legs()) {
            parts.add((leg.walk() ? "walk" : String.valueOf(leg.service())) + " to " + network.stationName(leg.to()));
        }
        return String.join(", ", parts);
    }
}
