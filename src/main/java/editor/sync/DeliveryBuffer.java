package editor.sync;

import editor.crdt.RGA;
import editor.crdt.VectorClock;
import editor.log.Operation;

import java.util.*;
import java.util.logging.Logger;

/**
 * Causal Delivery Buffer — holds operations that arrived out of causal order.
 *
 * ┌─────────────────────────────────────────────────────────────────┐
 * │  THE PROBLEM                                                    │
 * │                                                                 │
 * │  Peer A does:                                                   │
 * │    op1: INSERT 'H' after ROOT          (ts=1)                  │
 * │    op2: INSERT 'i' after 'H'           (ts=2)                  │
 * │                                                                 │
 * │  Due to network reordering, Peer B receives op2 before op1.    │
 * │  op2 says "insert after charId=A@1" but A@1 doesn't exist yet. │
 * │  Applying op2 immediately would crash or corrupt the document.  │
 * │                                                                 │
 * │  THE SOLUTION                                                   │
 * │                                                                 │
 * │  Buffer op2. When op1 arrives and is applied, re-check the     │
 * │  buffer. Now op2's dependency (A@1) is satisfied — apply it.   │
 * │  Repeat until the buffer is empty or no more can be applied.   │
 * └─────────────────────────────────────────────────────────────────┘
 *
 * This implements "causal broadcast" — a well-known distributed systems
 * primitive that ensures operations are applied in causal order.
 *
 * Note: within a single peer's sequence, operations are always in order
 * (timestamp 1, 2, 3, …). Gaps only arise from DIFFERENT peers whose
 * operations interleave in transit.
 */
public class DeliveryBuffer {

    private static final Logger log = Logger.getLogger(DeliveryBuffer.class.getName());

    /** Operations waiting for their causal dependencies to be satisfied */
    private final List<Operation> pending = new ArrayList<>();

    /**
     * Try to apply an operation to the RGA, buffering it if dependencies are unmet.
     *
     * @param op      The operation to deliver
     * @param rga     The target RGA document
     * @param clock   The local vector clock (updated on each successful delivery)
     * @return list of operations actually applied (in order), for logging
     */
    public List<Operation> deliver(Operation op, RGA rga, VectorClock clock) {
        pending.add(op);
        return drainBuffer(rga, clock);
    }

    /**
     * Try to deliver all buffered operations to the RGA.
     * Called after each successful delivery, since delivering one op
     * might unblock others.
     *
     * Termination: each pass either makes progress (applies at least one op)
     * or stops. The list strictly shrinks, so this always terminates.
     */
    public List<Operation> drainBuffer(RGA rga, VectorClock clock) {
        List<Operation> applied = new ArrayList<>();
        boolean progress = true;

        while (progress && !pending.isEmpty()) {
            progress = false;
            Iterator<Operation> it = pending.iterator();

            while (it.hasNext()) {
                Operation op = it.next();

                if (isDependencySatisfied(op, rga)) {
                    it.remove();
                    applyToRga(op, rga);
                    updateClock(op, clock);
                    applied.add(op);
                    progress = true;
                    log.fine("Delivered from buffer: " + op);
                } else {
                    log.fine("Still waiting: " + op + " (missing dependency)");
                }
            }
        }

        return applied;
    }

    /**
     * Check if all causal dependencies of an operation are satisfied.
     *
     * For INSERT: the left anchor (leftId) must exist in the RGA.
     * For DELETE: the character being deleted must exist in the RGA.
     *
     * These are the STRUCTURAL dependencies (the CRDT's own requirements).
     * We don't need to check the full vector clock here because the structural
     * check is more precise — if the left anchor exists, its creating operation
     * has already been applied (transitivity handles the rest).
     */
    private boolean isDependencySatisfied(Operation op, RGA rga) {
        return op.isDependencyMet(rga::hasNode);
    }

    private void applyToRga(Operation op, RGA rga) {
        rga.applyRemote(op);
    }

    private void updateClock(Operation op, VectorClock clock) {
        // Update our knowledge: we've now seen this operation from this peer
        clock.merge(op.clock());
    }

    /** How many operations are currently buffered (waiting for dependencies) */
    public int pendingCount() { return pending.size(); }

    /** Are there any stuck operations? Useful for debugging. */
    public boolean hasStuck() { return !pending.isEmpty(); }

    /** Get buffered ops for debugging */
    public List<Operation> getPending() { return Collections.unmodifiableList(pending); }
}
