package editor.sync;

import editor.crdt.VectorClock;
import editor.log.Operation;

import java.util.List;
import java.util.Map;

/**
 * Messages exchanged between peers during synchronization.
 *
 * The sync protocol uses two phases:
 *
 * Phase 1 — HANDSHAKE
 *   Initiator sends: HELLO { peerId, vectorClock }
 *   Responder sends: HELLO { peerId, vectorClock }
 *   Now both peers know exactly what each other has.
 *
 * Phase 2 — DELTA EXCHANGE
 *   Each peer computes: "which operations does the other need?"
 *     = operations where op.timestamp > remoteClock[op.peerId]
 *   Each peer sends: OPERATIONS { ops: [...] }
 *   Receiver applies ops via DeliveryBuffer.
 *
 * Phase 3 — ACKNOWLEDGEMENT
 *   After applying all received ops, send ACK.
 *   (Optional but useful for detecting sync completion.)
 *
 * ┌─────────────────────────────────────────────────────────────┐
 * │  WHY NOT JUST SEND EVERYTHING?                              │
 * │                                                             │
 * │  Two peers who sync frequently might share 99% of their     │
 * │  log. Sending full logs every time is O(total ops).         │
 * │  The vector clock handshake reduces it to O(delta) —        │
 * │  only the operations that are genuinely missing.            │
 * └─────────────────────────────────────────────────────────────┘
 */
public sealed interface SyncMessage permits
        SyncMessage.Hello,
        SyncMessage.Operations,
        SyncMessage.Ack,
        SyncMessage.Ping,
        SyncMessage.Pong {

    /**
     * Phase 1: Handshake — "Hi, here's what I have"
     *
     * @param peerId      sender's ID
     * @param clock       sender's vector clock summary
     */
    record Hello(String peerId, VectorClock clock) implements SyncMessage {}

    /**
     * Phase 2: Delta — "Here are the operations you're missing"
     *
     * @param fromPeerId  sender's ID
     * @param operations  list of operations the receiver doesn't have yet
     */
    record Operations(String fromPeerId, List<Operation> operations) implements SyncMessage {}

    /**
     * Phase 3: Acknowledgement — "I've applied everything you sent"
     *
     * @param peerId      sender's ID
     * @param appliedCount how many operations were applied
     */
    record Ack(String peerId, int appliedCount) implements SyncMessage {}

    /** Keepalive — detect peer liveness without sending data */
    record Ping(String peerId) implements SyncMessage {}
    record Pong(String peerId) implements SyncMessage {}
}
