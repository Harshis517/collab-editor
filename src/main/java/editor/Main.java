package editor;

import editor.session.DocumentEditor;
import editor.ui.TerminalUI;

import java.io.IOException;
import java.nio.file.*;

/**
 * Entry point for the collaborative text editor.
 *
 * Usage:
 *   java -jar collab-editor.jar <peerId> <port> [peer1Id:host:port] [peer2Id:host:port] ...
 *
 * Examples:
 *
 *   # Start first peer (Alice), listening on port 7001
 *   java -jar collab-editor.jar alice 7001
 *
 *   # Start second peer (Bob), port 7002, connecting to Alice
 *   java -jar collab-editor.jar bob 7002 alice:localhost:7001
 *
 *   # Start third peer (Carol), port 7003, connecting to both
 *   java -jar collab-editor.jar carol 7003 alice:localhost:7001 bob:localhost:7002
 *
 * The operation log is stored in: ./logs/<peerId>.log
 * Starting a peer with the same peerId resumes from the last session (crash recovery).
 */
public class Main {

    public static void main(String[] args) throws IOException, InterruptedException {
        if (args.length < 2) {
            System.err.println("Usage: collab-editor <peerId> <port> [peerId:host:port ...]");
            System.err.println();
            System.err.println("Example (3 terminals):");
            System.err.println("  Terminal 1: java -jar collab-editor.jar alice 7001");
            System.err.println("  Terminal 2: java -jar collab-editor.jar bob   7002 alice:localhost:7001");
            System.err.println("  Terminal 3: java -jar collab-editor.jar carol 7003 alice:localhost:7001 bob:localhost:7002");
            System.exit(1);
        }

        String peerId = args[0];
        int    port   = Integer.parseInt(args[1]);

        // Operation log lives in ./logs/<peerId>.log
        Path logDir  = Paths.get("logs");
        Path logFile = logDir.resolve(peerId + ".log");
        Files.createDirectories(logDir);

        System.out.println("╔══════════════════════════════════════════════╗");
        System.out.println("║     Local-First Collaborative Text Editor    ║");
        System.out.println("╚══════════════════════════════════════════════╝");
        System.out.println("  Peer ID : " + peerId);
        System.out.println("  Port    : " + port);
        System.out.println("  Log     : " + logFile);
        System.out.println();

        // Configure logging
        System.setProperty("java.util.logging.SimpleFormatter.format",
                "[%1$tH:%1$tM:%1$tS] %4$s %2$s: %5$s%n");
        java.util.logging.Logger.getLogger("").setLevel(java.util.logging.Level.WARNING);

        // Open the document session (replays log if it exists)
        DocumentEditor editor = DocumentEditor.open(peerId, logFile, port);

        // Connect to any specified peers
        for (int i = 2; i < args.length; i++) {
            String[] parts = args[i].split(":");
            if (parts.length != 3) {
                System.err.println("Invalid peer spec (expected peerId:host:port): " + args[i]);
                continue;
            }
            String remotePeerId = parts[0];
            String host         = parts[1];
            int    remotePort   = Integer.parseInt(parts[2]);
            System.out.println("  Connecting to peer: " + remotePeerId + " @ " + host + ":" + remotePort);
            editor.connectPeer(remotePeerId, host, remotePort);
        }

        System.out.println();
        System.out.println("Starting editor... (give peers a moment to connect)");
        Thread.sleep(500);

        // Launch the terminal UI
        new TerminalUI(editor).run();
    }
}
