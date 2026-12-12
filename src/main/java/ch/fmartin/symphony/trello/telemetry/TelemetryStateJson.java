package ch.fmartin.symphony.trello.telemetry;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import java.io.IOException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.util.DefaultIndenter;
import tools.jackson.core.util.DefaultPrettyPrinter;
import tools.jackson.databind.DatabindException;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.deser.std.StdDeserializer;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.module.SimpleModule;
import tools.jackson.databind.ser.std.ToStringSerializer;

/// Jackson configuration for `telemetry.json`. Instants and dates are ISO-8601 strings; unknown
/// properties are rejected so a newer or foreign file is treated as unreadable rather than partly
/// understood.
final class TelemetryStateJson {
    private static final ObjectMapper MAPPER = JsonMapper.builder()
            .changeDefaultVisibility(vc -> vc.withGetterVisibility(JsonAutoDetect.Visibility.NONE))
            .changeDefaultVisibility(vc -> vc.withIsGetterVisibility(JsonAutoDetect.Visibility.NONE))
            .changeDefaultVisibility(vc -> vc.withFieldVisibility(JsonAutoDetect.Visibility.NONE))
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .addModule(new SimpleModule()
                    .addSerializer(Instant.class, ToStringSerializer.instance)
                    .addSerializer(LocalDate.class, ToStringSerializer.instance)
                    .addDeserializer(Instant.class, new InstantDeserializer())
                    .addDeserializer(LocalDate.class, new LocalDateDeserializer()))
            .build();

    private TelemetryStateJson() {}

    static String write(TelemetryState state) throws IOException {
        return MAPPER.writer()
                        .with(new DefaultPrettyPrinter().withObjectIndenter(new DefaultIndenter("  ", "\n")))
                        .writeValueAsString(state)
                + "\n";
    }

    static TelemetryState read(String json) throws IOException {
        TelemetryState state = MAPPER.readValue(json, TelemetryState.class);
        if (state == null) {
            throw new IOException("telemetry state is empty");
        }
        return state;
    }

    /// Jackson deserializers are Serializable, so the parser is a method of each concrete subclass
    /// instead of a lambda field that serialization could not restore.
    private abstract static class IsoDeserializer<T> extends StdDeserializer<T> {
        private static final long serialVersionUID = 1L;

        IsoDeserializer(Class<T> type) {
            super(type);
        }

        abstract T parse(String text);

        @Override
        public T deserialize(JsonParser json, DeserializationContext context) {
            String text = json.getValueAsString();
            if (text == null) {
                throw DatabindException.from(json, "telemetry state contains a non-text date or time");
            }
            try {
                return parse(text);
            } catch (DateTimeParseException exception) {
                throw DatabindException.from(json, "telemetry state contains a malformed date or time", exception);
            }
        }
    }

    private static final class InstantDeserializer extends IsoDeserializer<Instant> {
        private static final long serialVersionUID = 1L;

        InstantDeserializer() {
            super(Instant.class);
        }

        @Override
        Instant parse(String text) {
            return Instant.parse(text);
        }
    }

    private static final class LocalDateDeserializer extends IsoDeserializer<LocalDate> {
        private static final long serialVersionUID = 1L;

        LocalDateDeserializer() {
            super(LocalDate.class);
        }

        @Override
        LocalDate parse(String text) {
            return LocalDate.parse(text);
        }
    }
}
