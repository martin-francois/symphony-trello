package ch.fmartin.symphony.trello.setup;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

final class ProjectDocsTest {

    @Test
    void everyReadmeAnchorLinkedFromProductCodeExistsInTheReadme() throws IOException {
        // given
        Map<String, String> linkedAnchors = Map.of(
                anchorOf(ProjectDocs.BROWSER_SETUP_URL), "ProjectDocs.BROWSER_SETUP_URL",
                anchorOf(ProjectDocs.WORKFLOW_CONTRACT_URL), "ProjectDocs.WORKFLOW_CONTRACT_URL",
                WorkflowMigrationReporter.GUIDE_ANCHOR, "WorkflowMigrationReporter.GUIDE_ANCHOR");

        // when
        Set<String> readmeAnchors = readmeAnchors();

        // then
        List<String> missing = new ArrayList<>();
        linkedAnchors.forEach((anchor, source) -> {
            if (!readmeAnchors.contains(anchor)) {
                missing.add(source + " links to missing README anchor #" + anchor);
            }
        });
        assertThat(missing).isEmpty();
    }

    @Test
    void readmeAnchorLinksAreBuiltOnlyInProjectDocsAndWorkflowMigrationReporter() throws IOException {
        // given
        List<String> forbidden = List.of("symphony-trello#", "README_URL + \"#", "README.md#");
        Set<String> allowedFiles = Set.of("ProjectDocs.java", "WorkflowMigrationReporter.java");

        // when
        List<String> offenders = new ArrayList<>();
        try (Stream<Path> sources = Files.walk(Path.of("src/main/java"))) {
            for (Path source : sources.filter(path -> path.toString().endsWith(".java")).toList()) {
                if (allowedFiles.contains(source.getFileName().toString())) {
                    continue;
                }
                String text = Files.readString(source);
                forbidden.stream()
                        .filter(text::contains)
                        .forEach(pattern -> offenders.add(source + " contains \"" + pattern + "\""));
            }
        }

        // then
        assertThat(offenders)
                .as("README anchor links must go through ProjectDocs or WorkflowMigrationReporter.GUIDE_ANCHOR")
                .isEmpty();
    }

    private static String anchorOf(String url) {
        return url.substring(url.indexOf('#') + 1);
    }

    private static Set<String> readmeAnchors() throws IOException {
        Set<String> anchors = new HashSet<>();
        Map<String, Integer> seen = new HashMap<>();
        boolean inCodeBlock = false;
        for (String line : Files.readAllLines(Path.of("README.md"))) {
            if (line.startsWith("```")) {
                inCodeBlock = !inCodeBlock;
                continue;
            }
            if (inCodeBlock || !line.startsWith("#")) {
                continue;
            }
            String heading = line.replaceFirst("^#+\\s+", "").strip();
            String slug = slug(heading);
            int duplicate = seen.merge(slug, 1, Integer::sum) - 1;
            anchors.add(duplicate == 0 ? slug : slug + "-" + duplicate);
        }
        return anchors;
    }

    private static String slug(String heading) {
        StringBuilder slug = new StringBuilder();
        for (char character : heading.toLowerCase(Locale.ROOT).toCharArray()) {
            if (Character.isLetterOrDigit(character) || character == '-') {
                slug.append(character);
            } else if (character == ' ') {
                slug.append('-');
            }
        }
        return slug.toString();
    }
}
