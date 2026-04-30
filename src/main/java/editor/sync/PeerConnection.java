package editor.sync;

import java.io.*;
import java.net.Socket;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.util.logging.Logger;

/**
 * Manages a single TCP connection to one remote peer.
 *
 * Each connection runs two threads:
 *   - Reader thread: continuously reads lines from the socket and calls
 *     the messageHandler callback.
 *   - Writer thread: drains a send queue and writes to the socket.
 *
 * This separation prevents slow reads from blocking fast writes and vice versa.
 *
 * Connection lifecycle:
 *   CONNECTING → CONNECTED → DISCONNECTED
 *
 * On disconnect, the EditorSession marks the peer offline and buffers
 * operations. When a new connection arrives (the peer reconnected), a
 * new PeerConnection replaces this one and triggers a full re-sync.
 */
public class PeerConnection implements Closeable {

    private static final Logger log = Logger.getLogger(PeerConnection.class.getName());
    private static final int    SEND_QUEUE_CAPACITY = 1000;

    private final Socket              socket;
    private final BufferedReader      reader;
    private final PrintWriter         writer;
    private final BlockingQueue<String> sendQueue;
    private final Consumer<SyncMessage> messageHandler;
    private final Runnable            onDisconnect;
    private final MessageCodec        codec;
    private final String              remotePeerId;

    private volatile boolean running = true;

    private final ExecutorService threads = Executors.newFixedThreadPool(2,
            r -> { Thread t = new Thread(r); t.setDaemon(true); return t; });

    public PeerConnection(Socket socket, String remotePeerId,
                          Consumer<SyncMessage> messageHandler,
                          Runnable onDisconnect) throws IOException {
        this.socket         = socket;
        this.remotePeerId   = remotePeerId;
        this.messageHandler = messageHandler;
        this.onDisconnect   = onDisconnect;
        this.codec          = new MessageCodec();
        this.sendQueue      = new LinkedBlockingQueue<>(SEND_QUEUE_CAPACITY);

        this.reader = new BufferedReader(new InputStreamReader(socket.getInputStream()));
        this.writer = new PrintWriter(new BufferedWriter(new OutputStreamWriter(socket.getOutputStream())), true);

        startThreads();
        log.info("Connected to peer: " + remotePeerId + " @ " + socket.getRemoteSocketAddress());
    }

    // ─────────────────────────────────────────────────────────────
    //  Public API
    // ─────────────────────────────────────────────────────────────

    /**
     * Enqueue a message for sending. Non-blocking.
     * Returns false if the queue is full (back-pressure).
     */
    public boolean send(SyncMessage msg) {
        try {
            String encoded = codec.encode(msg);
            return sendQueue.offer(encoded, 100, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            log.warning("Failed to enqueue message: " + e.getMessage());
            return false;
        }
    }

    public String getRemotePeerId() { return remotePeerId; }

    public boolean isAlive() { return running && !socket.isClosed(); }

    @Override
    public void close() {
        running = false;
        threads.shutdownNow();
        try { socket.close(); } catch (IOException ignored) {}
    }

    // ─────────────────────────────────────────────────────────────
    //  Background threads
    // ─────────────────────────────────────────────────────────────

    private void startThreads() {
        // Reader: decode incoming lines and dispatch to handler
        threads.submit(() -> {
            try {
                String line;
                while (running && (line = reader.readLine()) != null) {
                    if (line.isBlank()) continue;
                    try {
                        SyncMessage msg = codec.decode(line);
                        messageHandler.accept(msg);
                    } catch (Exception e) {
                        log.warning("Failed to decode message from " + remotePeerId + ": " + e.getMessage());
                    }
                }
            } catch (IOException e) {
                if (running) log.info("Peer " + remotePeerId + " disconnected: " + e.getMessage());
            } finally {
                disconnect();
            }
        });

        // Writer: drain send queue and write to socket
        threads.submit(() -> {
            try {
                while (running) {
                    String line = sendQueue.poll(500, TimeUnit.MILLISECONDS);
                    if (line != null) {
                        writer.println(line);
                        if (writer.checkError()) throw new IOException("Write error");
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException e) {
                if (running) log.warning("Write failed to " + remotePeerId + ": " + e.getMessage());
                disconnect();
            }
        });
    }

    private synchronized void disconnect() {
        if (!running) return;
        running = false;
        try { socket.close(); } catch (IOException ignored) {}
        log.info("Disconnected from peer: " + remotePeerId);
        onDisconnect.run();
    }
}
