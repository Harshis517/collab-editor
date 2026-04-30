package editor.sync;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.*;
import editor.crdt.CharId;
import editor.crdt.VectorClock;
import editor.log.Operation;

import java.io.IOException;
import java.util.*;

/**
 * Serializes and deserializes SyncMessages for transmission over TCP.
 *
 * Wire format: newline-terminated JSON strings.
 * Each message is a single JSON object with a "type" discriminator field.
 *
 * Example HELLO message:
 * {"type":"HELLO","peerId":"alice","clock":{"alice":5,"bob":3}}
 *
 * Example OPERATIONS message:
 * {"type":"OPS","from":"alice","ops":[{"type":"INSERT","charId":...}, ...]}
 */
public class MessageCodec {

    private final ObjectMapper json = new ObjectMapper();

    // ── Encoding ──────────────────────────────────────────────────

    public String encode(SyncMessage msg) throws IOException {
        ObjectNode root = json.createObjectNode();

        switch (msg) {
            case SyncMessage.Hello h -> {
                root.put("type", "HELLO");
                root.put("peerId", h.peerId());
                root.set("clock", clockToJson(h.clock()));
            }
            case SyncMessage.Operations o -> {
                root.put("type", "OPS");
                root.put("from", o.fromPeerId());
                ArrayNode opsNode = json.createArrayNode();
                for (Operation op : o.operations()) opsNode.add(operationToJson(op));
                root.set("ops", opsNode);
            }
            case SyncMessage.Ack a -> {
                root.put("type", "ACK");
                root.put("peerId", a.peerId());
                root.put("applied", a.appliedCount());
            }
            case SyncMessage.Ping p -> { root.put("type", "PING"); root.put("peerId", p.peerId()); }
            case SyncMessage.Pong p -> { root.put("type", "PONG"); root.put("peerId", p.peerId()); }
        }

        return json.writeValueAsString(root);
    }

    // ── Decoding ──────────────────────────────────────────────────

    public SyncMessage decode(String line) throws IOException {
        JsonNode root = json.readTree(line);
        String type = root.get("type").asText();

        return switch (type) {
            case "HELLO" -> {
                String peerId = root.get("peerId").asText();
                VectorClock clock = jsonToClock(root.get("clock"));
                yield new SyncMessage.Hello(peerId, clock);
            }
            case "OPS" -> {
                String from = root.get("from").asText();
                List<Operation> ops = new ArrayList<>();
                for (JsonNode opNode : root.get("ops")) ops.add(jsonToOperation(opNode));
                yield new SyncMessage.Operations(from, ops);
            }
            case "ACK" -> new SyncMessage.Ack(root.get("peerId").asText(), root.get("applied").asInt());
            case "PING" -> new SyncMessage.Ping(root.get("peerId").asText());
            case "PONG" -> new SyncMessage.Pong(root.get("peerId").asText());
            default -> throw new IOException("Unknown message type: " + type);
        };
    }

    // ── Helpers ───────────────────────────────────────────────────

    private ObjectNode clockToJson(VectorClock clock) {
        ObjectNode node = json.createObjectNode();
        clock.asMap().forEach((k, v) -> node.put(k, v));
        return node;
    }

    private VectorClock jsonToClock(JsonNode node) {
        Map<String, Long> map = new HashMap<>();
        node.fields().forEachRemaining(e -> map.put(e.getKey(), e.getValue().asLong()));
        return new VectorClock(map);
    }

    private ObjectNode operationToJson(Operation op) {
        ObjectNode root = json.createObjectNode();
        root.put("type", op.type().name());
        root.set("charId", charIdToJson(op.charId()));
        root.set("leftId", charIdToJson(op.leftId()));
        root.put("char", String.valueOf(op.character()));
        root.put("peerId", op.peerId());
        root.put("ts", op.timestamp());
        root.set("clock", clockToJson(op.clock()));
        return root;
    }

    private Operation jsonToOperation(JsonNode root) {
        Operation.Type type = Operation.Type.valueOf(root.get("type").asText());
        CharId charId  = jsonToCharId(root.get("charId"));
        CharId leftId  = jsonToCharId(root.get("leftId"));
        char   ch      = root.get("char").asText().charAt(0);
        String peerId  = root.get("peerId").asText();
        long   ts      = root.get("ts").asLong();
        VectorClock clock = jsonToClock(root.get("clock"));
        return new Operation(type, charId, leftId, ch, peerId, ts, clock);
    }

    private ObjectNode charIdToJson(CharId id) {
        ObjectNode node = json.createObjectNode();
        node.put("peerId", id.peerId());
        node.put("ts", id.timestamp());
        return node;
    }

    private CharId jsonToCharId(JsonNode node) {
        return new CharId(node.get("peerId").asText(), node.get("ts").asLong());
    }
}
