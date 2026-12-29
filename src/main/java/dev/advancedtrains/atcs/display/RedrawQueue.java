package dev.advancedtrains.atcs.display;

import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * The displays waiting to be drawn. A railway can have hundreds, and one change to the network may
 * alter any of them; drawn in one go they would stop the server for seconds, so each tick draws
 * for a short while and leaves the rest to the next. Displays that show nothing yet come first,
 * so a new one appears at once.
 */
final class RedrawQueue {
    private final Set<String> blank = new LinkedHashSet<>();
    private final Set<String> outdated = new LinkedHashSet<>();

    /** Puts a display in the queue; one already waiting keeps its place. */
    void add(String id, boolean showsSomething) {
        if (showsSomething) {
            if (!blank.contains(id)) {
                outdated.add(id);
            }
        } else {
            outdated.remove(id);
            blank.add(id);
        }
    }

    /** Draws waiting displays until the time is used up, always at least one. */
    void drain(long nanos, LongSupplier clock, Consumer<String> draw) {
        long start = clock.getAsLong();
        while (!isEmpty()) {
            Iterator<String> next = (blank.isEmpty() ? outdated : blank).iterator();
            String id = next.next();
            next.remove();
            draw.accept(id);
            if (clock.getAsLong() - start >= nanos) {
                return;
            }
        }
    }

    boolean isEmpty() {
        return blank.isEmpty() && outdated.isEmpty();
    }

    int size() {
        return blank.size() + outdated.size();
    }
}
