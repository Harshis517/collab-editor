package editor.crdt;

import editor.log.Operation;
import java.util.*;

public class RGA {

    private final CharNode head;
    private final Map<CharId, CharNode> nodeIndex;

    public RGA() {
        this.head      = CharNode.rootSentinel();
        this.nodeIndex = new HashMap<>();
        nodeIndex.put(CharId.ROOT, head);
    }

    public Operation localInsert(int visibleIndex, char ch, String peerId, VectorClock clock) {
        CharId leftId = findLeftIdForIndex(visibleIndex);
        long   ts     = clock.increment(peerId);
        CharId charId = new CharId(peerId, ts);
        CharNode node = new CharNode(charId, ch, leftId);
        insertNode(node);
        return new Operation(Operation.Type.INSERT, charId, leftId, ch, peerId, ts, new VectorClock(clock));
    }

    public Operation localDelete(int visibleIndex, String peerId, VectorClock clock) {
        CharNode target = findVisibleNodeAt(visibleIndex);
        if (target == null) throw new IndexOutOfBoundsException("No visible char at index " + visibleIndex);
        target.deleted = true;
        long ts = clock.increment(peerId);
        return new Operation(Operation.Type.DELETE, target.id, target.leftId, target.value,
                peerId, ts, new VectorClock(clock));
    }

    public void applyRemote(Operation op) {
        switch (op.type()) {
            case INSERT -> {
                if (nodeIndex.containsKey(op.charId())) return;
                CharNode node = new CharNode(op.charId(), op.character(), op.leftId());
                insertNode(node);
            }
            case DELETE -> {
                CharNode node = nodeIndex.get(op.charId());
                if (node != null) node.deleted = true;
            }
        }
    }

    /**
     * RGA insertion with correct concurrent sibling ordering.
     *
     * Key insight: when scanning right from the left anchor, we must skip
     * any node whose CharId is GREATER than ours (it wins, goes before us).
     * But we must NOT stop just because a node has a different leftId —
     * it might be a descendant of a sibling that beats us, so it also
     * goes before us in the sequence.
     *
     * The correct algorithm (from the original RGA paper):
     *   Collect all "candidates" — nodes in the rightward scan that were
     *   inserted at the same logical position (leftId == our leftId) OR
     *   are descendants of such nodes. Sort them by CharId descending.
     *   Insert our node after all of them that beat us.
     */
    private void insertNode(CharNode newNode) {
        CharNode left = nodeIndex.get(newNode.leftId);
        if (left == null) {
            throw new IllegalStateException("Left anchor not found: " + newNode.leftId);
        }

        // Walk right from left anchor.
        // Skip nodes that should come before newNode:
        //   - direct siblings with higher CharId (concurrent, they win)
        //   - any node whose "root sibling" (direct child of our leftId) has higher CharId
        CharNode cur = left.next;
        while (cur != null) {
            CharId rootSiblingId = rootSiblingOf(cur, newNode.leftId);
            if (rootSiblingId == null) break; // cur is past our insertion zone entirely
            if (rootSiblingId.compareTo(newNode.id) > 0) {
                // This node (and its subtree) come before us
                left = cur;
                cur  = cur.next;
            } else {
                break;
            }
        }

        newNode.next = left.next;
        left.next    = newNode;
        nodeIndex.put(newNode.id, newNode);
    }

    /**
     * Find the CharId of the direct child of `anchorId` that is an
     * ancestor-or-self of `node`.
     *
     * Returns null if `node` is not a descendant of `anchorId` at all,
     * meaning we've scanned past the insertion zone.
     */
    private CharId rootSiblingOf(CharNode node, CharId anchorId) {
        // Walk up the leftId chain from node until we find anchorId as parent
        CharId cur  = node.id;
        CharId prev = node.id;
        int limit   = 1024;
        while (limit-- > 0) {
            CharNode n = nodeIndex.get(cur);
            if (n == null) return null;
            if (n.leftId == null) return null;
            if (n.leftId.equals(anchorId)) return cur; // cur is direct child of anchor
            prev = cur;
            cur  = n.leftId;
        }
        return null;
    }

    private CharId findLeftIdForIndex(int visibleIndex) {
        CharNode current = head;
        int seen = 0;
        while (current.next != null && seen < visibleIndex) {
            current = current.next;
            if (!current.deleted) seen++;
        }
        return current.id;
    }

    private CharNode findVisibleNodeAt(int visibleIndex) {
        CharNode current = head.next;
        int seen = 0;
        while (current != null) {
            if (!current.deleted) {
                if (seen == visibleIndex) return current;
                seen++;
            }
            current = current.next;
        }
        return null;
    }

    public String getText() {
        StringBuilder sb = new StringBuilder();
        CharNode current = head.next;
        while (current != null) {
            if (!current.deleted) sb.append(current.value);
            current = current.next;
        }
        return sb.toString();
    }

    public int length() {
        int count = 0;
        CharNode current = head.next;
        while (current != null) {
            if (!current.deleted) count++;
            current = current.next;
        }
        return count;
    }

    public int totalNodes() { return nodeIndex.size() - 1; }
    public boolean hasNode(CharId id) { return nodeIndex.containsKey(id); }
    public Set<CharId> allIds() { return Collections.unmodifiableSet(nodeIndex.keySet()); }

    @Override
    public String toString() {
        return String.format("RGA{visible=%d, total=%d, text='%s'}",
                length(), totalNodes(),
                getText().length() > 40 ? getText().substring(0, 40) + "…" : getText());
    }
}
