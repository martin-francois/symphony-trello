package ch.fmartin.symphony.trello.telemetry;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import tools.jackson.core.JacksonException;
import tools.jackson.core.util.DefaultIndenter;
import tools.jackson.core.util.DefaultPrettyPrinter;
import tools.jackson.databind.ObjectWriter;
import tools.jackson.databind.json.JsonMapper;

/// The single serializer for heartbeat bodies. Auto-detection is off so only the annotated
/// allowlist fields can appear, and the pretty-printed output uses `\n` on every platform so the
/// preview, the log line, and the wire body are byte-identical.
public final class HeartbeatJson {
    private static final ObjectWriter WRITER = JsonMapper.builder()
            .changeDefaultVisibility(vc -> vc.withGetterVisibility(JsonAutoDetect.Visibility.NONE))
            .changeDefaultVisibility(vc -> vc.withIsGetterVisibility(JsonAutoDetect.Visibility.NONE))
            .changeDefaultVisibility(vc -> vc.withFieldVisibility(JsonAutoDetect.Visibility.NONE))
            .changeDefaultVisibility(vc -> vc.withCreatorVisibility(JsonAutoDetect.Visibility.NONE))
            .build()
            .writer()
            .with(new DefaultPrettyPrinter().withObjectIndenter(new DefaultIndenter("  ", "\n")));

    private HeartbeatJson() {}

    public static String serialize(HeartbeatEvent event) {
        try {
            return WRITER.writeValueAsString(event);
        } catch (JacksonException exception) {
            throw new IllegalStateException("heartbeat serialization failed", exception);
        }
    }
}
