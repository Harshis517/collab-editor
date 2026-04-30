package editor.sync;

import editor.crdt.RGA;
import editor.crdt.VectorClock;
import editor.log.Operation;
import editor.log.OperationLog;

import java.io.IOException;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.util.logging.Logger;

/**
 * The synchronization engine — manages all peer connections and drives
 * the anti-entropy protocol.
 *
 * ┌─────────────────────────────────────────────────────────────────┐
 * │  ANTI-ENTROPY SYNC PROTOCOL                                     │
 * │                                                                 │
 * │  "Anti-entropy" = a background process that continuously       │
 * │  repairs divergence between replicas.                           │
 * │                                                                 │
 * │  Algorithm (runs on every new connection):                      │
 * │    1. Send HELLO with our vector clock to the peer.             │
 * │    2. Receive HELLO with their vector clock.                    │
 * │    3. Compute delta: ops we have that they don't.               │
 * │    4. Send those ops as OPERATIONS message.                     │
 * │    5. Receive their OPERATIONS message, apply via DeliveryBuffer│
 * │    6. Exchange ACKs.                                            │
 * │                                                                 │
 * │  After the initial sync, operations are streamed in real-time:  │
 * │  every local edit is immediately broadcast to all connected peers│
 * └─────────────────────────────────────────────────────────────────┘
 *
 * Network topology: Fully connected mesh.
 * Each peer connects to all others it knows about. With N peers, there
 * are N*(N-1)/2 bidirectional connections. This is fine for small clusters
 * (3-10 peers). For larger systems, you'd use gossip/epidemic broadcast.
 *
 * Offline operation:
 * When a peer is offline, edits are only stored locally (the operation log).
 * On reconnect, the anti-entropy handshake syncs everything automatically.
 */
public class SyncManager {

    private static final Logger log = Logger.getLogger(SyncManager.class.getName());
    private static final int HEARTBEAT_INTERVAL_MS = 5000;

    private final String         localPeerId;
    private final int            listenPort;
    private final RGA            rga;
    private final OperationLog   opLog;
    private final VectorClock    clock;
    private final DeliveryBuffer deliveryBuffer;

    /** Active connections to remote peers */
    private final Map<String, PeerConnection> connections = new ConcurrentHashMap<>();

    /** Addresses to try reconnecting to when peers go offline */
    private final Map<String, InetSocketAddress> knownPeerAddresses = new ConcurrentHashMap<>();

    private ServerSocket serverSocket;
    private volatile boolean running = false;

    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(2);
    private final ExecutorService          ioPool    = Executors.newCachedThreadPool();

    /** Callback: invoked on the session whenever the document changes */
    private Consumer<String> onDocumentChange;

    public SyncManager(String localPeerId, int listenPort, RGA rga,
                       OperationLog opLog, VectorClock clock) {
        this.localPeerId    = localPeerId;
        this.listenPort     = listenPort;
        this.rga            = rga;
        this.opLog          = opLog;
        this.clock          = clock;
        this.deliveryBuffer = new DeliveryBuffer();
    }

    public void setOnDocumentChange(Consumer<String> cb) { this.onDocumentChange = cb; }

    // ─────────────────────────────────────────────────────────────
    //  Lifecycle
    // ─────────────────────────────────────────────────────────────

    /**
     * Start listening for incoming connections and schedule heartbeats.
     */
    public void start() throws IOException {
        running = true;
        serverSocket = new ServerSocket(listenPort);
        log.info("Listening for peers on port " + listenPort);

        // Accept loop
        ioPool.submit(this::acceptLoop);

        // Periodic reconnect attempts to known peers
        scheduler.scheduleAtFixedRate(this::reconnectOfflinePeers,
                2000, 3000, TimeUnit.MILLISECONDS);

        // Heartbeat to detect dead connections
        scheduler.scheduleAtFixedRate(this::sendHeartbeats,
                HEARTBEAT_INTERVAL_MS, HEARTBEAT_INTERVAL_MS, TimeUnit.MILLISECONDS);
    }

    public void stop() {
        running = false;
        scheduler.shutdownNow();
        ioPool.shutdownNow();
        connections.values().forEach(PeerConnection::close);
        try { if (serverSocket != null) serverSocket.close(); } catch (IOException ignored) {}
    }

    // ─────────────────────────────────────────────────────────────
    //  Connection Management
    // ─────────────────────────────────────────────────────────────

    /**
     * Register a peer address to connect to. The SyncManager will
     * attempt to connect and stay connected (reconnecting on failure).
     */
    public void addPeer(String peerId, String host, int port) {
        knownPeerAddresses.put(peerId, new InetSocketAddress(host, port));
        log.info("Registered peer: " + peerId + " @ " + host + ":" + port);
        connectToPeer(peerId, new InetSocketAddress(host, port));
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket socket = serverSocket.accept();
                ioPool.submit(() -> handleNewInboundConnection(socket));
            } catch (IOException e) {
                if (running) log.warning("Accept error: " + e.getMessage());
            }
        }
    }

    private void handleNewInboundConnection(Socket socket) {
        try {
            // Temporarily we don't know their peerId until HELLO arrives.
            // We'll create the PeerConnection with a placeholder and update on HELLO.
            var tempId = "unknown@" + socket.getRemoteSocketAddress();
            var conn = new PeerConnection(socket, tempId,
                    msg -> handleMessage(msg, new String[]{tempId}),
                    () -> onPeerDisconnect(tempId));

            // Send our HELLO immediately so they know who we are
            conn.send(new SyncMessage.Hello(localPeerId, opLog.buildClock()));

            // Store temporarily; will be updated when their HELLO arrives
            connections.put(tempId, conn);
        } catch (IOException e) {
            log.warning("Failed to handle inbound connection: " + e.getMessage());
        }
    }

    private void connectToPeer(String peerId, InetSocketAddress addr) {
        if (connections.containsKey(peerId) && connections.get(peerId).isAlive()) return;

        ioPool.submit(() -> {
            try {
                log.info("Connecting to " + peerId + " @ " + addr);
                Socket socket = new Socket();
                socket.connect(addr, 3000); // 3s timeout

                var conn = new PeerConnection(socket, peerId,
                        msg -> handleMessage(msg, new String[]{peerId}),
                        () -> onPeerDisconnect(peerId));

                connections.put(peerId, conn);

                // Send HELLO to initiate sync
                conn.send(new SyncMessage.Hello(localPeerId, opLog.buildClock()));
                log.info("Connected to " + peerId);
            } catch (IOException e) {
                log.fine("Cannot reach " + peerId + " yet: " + e.getMessage());
            }
        });
    }

    private void onPeerDisconnect(String peerId) {
        connections.remove(peerId);
        log.info("Peer offline: " + peerId);
    }

    private void reconnectOfflinePeers() {
        for (var entry : knownPeerAddresses.entrySet()) {
            String peerId = entry.getKey();
            if (!connections.containsKey(peerId) || !connections.get(peerId).isAlive()) {
                connectToPeer(peerId, entry.getValue());
            }
        }
    }

    private void sendHeartbeats() {
        var ping = new SyncMessage.Ping(localPeerId);
        connections.values().forEach(c -> c.send(ping));
    }

    // ─────────────────────────────────────────────────────────────
    //  Message Handling (the sync protocol state machine)
    // ─────────────────────────────────────────────────────────────

    /**
     * Dispatch incoming messages. This is called on the reader thread
     * of each PeerConnection — be careful with shared state.
     *
     * peerId array trick: using String[] so the lambda can update the
     * reference when we learn the real peerId from HELLO.
     */
    private synchronized void handleMessage(SyncMessage msg, String[] peerIdRef) {
        switch (msg) {
            case SyncMessage.Hello hello -> handleHello(hello, peerIdRef);
            case SyncMessage.Operations ops -> handleOperations(ops);
            case SyncMessage.Ack ack -> log.fine("ACK from " + ack.peerId() + ": applied=" + ack.appliedCount());
            case SyncMessage.Ping ping -> {
                PeerConnection conn = connections.get(ping.peerId());
                if (conn != null) conn.send(new SyncMessage.Pong(localPeerId));
            }
            case SyncMessage.Pong ignored -> {}
        }
    }

    /**
     * Handle HELLO — the sync handshake.
     *
     * On receiving HELLO from a peer:
     *  1. Update our connection map with the real peerId.
     *  2. Compute what ops they need (they sent us their clock).
     *  3. Send those ops.
     *  4. Request what we need (send our own clock so they can compute our delta).
     *     (Actually they already did this in their HELLO — we just need to apply theirs.)
     */
    private void handleHello(SyncMessage.Hello hello, String[] peerIdRef) {
        String remotePeerId = hello.peerId();
        log.info("HELLO from " + remotePeerId + " clock=" + hello.clock());

        // Re-key the connection under the real peerId
        PeerConnection conn = connections.remove(peerIdRef[0]);
        peerIdRef[0] = remotePeerId;
        if (conn != null) connections.put(remotePeerId, conn);

        // Compute what they're missing and send it
        List<Operation> missing = opLog.getMissingFor(hello.clock());
        if (!missing.isEmpty()) {
            log.info("Sending " + missing.size() + " missing ops to " + remotePeerId);
            if (conn != null) conn.send(new SyncMessage.Operations(localPeerId, missing));
        } else {
            log.info("Nothing to send to " + remotePeerId + " — already up to date");
        }
    }

    /**
     * Handle OPERATIONS — apply remote ops to our RGA via the DeliveryBuffer.
     */
    private void handleOperations(SyncMessage.Operations ops) {
        log.info("Received " + ops.operations().size() + " ops from " + ops.fromPeerId());

        List<Operation> applied = new ArrayList<>();
        for (Operation op : ops.operations()) {
            // Persist first (even if we can't apply yet — we might need to replay)
            opLog.append(op);
            // Try to apply (may be buffered if causal deps unmet)
            applied.addAll(deliveryBuffer.deliver(op, rga, clock));
        }

        // Notify session that document changed
        if (!applied.isEmpty() && onDocumentChange != null) {
            onDocumentChange.accept(rga.getText());
        }

        // Send ACK
        String from = ops.fromPeerId();
        PeerConnection conn = connections.get(from);
        if (conn != null) conn.send(new SyncMessage.Ack(localPeerId, applied.size()));

        log.info("Applied " + applied.size() + "/" + ops.operations().size() + " ops. " +
                "Buffer: " + deliveryBuffer.pendingCount() + " pending.");
    }

    // ─────────────────────────────────────────────────────────────
    //  Broadcasting local edits
    // ─────────────────────────────────────────────────────────────

    /**
     * Broadcast a locally-generated operation to all connected peers.
     * Called by DocumentEditor after every keypress.
     *
     * Operations are sent immediately — no batching in this implementation.
     * In production, you'd batch ops over a ~50ms window to reduce overhead.
     */
    public void broadcast(Operation op) {
        var msg = new SyncMessage.Operations(localPeerId, List.of(op));
        int sent = 0;
        for (PeerConnection conn : connections.values()) {
            if (conn.isAlive()) {
                conn.send(msg);
                sent++;
            }
        }
        if (sent > 0) log.fine("Broadcast op to " + sent + " peers: " + op);
        else log.fine("No connected peers — op stored locally only");
    }

    // ─────────────────────────────────────────────────────────────
    //  Status
    // ─────────────────────────────────────────────────────────────

    public int connectedPeerCount() {
        return (int) connections.values().stream().filter(PeerConnection::isAlive).count();
    }

    public Set<String> connectedPeerIds() {
        return connections.entrySet().stream()
                .filter(e -> e.getValue().isAlive())
                .map(Map.Entry::getKey)
                .collect(java.util.stream.Collectors.toSet());
    }

    public boolean isOffline() { return connectedPeerCount() == 0; }

    public DeliveryBuffer getDeliveryBuffer() { return deliveryBuffer; }
}
