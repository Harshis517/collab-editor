package editor.session;

import editor.crdt.RGA;
import editor.crdt.VectorClock;
import editor.log.Operation;
import editor.log.OperationLog;
import editor.sync.SyncManager;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;
import java.util.logging.Logger;

/**
 * DocumentEditor — the single entry point for all editing operations.
 *
 * This is the "coordinator" that wires all the subsystems together:
 *   RGA         ← the in-memory CRDT document
 *   OperationLog← persistent append-only log on disk
 *   VectorClock ← causality tracking
 *   SyncManager ← peer discovery, connections, anti-entropy
 *
 * Editing model:
 *   Every keystroke calls insert() or delete(). These methods:
 *     1. Update the local RGA (instant, no network required)
 *     2. Append the operation to the local log (persisted)
 *     3. Broadcast to connected peers (may be delayed if offline)
 *
 * This is the "local-first" guarantee: reads and writes are ALWAYS
 * instant, regardless of network state. Sync happens asynchronously.
 *
 * Crash recovery:
 *   On startup, the OperationLog is replayed through the RGA.
 *   The document is fully reconstructed from the log alone.
 *   No separate "document file" is needed.
 */
public class DocumentEditor {

    private static final Logger log = Logger.getLogger(DocumentEditor.class.getName());

    private final String        peerId;
    private final RGA           rga;
    private final VectorClock   clock;
    private final OperationLog  opLog;
    private final SyncManager   syncManager;

    /** Called whenever the document changes (from local edit or remote sync) */
    private Consumer<String> onDocumentChange;

    private DocumentEditor(String peerId, RGA rga, VectorClock clock,
                           OperationLog opLog, SyncManager syncManager) {
        this.peerId      = peerId;
        this.rga         = rga;
        this.clock       = clock;
        this.opLog       = opLog;
        this.syncManager = syncManager;
    }

    // ─────────────────────────────────────────────────────────────
    //  Factory — load or create a document session
    // ─────────────────────────────────────────────────────────────

    /**
     * Open a document session for a peer.
     *
     * If a log file exists at logPath, the document is reconstructed by
     * replaying all logged operations. Otherwise, a fresh empty document
     * is created.
     *
     * @param peerId     this peer's unique identifier
     * @param logPath    path to the persistent operation log
     * @param listenPort TCP port to listen for incoming peer connections
     */
    public static DocumentEditor open(String peerId, Path logPath, int listenPort) throws IOException {
        RGA         rga   = new RGA();
        VectorClock clock = new VectorClock();

        // Load and replay the operation log (crash recovery)
        OperationLog opLog = new OperationLog(logPath);
        List<Operation> history = opLog.all();
        if (!history.isEmpty()) {
            log.info("Replaying " + history.size() + " operations from log...");
            replayLog(history, rga, clock);
            log.info("Document reconstructed: " + rga.length() + " chars");
        }

        // Build the sync manager
        SyncManager sync = new SyncManager(peerId, listenPort, rga, opLog, clock);
        sync.start();

        DocumentEditor editor = new DocumentEditor(peerId, rga, clock, opLog, sync);
        sync.setOnDocumentChange(text -> {
            if (editor.onDocumentChange != null) editor.onDocumentChange.accept(text);
        });

        return editor;
    }

    /**
     * Replay a list of operations into an RGA to reconstruct document state.
     * Used both on startup (crash recovery) and during tests.
     */
    public static void replayLog(List<Operation> ops, RGA rga, VectorClock clock) {
        // Sort by (peerId, timestamp) to apply in a consistent order
        var sorted = ops.stream()
                .sorted((a, b) -> {
                    int cmp = Long.compare(a.timestamp(), b.timestamp());
                    return cmp != 0 ? cmp : a.peerId().compareTo(b.peerId());
                })
                .toList();

        editor.sync.DeliveryBuffer buf = new editor.sync.DeliveryBuffer();
        for (Operation op : sorted) {
            buf.deliver(op, rga, clock);
        }

        // If any are still pending, try draining one more time
        buf.drainBuffer(rga, clock);
    }

    // ─────────────────────────────────────────────────────────────
    //  Local Editing API
    // ─────────────────────────────────────────────────────────────

    /**
     * Insert a character at the given visible position.
     *
     * @param index 0 = before all text, 1 = after first character, etc.
     * @param ch    the character to insert
     */
    public synchronized void insert(int index, char ch) {
        Operation op = rga.localInsert(index, ch, peerId, clock);
        opLog.append(op);
        syncManager.broadcast(op);
        notifyChange();
        log.fine("Inserted '" + ch + "' at index " + index + " — doc length: " + rga.length());
    }

    /**
     * Delete the character at the given visible position.
     *
     * @param index 0 = first character
     */
    public synchronized void delete(int index) {
        if (index < 0 || index >= rga.length()) return;
        Operation op = rga.localDelete(index, peerId, clock);
        opLog.append(op);
        syncManager.broadcast(op);
        notifyChange();
        log.fine("Deleted at index " + index + " — doc length: " + rga.length());
    }

    /**
     * Replace the entire document content (for testing and bulk operations).
     * Deletes all current content and inserts the new string character by character.
     */
    public synchronized void setContent(String text) {
        // Clear existing
        while (rga.length() > 0) delete(0);
        // Insert new
        for (int i = 0; i < text.length(); i++) insert(i, text.charAt(i));
    }

    /**
     * Append text to the end of the document.
     */
    public synchronized void append(String text) {
        int base = rga.length();
        for (int i = 0; i < text.length(); i++) insert(base + i, text.charAt(i));
    }

    // ─────────────────────────────────────────────────────────────
    //  Peer Management
    // ─────────────────────────────────────────────────────────────

    /**
     * Connect to a remote peer. The SyncManager will maintain the connection
     * and automatically re-sync on reconnect.
     */
    public void connectPeer(String remotePeerId, String host, int port) {
        syncManager.addPeer(remotePeerId, host, port);
    }

    // ─────────────────────────────────────────────────────────────
    //  Queries
    // ─────────────────────────────────────────────────────────────

    /** Current document content */
    public String getText()          { return rga.getText(); }

    /** Document length (visible characters) */
    public int    length()           { return rga.length(); }

    /** This peer's ID */
    public String getPeerId()        { return peerId; }

    /** Current vector clock state */
    public VectorClock getClock()    { return new VectorClock(clock); }

    /** Number of operations in the log */
    public int    logSize()          { return opLog.size(); }

    /** Is this peer currently offline? */
    public boolean isOffline()       { return syncManager.isOffline(); }

    /** Connected peer IDs */
    public java.util.Set<String> connectedPeers() { return syncManager.connectedPeerIds(); }

    /** Number of buffered (causal delivery pending) operations */
    public int pendingOps()          { return syncManager.getDeliveryBuffer().pendingCount(); }

    // ─────────────────────────────────────────────────────────────
    //  Callbacks
    // ─────────────────────────────────────────────────────────────

    public void setOnDocumentChange(Consumer<String> callback) {
        this.onDocumentChange = callback;
    }

    private void notifyChange() {
        if (onDocumentChange != null) onDocumentChange.accept(rga.getText());
    }

    // ─────────────────────────────────────────────────────────────
    //  Lifecycle
    // ─────────────────────────────────────────────────────────────

    public void close() {
        syncManager.stop();
        log.info("Editor session closed for peer: " + peerId);
    }

    @Override
    public String toString() {
        return String.format("DocumentEditor{peer=%s, chars=%d, logOps=%d, peers=%d, offline=%b}",
                peerId, rga.length(), opLog.size(), syncManager.connectedPeerCount(), isOffline());
    }
}
