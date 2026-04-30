package editor.log;

import editor.crdt.CharId;
import editor.crdt.VectorClock;

import java.util.Objects;

public record Operation(
        Type    type,
        CharId  charId,
        CharId  leftId,
        char    character,
        String  peerId,
        long    timestamp,
        VectorClock clock
) {

    public enum Type { INSERT, DELETE }

    public String operationId() {
        return peerId + ":" + timestamp;
    }

    public boolean isDependencyMet(java.util.function.Predicate<CharId> hasNode) {
        return switch (type) {
            case INSERT -> hasNode.test(leftId);
            case DELETE -> hasNode.test(charId);
        };
    }

    @Override
    public String toString() {
        return String.format("Op{%s charId=%s left=%s char='%s' peer=%s ts=%d}",
                type, charId, leftId,
                type == Type.INSERT ? character : '†',
                peerId, timestamp);
    }

    @Override
    public boolean equals(Object o) {
        if (!(o instanceof Operation op)) return false;
        return Objects.equals(peerId, op.peerId) && timestamp == op.timestamp;
    }

    @Override
    public int hashCode() { return Objects.hash(peerId, timestamp); }
}
