package ch.fmartin.symphony.trello.agent;

import java.time.Instant;
import java.util.Map;
import tools.jackson.databind.JsonNode;

public record AgentEvent(
        String event,
        Instant timestamp,
        String workerIdentity,
        Long codexAppServerPid,
        String threadId,
        String turnId,
        String message,
        Map<String, Long> usage,
        JsonNode payload) {
    public AgentEvent {
        usage = usage == null ? null : Map.copyOf(usage);
    }
}
