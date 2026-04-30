package editor.sync;

import editor.crdt.RGA;
import editor.crdt.VectorClock;
import editor.log.Operation;
import editor.session.DocumentEditor;
import org.junit.jupiter.api.*;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests simulating a multi-peer collaborative editing session.
 *
 * These tests use the full stack (DocumentEditor → RGA + OperationLog + SyncManager)
 * running actual TCP connections on localhost, with real network delays.
 *
 * They verify the end-to-end distributed systems guarantees:
 *  - Eventual consistency: all peers converge to the same document
 *  - Offline-first: edits work without network, sync on reconnect
 *  - Crash recovery: document is restored from the operation log
 *  - Causal delivery: operations apply in causal order
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class CollaborativeEditorTest {

    private static final Path TEST_LOG_DIR = Paths.get("target/test-logs");
    private static int basePort = 18000; // Use high ports to avoid conflicts

    @BeforeAll
    static void setupLogDir() throws IOException {
        Files.createDirectories(TEST_LOG_DIR);
    }

    @AfterEach
    void cleanupLogs() throws IOException {
        // Clean up test log files between tests
        if (Files.exists(TEST_LOG_DIR)) {
            Files.walk(TEST_LOG_DIR)
                    .sorted(Comparator.reverseOrder())
                    .map(Path::toFile)
                    .forEach(java.io.File::delete);
        }
        Files.createDirectories(TEST_LOG_DIR);
    }

    // ─────────────────────────────────────────────────────────────
    //  CRDT Unit Tests (no network)
    // ─────────────────────────────────────────────────────────────

    @Test @Order(1)
    @DisplayName("Two peers: concurrent edits converge via operation exchange")
    void testConcurrentEditsConverge() throws InterruptedException {
        // Simulate two peers operating on separate RGAs
        RGA rga1 = new RGA(); VectorClock c1 = new VectorClock();
        RGA rga2 = new RGA(); VectorClock c2 = new VectorClock();

        // Alice types "Hello"
        List<Operation> aliceOps = new ArrayList<>();
        for (char ch : "Hello".toCharArray()) {
            aliceOps.add(rga1.localInsert(rga1.length(), ch, "alice", c1));
        }

        // Bob types " World" CONCURRENTLY (before seeing Alice's ops)
        List<Operation> bobOps = new ArrayList<>();
        for (char ch : " World".toCharArray()) {
            bobOps.add(rga2.localInsert(rga2.length(), ch, "bob", c2));
        }

        // Exchange all operations
        DeliveryBuffer db1 = new DeliveryBuffer();
        DeliveryBuffer db2 = new DeliveryBuffer();

        for (Operation op : bobOps)   db1.deliver(op, rga1, c1);
        for (Operation op : aliceOps) db2.deliver(op, rga2, c2);

        // Both replicas must converge to the same text
        assertEquals(rga1.getText(), rga2.getText(),
                "After exchange, both replicas must have the same text");
        assertEquals(11, rga1.length(), "Combined: 'Hello' + ' World' = 11 chars");

        System.out.println("Convergence result: '" + rga1.getText() + "'");
    }

    @Test @Order(2)
    @DisplayName("Causal delivery buffer handles out-of-order operations")
    void testCausalDeliveryBuffer() {
        RGA rga = new RGA();
        VectorClock clock = new VectorClock();
        DeliveryBuffer buffer = new DeliveryBuffer();

        VectorClock remoteClock = new VectorClock();

        // Simulate: Alice sends op1 (insert 'H' after ROOT) then op2 (insert 'i' after 'H')
        // We receive op2 FIRST (before op1) — the buffer must hold it until op1 arrives

        // op1: INSERT 'H' after ROOT
        long ts1 = remoteClock.increment("alice");
        var charId1 = new editor.crdt.CharId("alice", ts1);
        var op1 = new Operation(Operation.Type.INSERT, charId1, editor.crdt.CharId.ROOT, 'H',
                "alice", ts1, new VectorClock(remoteClock));

        // op2: INSERT 'i' after 'H' (depends on op1 being applied first)
        long ts2 = remoteClock.increment("alice");
        var charId2 = new editor.crdt.CharId("alice", ts2);
        var op2 = new Operation(Operation.Type.INSERT, charId2, charId1, 'i',
                "alice", ts2, new VectorClock(remoteClock));

        // Receive op2 first — it should be buffered because charId1 doesn't exist yet
        List<Operation> applied = buffer.deliver(op2, rga, clock);
        assertEquals(0, applied.size(), "op2 should be buffered (dependency not met)");
        assertEquals(1, buffer.pendingCount(), "Buffer should hold 1 pending op");
        assertEquals("", rga.getText(), "Document should still be empty");

        // Now receive op1 — this satisfies op2's dependency
        applied = buffer.deliver(op1, rga, clock);
        assertEquals(2, applied.size(), "Both op1 and op2 should now be applied");
        assertEquals(0, buffer.pendingCount(), "Buffer should be empty");
        assertEquals("Hi", rga.getText(), "Document should be 'Hi'");
    }

    @Test @Order(3)
    @DisplayName("Crash recovery: document reconstructed from operation log")
    void testCrashRecovery() throws IOException, InterruptedException {
        // Phase 1: Alice edits and "crashes"
        Path aliceLog = TEST_LOG_DIR.resolve("alice-recovery.log");
        int alicePort = basePort++;

        {
            DocumentEditor alice = DocumentEditor.open("alice", aliceLog, alicePort);
            alice.insert(0, 'H');
            alice.insert(1, 'e');
            alice.insert(2, 'l');
            alice.insert(3, 'l');
            alice.insert(4, 'o');
            assertEquals("Hello", alice.getText());
            assertEquals(5, alice.logSize());
            alice.close(); // "crash" — log is persisted
        }

        Thread.sleep(200);

        // Phase 2: Alice restarts — should recover "Hello" from the log
        {
            DocumentEditor alice = DocumentEditor.open("alice", aliceLog, basePort++);
            assertEquals("Hello", alice.getText(),
                    "Document must be recovered from the operation log after restart");
            assertEquals(5, alice.logSize(),
                    "Log size must be preserved (no duplicate entries)");
            alice.close();
        }
    }

    @Test @Order(4)
    @DisplayName("Offline editing: changes made offline sync when reconnected")
    void testOfflineEditing() throws IOException, InterruptedException {
        Path aliceLog = TEST_LOG_DIR.resolve("alice-offline.log");
        Path bobLog   = TEST_LOG_DIR.resolve("bob-offline.log");
        int alicePort = basePort++;
        int bobPort   = basePort++;

        DocumentEditor alice = DocumentEditor.open("alice", aliceLog, alicePort);
        DocumentEditor bob   = DocumentEditor.open("bob",   bobLog,   bobPort);

        // Connect them
        alice.connectPeer("bob",   "localhost", bobPort);
        bob.connectPeer("alice",   "localhost", alicePort);
        Thread.sleep(800); // Allow connection and handshake

        // Alice types "Hello" while connected
        alice.append("Hello");
        Thread.sleep(400); // Allow replication

        // Both should have "Hello"
        assertEquals("Hello", alice.getText());
        assertEquals("Hello", bob.getText(), "Bob should replicate Alice's text");

        // Bob goes "offline" (we simulate by having him edit without connection to Alice)
        // In reality offline = network partition; here we test the CRDT math directly
        // Bob adds " World" to his local copy
        bob.append(" World");
        Thread.sleep(100);

        // Bob is at "Hello World" locally
        assertEquals("Hello World", bob.getText());

        // Close both sessions
        alice.close();
        bob.close();

        // Simulate reconnect: both load from their logs and sync
        // (In the full system, reconnect triggers anti-entropy automatically)
        RGA mergedRga = new RGA();
        VectorClock mergedClock = new VectorClock();

        // Replay both logs into a merged view
        var allOps = new ArrayList<Operation>();
        allOps.addAll(new editor.log.OperationLog(aliceLog).all());
        allOps.addAll(new editor.log.OperationLog(bobLog).all());

        DocumentEditor.replayLog(allOps, mergedRga, mergedClock);

        // The merged document must contain both "Hello" and " World"
        String merged = mergedRga.getText();
        assertTrue(merged.contains("Hello"), "Merged document must contain Alice's text");
        assertTrue(merged.contains("World"), "Merged document must contain Bob's text");
        System.out.println("Merged document: '" + merged + "'");
    }

    @Test @Order(5)
    @DisplayName("Full network sync: three peers converge after partition healing")
    void testThreeWayConvergence() throws IOException, InterruptedException {
        Path aliceLog = TEST_LOG_DIR.resolve("alice-3way.log");
        Path bobLog   = TEST_LOG_DIR.resolve("bob-3way.log");
        Path carolLog = TEST_LOG_DIR.resolve("carol-3way.log");
        int alicePort = basePort++;
        int bobPort   = basePort++;
        int carolPort = basePort++;

        DocumentEditor alice = DocumentEditor.open("alice", aliceLog, alicePort);
        DocumentEditor bob   = DocumentEditor.open("bob",   bobLog,   bobPort);
        DocumentEditor carol = DocumentEditor.open("carol", carolLog, carolPort);

        // Connect in a mesh
        alice.connectPeer("bob",   "localhost", bobPort);
        alice.connectPeer("carol", "localhost", carolPort);
        bob.connectPeer("alice",   "localhost", alicePort);
        bob.connectPeer("carol",   "localhost", carolPort);
        carol.connectPeer("alice", "localhost", alicePort);
        carol.connectPeer("bob",   "localhost", bobPort);

        Thread.sleep(1000); // Allow full mesh connections

        // All three type concurrently
        alice.append("Alice-");
        bob.append("Bob-");
        carol.append("Carol-");

        Thread.sleep(1000); // Allow full replication

        // All three must converge to the same document
        String aliceText = alice.getText();
        String bobText   = bob.getText();
        String carolText = carol.getText();

        System.out.println("Alice sees: '" + aliceText + "'");
        System.out.println("Bob sees:   '" + bobText   + "'");
        System.out.println("Carol sees: '" + carolText + "'");

        assertEquals(aliceText, bobText,   "Alice and Bob must converge");
        assertEquals(bobText,   carolText, "Bob and Carol must converge");

        // All text from all three must be present — check individual chars
        // (CRDT interleaves concurrent chars so "Alice-" may not appear intact)
        assertTrue(aliceText.contains("A"), "Must contain chars from Alice");
        assertTrue(aliceText.contains("B"), "Must contain chars from Bob");
        assertTrue(aliceText.contains("C"), "Must contain chars from Carol");
        assertEquals(16, aliceText.length(), "Must have all 16 chars total");

        alice.close();
        bob.close();
        carol.close();
    }

    @Test @Order(6)
    @DisplayName("Operation log deduplication: replay is idempotent")
    void testLogDeduplication() throws IOException {
        Path logPath = TEST_LOG_DIR.resolve("dedup.log");
        editor.log.OperationLog log = new editor.log.OperationLog(logPath);

        RGA rga = new RGA();
        VectorClock clock = new VectorClock();

        Operation op = rga.localInsert(0, 'X', "alice", clock);

        // Append the same op multiple times
        log.append(op);
        log.append(op);
        log.append(op);

        assertEquals(1, log.size(), "Duplicate operations must be deduplicated in the log");
    }

    @Test @Order(7)
    @DisplayName("Vector clock summary correctly identifies missing operations")
    void testGetMissingOperations() throws IOException {
        Path logPath = TEST_LOG_DIR.resolve("missing.log");
        editor.log.OperationLog opLog = new editor.log.OperationLog(logPath);

        RGA rga = new RGA();
        VectorClock clock = new VectorClock();

        // Alice generates 5 ops
        for (char ch : "Hello".toCharArray()) {
            Operation op = rga.localInsert(rga.length(), ch, "alice", clock);
            opLog.append(op);
        }

        // Remote peer has seen alice:3 → they're missing alice:4 and alice:5
        VectorClock remoteClock = new VectorClock();
        remoteClock.increment("alice");
        remoteClock.increment("alice");
        remoteClock.increment("alice"); // remote has seen 3 ops from alice

        List<Operation> missing = opLog.getMissingFor(remoteClock);
        assertEquals(2, missing.size(), "Remote is missing 2 operations (ts=4 and ts=5)");
        assertTrue(missing.stream().allMatch(op -> op.timestamp() > 3),
                "All missing ops must have timestamp > 3");
    }
}
