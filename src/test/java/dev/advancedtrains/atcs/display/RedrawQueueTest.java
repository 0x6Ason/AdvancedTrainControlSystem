package dev.advancedtrains.atcs.display;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Pictures are drawn a few each tick, so a change to a railway full of displays never stops the server. */
class RedrawQueueTest {
    private final RedrawQueue queue = new RedrawQueue();
    private final AtomicLong clock = new AtomicLong();
    private final List<String> drawn = new ArrayList<>();

    /** One tick of 4 units in which every picture takes the given time. */
    private void tick(long each) {
        queue.drain(4, clock::get, id -> {
            drawn.add(id);
            clock.addAndGet(each);
        });
    }

    @Test
    void drawsOnlyWhileThereIsTime() {
        for (int number = 0; number < 10; number++) {
            queue.add("d" + number, true);
        }
        tick(1);
        assertEquals(List.of("d0", "d1", "d2", "d3"), drawn);
        tick(100);
        assertEquals(5, drawn.size(), "one slow picture is drawn, and nothing after it");
        tick(0);
        assertEquals(10, drawn.size());
        assertTrue(queue.isEmpty());
        tick(1);
        assertEquals(10, drawn.size(), "nothing waits any more");
    }

    @Test
    void displaysThatShowNothingYetComeFirst() {
        queue.add("old", true);
        queue.add("becomes-blank", true);
        queue.add("new", false);
        queue.add("becomes-blank", false);
        queue.add("new", true);
        assertEquals(3, queue.size(), "each display waits once");
        tick(0);
        assertEquals(List.of("new", "becomes-blank", "old"), drawn);
    }

    @Test
    void changesInQuickSuccessionDoNotKeepTheLastOnesWaiting() {
        for (int change = 0; change < 5; change++) {
            for (int number = 0; number < 20; number++) {
                queue.add("d" + number, true);
            }
            tick(1);
        }
        assertEquals(20, drawn.stream().distinct().count(), "every display had its turn: " + drawn);
    }
}
