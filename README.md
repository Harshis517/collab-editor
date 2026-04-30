# Local-First Collaborative Text Editor

A distributed collaborative text editor demonstrating core distributed systems concepts:
**CRDT-based conflict resolution**, **vector clock causality tracking**, **append-only operation logs**,
and **peer-to-peer anti-entropy synchronization** — with no central server.

---

## Architecture

```
┌─────────────────────────────────────────────────────────────────────┐
│                        DocumentEditor                               │
│  (coordinates all subsystems; the only API callers touch)          │
└───────────────┬──────────────────┬──────────────────────────────────┘
                │                  │
    ┌───────────▼──────┐  ┌────────▼──────────────────────────────┐
    │      RGA          │  │           SyncManager                  │
    │  (in-memory CRDT) │  │  (peer connections + anti-entropy)     │
    │                   │  │                                        │
    │  CharNode linked  │  │  ┌─────────────┐  ┌────────────────┐  │
    │  list with        │  │  │PeerConnection│  │ DeliveryBuffer │  │
    │  tombstones       │  │  │(TCP reader + │  │(causal ordering│  │
    │                   │  │  │ writer)      │  │ of remote ops) │  │
    └───────────────────┘  └──────────────────────────────────────┘
                │
    ┌───────────▼──────────────┐
    │     OperationLog          │
    │  (append-only on disk)    │
    │  newline-delimited JSON   │
    │  one operation per line   │
    └───────────────────────────┘
```

---

## Key Concepts

### RGA (Replicated Growable Array)
Each character has a globally unique ID: `(peerId, logicalTimestamp)`. Insertions reference their
left neighbor by ID — not by index — making position stable across replicas. Deletions are
tombstones: nodes are marked deleted but never removed (other nodes may reference them as anchors).

**Convergence rule**: given the same set of operations in any order, all replicas produce the same
document. Concurrent inserts are ordered by CharId comparison: higher timestamp → further right.
If timestamps tie, larger peerId wins (deterministic, arbitrary but consistent).

### Vector Clocks
Each peer maintains `Map<peerId, sequenceNumber>`. `clock[p] = N` means "I've seen N operations
from peer p". Used to detect causal gaps before applying remote operations.

### Causal Delivery Buffer
Remote operations can arrive out-of-order due to network reordering. If op2 ("insert after X")
arrives before op1 ("insert X"), applying op2 immediately would fail. The buffer holds op2 until
op1 arrives and is applied, then releases it.

### Anti-Entropy Sync
When peers connect, they exchange vector clock summaries. Each peer computes which operations the
other is missing and sends only those — the delta. After the initial sync, new operations are
streamed in real-time as they are generated.

### Append-Only Log
Every operation is persisted to a newline-delimited JSON file before being applied. On startup,
the log is replayed to reconstruct the document. No separate "document file" is needed — the log
IS the source of truth.

---

## Project Structure

```
src/main/java/editor/
├── Main.java                  ← Entry point, CLI argument parsing
├── crdt/
│   ├── CharId.java            ← Unique character identity (peerId + timestamp)
│   ├── CharNode.java          ← RGA linked list node with tombstone flag
│   ├── VectorClock.java       ← Causality tracking (happens-before, merge)
│   └── RGA.java               ← ⭐ Core CRDT: insert, delete, convergence
├── log/
│   ├── Operation.java         ← INSERT/DELETE record — unit of the log
│   └── OperationLog.java      ← Append-only persistent log (JSON per line)
├── sync/
│   ├── SyncMessage.java       ← Wire protocol messages (sealed interface)
│   ├── MessageCodec.java      ← JSON encode/decode for network messages
│   ├── DeliveryBuffer.java    ← Causal delivery ordering buffer
│   ├── PeerConnection.java    ← TCP connection with reader/writer threads
│   └── SyncManager.java      ← ⭐ Anti-entropy protocol, peer management
├── session/
│   └── DocumentEditor.java   ← ⭐ Coordinator: ties RGA + log + sync together
└── ui/
    └── TerminalUI.java        ← Interactive terminal interface (ANSI, raw mode)
```

---

## How to Run

### Prerequisites
- Java 21+
- Maven 3.8+

### Build
```bash
cd collab-editor
mvn package -q
```

### Run — 3 Peers in 3 Terminals

**Terminal 1 (Alice):**
```bash
java -jar target/collab-editor.jar alice 7001
```

**Terminal 2 (Bob):**
```bash
java -jar target/collab-editor.jar bob 7002 alice:localhost:7001
```

**Terminal 3 (Carol):**
```bash
java -jar target/collab-editor.jar carol 7003 alice:localhost:7001 bob:localhost:7002
```

### Terminal Controls
| Key | Action |
|-----|--------|
| Any printable key | Insert character at cursor |
| Backspace | Delete character before cursor |
| ← → | Move cursor |
| Ctrl+S | Show detailed status |
| Ctrl+P | Connect to a new peer |
| Ctrl+Q | Quit |

In **line mode** (fallback, Windows or non-tty):
| Command | Action |
|---------|--------|
| `:q` | Quit |
| `:s` | Show status |
| `:p host:port peerId` | Connect to peer |
| Anything else | Append to document |

### Run Tests
```bash
mvn test
```

---

## Demo Scenarios to Try

### 1. Basic Collaboration
Open 3 terminals as above. Type in any window — watch the text appear in all three.

### 2. Offline Editing
1. Start Alice and Bob, let them connect.
2. Kill Bob's process (`Ctrl+Q`).
3. Type extensively in Alice's window.
4. Restart Bob: `java -jar target/collab-editor.jar bob 7002 alice:localhost:7001`
5. Watch Bob's document sync to Alice's state instantly on reconnect.

### 3. Concurrent Editing — See CRDT in Action
1. Start Alice and Bob.
2. Alice types "AAAA" rapidly.
3. Bob types "BBBB" rapidly at the same time.
4. Both documents will converge to "AAAABBBB" or "BBBBAAAA" — same on both sides.

### 4. Crash Recovery
1. Alice types a paragraph.
2. Kill Alice's process (Ctrl+C — simulate crash).
3. Restart Alice.
4. Her document is fully recovered from `logs/alice.log`.

### 5. Three-Way Partition Healing
1. Start Alice, Bob, Carol in a mesh.
2. Each types different text.
3. Kill all connections (stop Bob and Carol).
4. Restart Bob and Carol pointing to Alice.
5. All three converge to the same document.

---

## Distributed Systems Concepts Demonstrated

| Concept | Where |
|---------|-------|
| CRDT (Conflict-free Replicated Data Type) | `RGA.java` |
| Causality / happens-before | `VectorClock.java` |
| Causal broadcast / delivery buffer | `DeliveryBuffer.java` |
| Append-only log / event sourcing | `OperationLog.java` |
| Anti-entropy synchronization | `SyncManager.java` |
| Eventual consistency | All replicas converge after exchanging ops |
| Fault-tolerant replication | Offline editing + sync on reconnect |
| Idempotent operations | `RGA.applyRemote()`, `OperationLog.append()` |
| Local-first architecture | All reads/writes instant, sync async |

---

## Further Reading

- 📄 [RGA Paper — Roh et al. 2011](https://pages.lip6.fr/Marc.Shapiro/papers/RR-6956.pdf)
- 📄 [CRDT Survey — Shapiro et al. 2011](https://hal.inria.fr/inria-00555588/document)
- 📄 [Local-First Software — Kleppmann et al. 2019](https://www.inkandswitch.com/local-first/)
- 📄 [Automerge (production RGA implementation)](https://automerge.org/)
- 📚 Designing Data-Intensive Applications — Chapter 5, Replication

---

## Extending This Project

Ideas for further learning:

1. **Undo/Redo**: replay the log up to a checkpoint (operations are never lost)
2. **Cursor awareness**: broadcast cursor positions as separate metadata (not in the CRDT)
3. **Log compaction**: snapshot the document state + discard old log entries (GC tombstones)
4. **Delta-state CRDTs**: send only changed portions of the CRDT state instead of full ops
5. **Gossip protocol**: instead of full mesh connections, each peer gossips to K random peers
6. **Rich text**: extend CharNode to carry formatting spans (bold, italic) as metadata
