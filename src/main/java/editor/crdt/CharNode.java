package editor.crdt;

/**
 * A single character node in the RGA (Replicated Growable Array).
 *
 * ┌─────────────────────────────────────────────────────────┐
 * │  Why not just use a plain List<Character>?              │
 * │                                                         │
 * │  In a distributed system, two peers might simultaneously│
 * │  insert at position 3. With a plain list, you get:      │
 * │    Peer A: [a, b, c, X, d]  (inserted X at pos 3)      │
 * │    Peer B: [a, b, c, Y, d]  (inserted Y at pos 3)      │
 * │  After merge: non-deterministic — which comes first?    │
 * │                                                         │
 * │  With RGA, inserts reference their LEFT NEIGHBOR by ID, │
 * │  not by index. Position is stable across replicas.      │
 * │  The merge algorithm always produces the same result.   │
 * └─────────────────────────────────────────────────────────┘
 *
 * Key fields:
 *
 * id       — Globally unique. Immutable. Created once, lives forever.
 *
 * value    — The character this node represents.
 *
 * leftId   — The ID of the node to the left of this one AT INSERTION TIME.
 *            This is what makes RGA a "logoot-style" CRDT — position is
 *            expressed as "after X" not "at index N".
 *
 * deleted  — Tombstone flag. RGA NEVER physically removes nodes because other
 *            nodes may reference this one as their leftId. Deleting the node
 *            would break the position chain. Instead, we set deleted=true and
 *            skip tombstoned nodes when rendering the visible text.
 *            (Log compaction / GC is a real-world concern but out of scope here.)
 *
 * next     — In-memory linked list pointer. Not serialized; rebuilt on load.
 */
public class CharNode {

    public final CharId id;
    public final char   value;
    public final CharId leftId;   // "insert after this node"
    public boolean      deleted;  // tombstone — never physically removed
    public CharNode     next;     // linked list, in-memory only

    public CharNode(CharId id, char value, CharId leftId) {
        this.id      = id;
        this.value   = value;
        this.leftId  = leftId;
        this.deleted = false;
        this.next    = null;
    }

    /** Sentinel head node — the ROOT anchor of every document. */
    public static CharNode rootSentinel() {
        return new CharNode(CharId.ROOT, '\0', null);
    }

    @Override
    public String toString() {
        return String.format("CharNode{id=%s, val='%s', left=%s, deleted=%b}",
                id, deleted ? "†" : value, leftId, deleted);
    }
}
