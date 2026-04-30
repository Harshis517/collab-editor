package editor.crdt;

import java.util.Objects;

/**
 * A globally unique identifier for a single character in the RGA.
 *
 * In a distributed system with no central coordinator, we need IDs that:
 *   1. Are unique across all peers without coordination
 *   2. Carry causality information (when was this character created?)
 *   3. Are totally orderable (for tie-breaking concurrent inserts)
 *
 * Solution: pair (peerId, logicalTimestamp).
 *   - peerId        ensures no two peers ever generate the same ID
 *   - timestamp     is the peer's Lamport clock at the time of creation;
 *                   it also tells us the causal order of operations
 *
 * Total order for tie-breaking:
 *   Compare timestamps first; if equal (concurrent), compare peerIds lexicographically.
 *   This gives a consistent, deterministic ordering on every replica.
 *
 * The ROOT sentinel (peerId="", timestamp=0) anchors the beginning of every document.
 * Every first character is inserted "after ROOT".
 */
public record CharId(String peerId, long timestamp) implements Comparable<CharId> {

    /** Sentinel: the logical beginning of every document. */
    public static final CharId ROOT = new CharId("", 0L);

    /**
     * Total order used by RGA to break ties when two peers concurrently
     * insert at the same position.
     *
     * Rule: higher timestamp wins (more recent insert goes to the right).
     * If timestamps are equal (true simultaneity), the lexicographically
     * larger peerId wins. This is arbitrary but deterministic — both replicas
     * will make the same choice independently.
     */
    @Override
    public int compareTo(CharId other) {
        int cmp = Long.compare(this.timestamp, other.timestamp);
        if (cmp != 0) return cmp;
        return this.peerId.compareTo(other.peerId);
    }

    @Override
    public String toString() {
        return peerId.isEmpty() ? "ROOT" : peerId + "@" + timestamp;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof CharId c)) return false;
        return timestamp == c.timestamp && Objects.equals(peerId, c.peerId);
    }

    @Override
    public int hashCode() {
        return Objects.hash(peerId, timestamp);
    }
}
