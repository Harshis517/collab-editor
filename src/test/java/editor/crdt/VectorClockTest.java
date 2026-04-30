package editor.crdt;

import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;

@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class VectorClockTest {

    @Test @Order(1)
    @DisplayName("Increment returns monotonically increasing timestamps")
    void testIncrement() {
        VectorClock clock = new VectorClock();
        assertEquals(1L, clock.increment("alice"));
        assertEquals(2L, clock.increment("alice"));
        assertEquals(3L, clock.increment("alice"));
        assertEquals(1L, clock.increment("bob")); // Bob's own counter starts at 1
    }

    @Test @Order(2)
    @DisplayName("Merge takes max per peer entry")
    void testMerge() {
        VectorClock c1 = new VectorClock();
        c1.increment("alice"); // alice:1
        c1.increment("alice"); // alice:2

        VectorClock c2 = new VectorClock();
        c2.increment("alice"); // alice:1
        c2.increment("bob");   // bob:1
        c2.increment("bob");   // bob:2

        c1.merge(c2);
        // After merge: alice=max(2,1)=2, bob=max(0,2)=2
        assertEquals(2L, c1.get("alice"));
        assertEquals(2L, c1.get("bob"));
    }

    @Test @Order(3)
    @DisplayName("happensBefore: sequential operations are ordered")
    void testHappensBefore_Sequential() {
        VectorClock c1 = new VectorClock();
        c1.increment("alice"); // {alice:1}

        VectorClock c2 = new VectorClock(c1); // copy
        c2.increment("alice"); // {alice:2}

        assertTrue(c1.happensBefore(c2), "c1 must happen-before c2");
        assertFalse(c2.happensBefore(c1), "c2 cannot happen-before c1");
    }

    @Test @Order(4)
    @DisplayName("Concurrent clocks: neither happens-before the other")
    void testConcurrent() {
        VectorClock c1 = new VectorClock();
        c1.increment("alice"); // {alice:1}

        VectorClock c2 = new VectorClock();
        c2.increment("bob");   // {bob:1}

        // Neither happened before the other
        assertFalse(c1.happensBefore(c2));
        assertFalse(c2.happensBefore(c1));
        assertTrue(c1.isConcurrentWith(c2), "Ops from different peers at start are concurrent");
    }

    @Test @Order(5)
    @DisplayName("hasDelivered returns true when operation timestamp is known")
    void testHasDelivered() {
        VectorClock clock = new VectorClock();
        assertFalse(clock.hasDelivered("alice", 1));

        clock.increment("alice"); // alice:1
        assertTrue(clock.hasDelivered("alice", 1));
        assertFalse(clock.hasDelivered("alice", 2));
    }

    @Test @Order(6)
    @DisplayName("markDelivered advances clock in sequence")
    void testMarkDelivered() {
        VectorClock clock = new VectorClock();
        clock.markDelivered("alice", 1); // Should work (0+1=1)
        assertEquals(1L, clock.get("alice"));

        clock.markDelivered("alice", 2); // Should work (1+1=2)
        assertEquals(2L, clock.get("alice"));
    }

    @Test @Order(7)
    @DisplayName("markDelivered throws on causal gap")
    void testMarkDelivered_Gap() {
        VectorClock clock = new VectorClock();
        // Trying to deliver alice:3 when we have alice:0 — gap!
        assertThrows(IllegalStateException.class, () -> clock.markDelivered("alice", 3));
    }
}
