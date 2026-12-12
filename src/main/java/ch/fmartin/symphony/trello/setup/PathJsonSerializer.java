package ch.fmartin.symphony.trello.setup;

import java.nio.file.Path;
import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.ValueSerializer;

final class PathJsonSerializer extends ValueSerializer<Path> {
    @Override
    public void serialize(Path value, JsonGenerator generator, SerializationContext serializers) {
        generator.writeString(value.toString());
    }
}
