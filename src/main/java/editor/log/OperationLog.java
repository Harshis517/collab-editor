package editor.log;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import editor.crdt.CharId;
import editor.crdt.VectorClock;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Logger;

/**
 * The append-only operation log — persistent storage for all edit operations.
 *
 * ┌─────────────────────────────────────────────────────────────────┐
 * │  APPEND-ONLY DESIGN                                             │
 * │                                                                 │
 * │  The log is never modified after an entry is written.           │
 * │  New operations are always appended to the end.                 │
 * │  This gives us:                                                 │
 * │    1. Crash safety — a partial write at the tail is the only    │
 * │       possible corruption; everything before it is intact.      │
 * │    2. Efficient sync — each peer just needs to know "how many   │
 * │       operations from peer X have you seen?" and send the rest. │
 * │    3. Natural audit trail — the full edit history is preserved. │
 * └─────────────────────────────────────────────────────────────────┘
 *
 * Storage format: newline-delimited JSON (one operation per line).
 * Simple, human-readable, grep-able, appendable without parsing the whole file.
 *
 * Example:
 *   {"type":"INSERT","charId":{"peerId":"alice","timestamp":1},"leftId":{"peerId":"","timestamp":0},"char":"H","peerId":"alice","ts":1,"clock":{"alice":1}}
 *   {"type":"INSERT","charId":{"peerId":"alice","timestamp":2},"leftId":{"peerId":"alice","timestamp":1},"char":"i","peerId":"alice","ts":2,"clock":{"alice":2}}
 *   {"type":"DELETE","charId":{"peerId":"alice","timestamp":1},"leftId":{"peerId":"","timestamp":0},"char":"H","peerId":"alice","ts":3,"clock":{"alice":3}}
 */
public class OperationLog {

    private static final Logger log = Logger.getLogger(OperationLog.class.getName());

    private final Path              logFile;
    private final ObjectMapper      json;
    private final List<Operation>   entries;   // In-memory, in order
    private final Set<String>       seen;      // OperationIds for dedup

    public OperationLog(Path logFile) throws IOException {
        this.logFile = logFile;
        this.json    = new ObjectMapper();
        this.entries = new CopyOnWriteArrayList<>();
        this.seen    = new HashSet<>();

        // Create file if it doesn't exist
        Files.createDirectories(logFile.getParent());
        if (!Files.exists(logFile)) Files.createFile(logFile);

        // Replay existing log on startup
        loadFromDisk();
    }

    // ─────────────────────────────────────────────────────────────
    //  Write
    // ─────────────────────────────────────────────────────────────

    /**
     * Append an operation to the log.
     * Idempotent: duplicate operations (same peerId+timestamp) are ignored.
     *
     * Thread-safe: uses synchronized to prevent concurrent appends from
     * interleaving their writes in the file.
     */
    public synchronized void append(Operation op) {
        String opId = op.operationId();
        if (seen.contains(opId)) return; // Already logged

        entries.add(op);
        seen.add(opId);
        writeToDisk(op);
    }

    /**
     * Append multiple operations (e.g. received during a sync).
     */
    public void appendAll(List<Operation> ops) {
        ops.forEach(this::append);
    }

    // ─────────────────────────────────────────────────────────────
    //  Read / Query
    // ─────────────────────────────────────────────────────────────

    /**
     * Get all operations this peer has for a given originating peer,
     * with timestamp > afterTimestamp.
     *
     * This is the core of the anti-entropy sync protocol:
     * "Give me everything from peer X that you have after timestamp T."
     */
    public List<Operation> getOperationsAfter(String originPeerId, long afterTimestamp) {
        return entries.stream()
                .filter(op -> op.peerId().equals(originPeerId) && op.timestamp() > afterTimestamp)
                .sorted(Comparator.comparingLong(Operation::timestamp))
                .toList();
    }

    /**
     * Get ALL operations this peer doesn't have, based on a remote peer's vector clock.
     *
     * The remote peer sends us its vector clock: {alice: 5, bob: 3}.
     * We find every operation where op.timestamp > remoteClock[op.peerId].
     * Those are operations the remote is missing.
     */
    public List<Operation> getMissingFor(VectorClock remoteClock) {
        return entries.stream()
                .filter(op -> op.timestamp() > remoteClock.get(op.peerId()))
                .sorted(Comparator.comparingLong(Operation::timestamp))
                .toList();
    }

    /** All operations, in log order */
    public List<Operation> all() {
        return Collections.unmodifiableList(entries);
    }

    /** Total number of logged operations */
    public int size() { return entries.size(); }

    /** Has this specific operation been logged? */
    public boolean contains(String operationId) { return seen.contains(operationId); }

    /**
     * Build a vector clock summarizing all operations in this log.
     * clock[peerId] = max timestamp seen from that peer.
     *
     * This is what we send to peers during sync handshake so they know
     * exactly which operations we already have.
     */
    public VectorClock buildClock() {
        Map<String, Long> clockMap = new HashMap<>();
        for (Operation op : entries) {
            clockMap.merge(op.peerId(), op.timestamp(), Math::max);
        }
        return new VectorClock(clockMap);
    }

    // ─────────────────────────────────────────────────────────────
    //  Persistence
    // ─────────────────────────────────────────────────────────────

    private void writeToDisk(Operation op) {
        try (var writer = Files.newBufferedWriter(logFile,
                java.nio.file.StandardOpenOption.APPEND)) {
            writer.write(serialize(op));
            writer.newLine();
            writer.flush();
        } catch (IOException e) {
            log.severe("Failed to persist operation: " + e.getMessage());
        }
    }

    private void loadFromDisk() throws IOException {
        try (var reader = Files.newBufferedReader(logFile)) {
            String line;
            int loaded = 0;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty()) continue;
                try {
                    Operation op = deserialize(line);
                    if (!seen.contains(op.operationId())) {
                        entries.add(op);
                        seen.add(op.operationId());
                        loaded++;
                    }
                } catch (Exception e) {
                    log.warning("Skipping corrupt log entry: " + e.getMessage());
                }
            }
            if (loaded > 0) log.info("Replayed " + loaded + " operations from disk");
        }
    }

    // ─────────────────────────────────────────────────────────────
    //  JSON Serialization (hand-rolled for zero extra dependencies)
    // ─────────────────────────────────────────────────────────────

    private String serialize(Operation op) throws IOException {
        ObjectNode root = json.createObjectNode();
        root.put("type", op.type().name());

        ObjectNode charIdNode = json.createObjectNode();
        charIdNode.put("peerId", op.charId().peerId());
        charIdNode.put("ts", op.charId().timestamp());
        root.set("charId", charIdNode);

        ObjectNode leftIdNode = json.createObjectNode();
        leftIdNode.put("peerId", op.leftId().peerId());
        leftIdNode.put("ts", op.leftId().timestamp());
        root.set("leftId", leftIdNode);

        root.put("char", String.valueOf(op.character()));
        root.put("peerId", op.peerId());
        root.put("timestamp", op.timestamp());

        ObjectNode clockNode = json.createObjectNode();
        op.clock().asMap().forEach((k, v) -> clockNode.put(k, v));
        root.set("clock", clockNode);

        return json.writeValueAsString(root);
    }

    private Operation deserialize(String line) throws IOException {
        var root = json.readTree(line);

        Operation.Type type = Operation.Type.valueOf(root.get("type").asText());

        var charIdNode = root.get("charId");
        CharId charId = new CharId(charIdNode.get("peerId").asText(), charIdNode.get("ts").asLong());

        var leftIdNode = root.get("leftId");
        CharId leftId = new CharId(leftIdNode.get("peerId").asText(), leftIdNode.get("ts").asLong());

        char character = root.get("char").asText().charAt(0);
        String peerId  = root.get("peerId").asText();
        long timestamp = root.get("timestamp").asLong();

        Map<String, Long> clockMap = new HashMap<>();
        root.get("clock").fields().forEachRemaining(e -> clockMap.put(e.getKey(), e.getValue().asLong()));
        VectorClock clock = new VectorClock(clockMap);

        return new Operation(type, charId, leftId, character, peerId, timestamp, clock);
    }

    @Override
    public String toString() {
        return String.format("OperationLog{file=%s, entries=%d}", logFile.getFileName(), entries.size());
    }
}
