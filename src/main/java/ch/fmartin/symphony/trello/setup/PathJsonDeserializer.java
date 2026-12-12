package ch.fmartin.symphony.trello.setup;

import java.net.URI;
import java.nio.file.Path;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;

final class PathJsonDeserializer extends ValueDeserializer<Path> {
    @Override
    public Path deserialize(JsonParser parser, DeserializationContext context) {
        String value = parser.getValueAsString();
        if (value != null && value.startsWith("file:")) {
            return Path.of(URI.create(value));
        }
        return Path.of(value);
    }
}
