package ch.fmartin.symphony.trello.setup;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.commonmark.node.AbstractVisitor;
import org.commonmark.node.Heading;
import org.commonmark.node.Node;
import org.commonmark.parser.Parser;
import org.commonmark.renderer.text.TextContentRenderer;
import org.junit.jupiter.api.Test;

final class ProjectDocsTest {

    @Test
    void everyReadmeAnchorLinkedFromProductCodeExistsInTheReadme() throws IOException {
        // given
        Map<String, String> linkedAnchors = Map.of(
                "ProjectDocs.BROWSER_SETUP_URL", anchorOf(ProjectDocs.BROWSER_SETUP_URL),
                "ProjectDocs.WORKFLOW_CONTRACT_URL", anchorOf(ProjectDocs.WORKFLOW_CONTRACT_URL),
                "WorkflowMigrationReporter.GUIDE_ANCHOR", WorkflowMigrationReporter.GUIDE_ANCHOR);

        // when
        Set<String> readmeAnchors = readmeAnchors();

        // then
        assertThat(linkedAnchors)
                .allSatisfy((source, anchor) -> assertThat(readmeAnchors)
                        .as("README.md needs the heading for #%s, which %s links to", anchor, source)
                        .contains(anchor));
    }

    @Test
    void readmeAnchorLinksAreBuiltOnlyInProjectDocsAndWorkflowMigrationReporter() throws IOException {
        // given
        Set<String> allowedFiles = Set.of("ProjectDocs.java", "WorkflowMigrationReporter.java");

        // when
        try (Stream<Path> sources = Files.walk(Path.of("src/main/java"))) {

            // then
            assertThat(sources)
                    .filteredOn(source -> source.toString().endsWith(".java")
                            && !allowedFiles.contains(source.getFileName().toString()))
                    .isNotEmpty()
                    .allSatisfy(source -> assertThat(source)
                            .as("%s must link to README anchors through ProjectDocs", source)
                            .content()
                            .doesNotContain("symphony-trello#", "README_URL + \"#", "README.md#"));
        }
    }

    private static String anchorOf(String url) {
        return url.substring(url.indexOf('#') + 1);
    }

    private static Set<String> readmeAnchors() throws IOException {
        Set<String> anchors = new HashSet<>();
        Map<String, Integer> seen = new HashMap<>();
        TextContentRenderer plainText = TextContentRenderer.builder().build();
        Node readme = Parser.builder().build().parse(Files.readString(Path.of("README.md")));
        readme.accept(new AbstractVisitor() {
            @Override
            public void visit(Heading heading) {
                String slug = slug(plainText.render(heading).strip());
                int duplicate = seen.merge(slug, 1, Integer::sum) - 1;
                anchors.add(duplicate == 0 ? slug : slug + "-" + duplicate);
            }
        });
        return Set.copyOf(anchors);
    }

    /// Follows GitHub's rules for heading anchors, which also keep underscores.
    private static String slug(String heading) {
        var slug = new StringBuilder();
        for (char character : heading.toLowerCase(Locale.ROOT).toCharArray()) {
            if (Character.isLetterOrDigit(character) || character == '-' || character == '_') {
                slug.append(character);
            } else if (character == ' ') {
                slug.append('-');
            }
        }
        return slug.toString();
    }
}
