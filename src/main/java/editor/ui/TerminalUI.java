package editor.ui;

import editor.session.DocumentEditor;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A simple terminal-based editor UI.
 *
 * Commands:
 *   Any printable character → insert at cursor
 *   BACKSPACE               → delete character before cursor
 *   Arrow keys              → move cursor
 *   Ctrl+S                  → show status
 *   Ctrl+Q                  → quit
 *   Ctrl+P                  → connect to a peer
 *
 * The display refreshes automatically when remote changes arrive.
 * Status bar shows: peer ID | connected peers | log size | vector clock
 *
 * Note: this uses Java's System.in in raw mode via stty (Unix only).
 * On Windows, it falls back to line-buffered mode (type a line, press Enter).
 */
public class TerminalUI {

    private final DocumentEditor editor;
    private final boolean        rawMode;
    private int                  cursorPos = 0;
    private final AtomicBoolean  needsRedraw = new AtomicBoolean(true);
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();

    public TerminalUI(DocumentEditor editor) {
        this.editor  = editor;
        this.rawMode = isUnix();

        // Redraw on remote changes
        editor.setOnDocumentChange(text -> {
            needsRedraw.set(true);
            render();
        });

        // Periodic status refresh
        scheduler.scheduleAtFixedRate(this::render, 1, 2, TimeUnit.SECONDS);
    }

    public void run() throws IOException, InterruptedException {
        clearScreen();
        render();

        if (rawMode) runRawMode();
        else         runLineMode();

        scheduler.shutdownNow();
        editor.close();
    }

    // ─────────────────────────────────────────────────────────────
    //  Raw mode (Unix) — character-by-character input
    // ─────────────────────────────────────────────────────────────

    private void runRawMode() throws IOException {
        enableRawMode();
        try {
            while (true) {
                int key = System.in.read();
                if (key == -1) break;

                if (key == 17) break; // Ctrl+Q — quit

                boolean changed = handleKey(key);
                if (changed || needsRedraw.getAndSet(false)) render();
            }
        } finally {
            disableRawMode();
        }
    }

    private boolean handleKey(int key) throws IOException {
        if (key == 27) {
            // Escape sequence (arrow keys, etc.)
            int next = System.in.available() > 0 ? System.in.read() : -1;
            if (next == '[') {
                int dir = System.in.read();
                switch (dir) {
                    case 'D' -> cursorPos = Math.max(0, cursorPos - 1);                      // Left
                    case 'C' -> cursorPos = Math.min(editor.length(), cursorPos + 1);        // Right
                    case 'A' -> cursorPos = Math.max(0, cursorPos - lineWidth());            // Up
                    case 'B' -> cursorPos = Math.min(editor.length(), cursorPos + lineWidth()); // Down
                }
            }
            return true;
        }

        if (key == 127 || key == 8) {
            // Backspace
            if (cursorPos > 0) { editor.delete(--cursorPos); return true; }
            return false;
        }

        if (key == 19) {
            // Ctrl+S — show detailed status
            showStatus();
            return false;
        }

        if (key == 16) {
            // Ctrl+P — connect to peer
            promptPeerConnect();
            return false;
        }

        if (key == 13) {
            // Enter — insert newline
            editor.insert(cursorPos++, '\n');
            return true;
        }

        if (key >= 32 && key <= 126) {
            // Printable ASCII
            editor.insert(cursorPos++, (char) key);
            return true;
        }

        return false;
    }

    // ─────────────────────────────────────────────────────────────
    //  Line mode (fallback) — whole-line commands
    // ─────────────────────────────────────────────────────────────

    private void runLineMode() throws IOException {
        System.out.println();
        System.out.println("Line mode (raw mode unavailable).");
        System.out.println("Commands: :q (quit), :s (status), :p host:port peerId (connect peer)");
        System.out.println("Anything else is appended to the document.");
        System.out.println();

        Scanner scanner = new Scanner(System.in);
        while (scanner.hasNextLine()) {
            String line = scanner.nextLine();

            if (line.equals(":q")) break;

            if (line.equals(":s")) { showStatus(); continue; }

            if (line.startsWith(":p ")) {
                String[] parts = line.substring(3).split(" ");
                if (parts.length >= 2) {
                    String[] addr = parts[0].split(":");
                    try {
                        editor.connectPeer(parts[1], addr[0], Integer.parseInt(addr[1]));
                        System.out.println("Connecting to " + parts[1] + "...");
                    } catch (Exception e) {
                        System.out.println("Usage: :p host:port peerId");
                    }
                }
                continue;
            }

            // Append the line as text
            editor.append(line + "\n");
            render();
        }
    }

    // ─────────────────────────────────────────────────────────────
    //  Rendering
    // ─────────────────────────────────────────────────────────────

    private synchronized void render() {
        clearScreen();
        String text = editor.getText();

        // ── Document area ──
        System.out.print(ANSI_RESET);
        if (text.isEmpty()) {
            System.out.println(dim("[empty document]"));
        } else {
            // Split by lines, display with line numbers
            String[] lines = text.split("\n", -1);
            int charOffset = 0;
            for (int i = 0; i < lines.length; i++) {
                System.out.print(dim(String.format("%3d │ ", i + 1)));
                String line = lines[i];
                for (int j = 0; j < line.length(); j++) {
                    int pos = charOffset + j;
                    if (pos == cursorPos) System.out.print(CURSOR_HIGHLIGHT);
                    System.out.print(line.charAt(j));
                    if (pos == cursorPos) System.out.print(ANSI_RESET);
                }
                charOffset += line.length() + 1; // +1 for \n
                System.out.println();
            }
            // Show cursor at end if past all text
            if (cursorPos >= text.length()) {
                System.out.print(dim(String.format("%3d │ ", lines.length + 1)));
                System.out.println(CURSOR_HIGHLIGHT + " " + ANSI_RESET);
            }
        }

        // ── Status bar ──
        System.out.println();
        System.out.println("─".repeat(60));
        System.out.printf("  %s %s  │  peers: %s  │  log: %d ops  │  pos: %d/%d%n",
                bold(editor.getPeerId()),
                editor.isOffline() ? yellow("[OFFLINE]") : green("[ONLINE]"),
                editor.connectedPeers().isEmpty() ? dim("none") : String.join(", ", editor.connectedPeers()),
                editor.logSize(),
                cursorPos, editor.length());
        System.out.printf("  clock: %s%n", dim(editor.getClock().toString()));
        if (editor.pendingOps() > 0) {
            System.out.printf("  %s%n", yellow("⚠ " + editor.pendingOps() + " ops buffered (causal delivery pending)"));
        }
        System.out.println("─".repeat(60));
        System.out.println(dim("  Ctrl+Q quit │ Ctrl+S status │ Ctrl+P connect peer │ ← → navigate"));
    }

    private void showStatus() {
        System.out.println("\n── Detailed Status ─────────────────────────────────");
        System.out.println("  Peer ID    : " + editor.getPeerId());
        System.out.println("  Network    : " + (editor.isOffline() ? "OFFLINE" : "ONLINE"));
        System.out.println("  Connected  : " + editor.connectedPeers());
        System.out.println("  Doc length : " + editor.length() + " chars");
        System.out.println("  Log size   : " + editor.logSize() + " operations");
        System.out.println("  Vector clock: " + editor.getClock());
        System.out.println("  Buffered   : " + editor.pendingOps() + " ops");
        System.out.println("─────────────────────────────────────────────────────\n");
    }

    private void promptPeerConnect() throws IOException {
        disableRawMode();
        System.out.print("\nPeer ID: ");
        Scanner sc = new Scanner(System.in);
        String peerId = sc.nextLine().trim();
        System.out.print("Host:Port: ");
        String[] addr = sc.nextLine().trim().split(":");
        try {
            editor.connectPeer(peerId, addr[0], Integer.parseInt(addr[1]));
            System.out.println("Connecting to " + peerId + "...");
        } catch (Exception e) {
            System.out.println("Invalid address");
        }
        enableRawMode();
    }

    // ─────────────────────────────────────────────────────────────
    //  Terminal control
    // ─────────────────────────────────────────────────────────────

    private static final String ANSI_RESET       = "\u001B[0m";
    private static final String ANSI_BOLD        = "\u001B[1m";
    private static final String ANSI_DIM         = "\u001B[2m";
    private static final String ANSI_GREEN       = "\u001B[32m";
    private static final String ANSI_YELLOW      = "\u001B[33m";
    private static final String CURSOR_HIGHLIGHT = "\u001B[7m"; // Reverse video

    private void clearScreen() { System.out.print("\u001B[2J\u001B[H"); System.out.flush(); }
    private String bold(String s)   { return ANSI_BOLD   + s + ANSI_RESET; }
    private String dim(String s)    { return ANSI_DIM    + s + ANSI_RESET; }
    private String green(String s)  { return ANSI_GREEN  + s + ANSI_RESET; }
    private String yellow(String s) { return ANSI_YELLOW + s + ANSI_RESET; }

    private boolean isUnix() {
        String os = System.getProperty("os.name").toLowerCase();
        return os.contains("nix") || os.contains("nux") || os.contains("mac");
    }

    private void enableRawMode() {
        try { Runtime.getRuntime().exec(new String[]{"sh", "-c", "stty raw -echo < /dev/tty"}).waitFor(); }
        catch (Exception ignored) {}
    }

    private void disableRawMode() {
        try { Runtime.getRuntime().exec(new String[]{"sh", "-c", "stty sane < /dev/tty"}).waitFor(); }
        catch (Exception ignored) {}
    }

    private int lineWidth() { return 80; } // Approximate
}
