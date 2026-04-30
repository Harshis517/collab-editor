package editor.crdt;

import java.util.*;

/**
 * A vector clock for tracking causality across distributed peers.
 *
 * ┌─────────────────────────────────────────────────────────────┐
 * │  THE CAUSALITY PROBLEM                                      │
 * │                                                             │
 * │  Peer A sends: "insert X after ROOT" (op #1)               │
 * │  Peer A sends: "insert Y after X"    (op #2)               │
 * │                                                             │
 * │  Peer B receives op #2 BEFORE op #1. If it applies op #2   │
 * │  first, it can't find X (the left anchor), so the document │
 * │  becomes inconsistent.                                      │
 * │                                                             │
 * │  Vector clocks let us detect this: op #2 has a clock entry │
 * │  {A:2}, meaning "I've seen 2 ops from A". Peer B has only  │
 * │  seen {A:0}, so it knows op #2 is causally ahead — buffer  │
 * │  it until op #1 arrives and is applied.                     │
 * └─────────────────────────────────────────────────────────────┘
 *
 * Structure: Map<peerId, sequenceNumber>
 *   clock[p] = N means "I have seen all N operations from peer p"
 *
 * Three operations:
 *   increment(peerId)     — I'm creating a new operation
 *   merge(other)          — I've received a message; take max per entry
 *   happensBefore(other)  — Did this clock causally precede another?
 */
public class VectorClock {

    private final Map<String, Long> clock;

    public VectorClock() {
        this.clock = new HashMap<>();
    }

    /** Copy constructor */
    public VectorClock(VectorClock other) {
        this.clock = new HashMap<>(other.clock);
    }

    /** Deep copy from raw map (for deserialization) */
    public VectorClock(Map<String, Long> entries) {
        this.clock = new HashMap<>(entries);
    }

    // ── Mutation ──────────────────────────────────────────────────

    /**
     * Increment the local peer's entry before sending a new operation.
     * Returns the new timestamp value (used as the CharId timestamp).
     */
    public long increment(String peerId) {
        long next = clock.getOrDefault(peerId, 0L) + 1;
        clock.put(peerId, next);
        return next;
    }

    /**
     * Merge another clock into this one — take the maximum value per entry.
     * Called when receiving any message from a remote peer.
     *
     * After merge, this clock reflects the union of what both peers have seen.
     */
    public void merge(VectorClock other) {
        for (var entry : other.clock.entrySet()) {
            clock.merge(entry.getKey(), entry.getValue(), Math::max);
        }
    }

    // ── Queries ───────────────────────────────────────────────────

    /**
     * Get the highest sequence number seen from a specific peer.
     */
    public long get(String peerId) {
        return clock.getOrDefault(peerId, 0L);
    }

    /**
     * Does this clock happen-before `other`?
     *
     * A happens-before B if:
     *   - For every peer p: this[p] <= other[p]
     *   - For at least one peer p: this[p] < other[p]
     *
     * If neither A≤B nor B≤A, the events are CONCURRENT (both can coexist
     * — this is exactly the situation CRDTs are designed to handle).
     */
    public boolean happensBefore(VectorClock other) {
        boolean strictlyLess = false;
        Set<String> allPeers = new HashSet<>(clock.keySet());
        allPeers.addAll(other.clock.keySet());

        for (String peer : allPeers) {
            long mine  = this.get(peer);
            long theirs = other.get(peer);
            if (mine > theirs) return false;       // We're ahead on this peer — not before
            if (mine < theirs) strictlyLess = true; // We're behind on at least one
        }
        return strictlyLess;
    }

    /**
     * Is this clock concurrent with `other`?
     * Concurrent = neither happens-before the other.
     */
    public boolean isConcurrentWith(VectorClock other) {
        return !this.happensBefore(other) && !other.happensBefore(this) && !this.equals(other);
    }

    /**
     * Check whether a specific operation (peerId, timestamp) has been
     * delivered. Used by the delivery buffer to decide if causal
     * dependencies are satisfied.
     *
     * An operation (p, t) is delivered if clock[p] >= t.
     */
    public boolean hasDelivered(String peerId, long timestamp) {
        return get(peerId) >= timestamp;
    }

    /**
     * Mark that we've delivered operation (peerId, timestamp).
     * Only advances the clock if this is the next expected operation in sequence.
     * (Operations must be delivered in order per peer for causal consistency.)
     */
    public void markDelivered(String peerId, long timestamp) {
        long current = get(peerId);
        if (timestamp == current + 1) {
            clock.put(peerId, timestamp);
        } else if (timestamp > current + 1) {
            // Gap detected — caller should have used the delivery buffer
            throw new IllegalStateException(
                "Causal gap: expected op " + (current+1) + " from " + peerId + " but got " + timestamp);
        }
        // timestamp <= current: already delivered, ignore
    }

    /** Raw map for serialization / network transmission */
    public Map<String, Long> asMap() {
        return Collections.unmodifiableMap(clock);
    }

    @Override
    public boolean equals(Object o) {
        if (!(o instanceof VectorClock vc)) return false;
        return clock.equals(vc.clock);
    }

    @Override
    public int hashCode() { return clock.hashCode(); }

    @Override
    public String toString() {
        // Sort for deterministic display
        var sorted = new TreeMap<>(clock);
        return sorted.toString();
    }
}
