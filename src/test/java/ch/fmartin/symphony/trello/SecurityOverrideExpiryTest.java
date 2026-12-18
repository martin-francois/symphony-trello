package ch.fmartin.symphony.trello;

import static org.assertj.core.api.Assertions.assertThat;

import ch.fmartin.symphony.trello.testsupport.MavenPoms;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.parsers.ParserConfigurationException;
import javax.xml.xpath.XPathExpressionException;
import javax.xml.xpath.XPathFactory;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.w3c.dom.Document;
import org.xml.sax.SAXException;

/// A security override imports a patched dependency BOM ahead of the Quarkus BOM while the Quarkus BOM
/// still manages a vulnerable release. The override has to go once a Quarkus upgrade manages a release
/// outside every vulnerable range, and this test fails on that upgrade so nobody has to remember to look.
final class SecurityOverrideExpiryTest {
    private static final Path POM = Path.of("pom.xml");
    private static final String LOCAL_REPOSITORY_PROPERTY = "symphony.maven.local-repository";
    private static final String MANAGED_DEPENDENCIES = "/project/dependencyManagement/dependencies/dependency";
    private static final String IMPORTED_BOMS = MANAGED_DEPENDENCIES + "[scope='import']";
    private static final Pattern PROPERTY_REFERENCE = Pattern.compile("^\\$\\{([^}]+)}$");
    // Ranges compare plain releases only, so a qualifier such as -rc.1 fails instead of passing as the release.
    private static final Pattern PLAIN_RELEASE = Pattern.compile("^\\d+(?:\\.\\d+)*$");

    /// Versions from `introduced` (inclusive) up to `fixed` (exclusive) are vulnerable. The ranges of an entry
    /// cover every advisory for the guarded artifact, so the override cannot drop to a release that an older
    /// advisory affects. An advisory whose range a listed range contains in full may be left out.
    record VulnerableRange(String advisory, String introduced, String fixed) {
        boolean contains(String version) {
            int[] release = releaseNumbers(version);
            return Arrays.compare(release, releaseNumbers(introduced)) >= 0
                    && Arrays.compare(release, releaseNumbers(fixed)) < 0;
        }
    }

    /// An imported override BOM carries the release number of the artifact it guards, so its version stands
    /// for that artifact's version.
    record SecurityOverride(
            String bomGroupId,
            String bomArtifactId,
            String groupId,
            String artifactId,
            String trackingIssue,
            List<VulnerableRange> vulnerableRanges) {
        String bom() {
            return bomGroupId + ":" + bomArtifactId;
        }

        @Override
        public String toString() {
            return bom() + " for " + groupId + ":" + artifactId;
        }
    }

    record ImportedBom(String coordinates, String version) {}

    static List<SecurityOverride> securityOverrides() {
        return List.of(
                new SecurityOverride(
                        "io.opentelemetry",
                        "opentelemetry-bom",
                        "io.opentelemetry",
                        "opentelemetry-api",
                        "#1519",
                        List.of(
                                new VulnerableRange("GHSA-rcgg-9c38-7xpx", "0", "1.62.0"),
                                new VulnerableRange("GHSA-ccrj-gw8r-854m", "0", "1.67.0"),
                                new VulnerableRange("GHSA-rhhp-9w3f-775x", "1.64.0", "1.69.0"))),
                // The December 2026 ranges contain those of every earlier Jackson 3 advisory.
                jacksonOverride(
                        "jackson-core",
                        new VulnerableRange("GHSA-qfgh-52x5-cx93", "3.0.0", "3.1.10"),
                        new VulnerableRange("GHSA-qfgh-52x5-cx93", "3.2.0", "3.3.1")),
                jacksonOverride(
                        "jackson-databind",
                        new VulnerableRange("GHSA-6rrf-47c2-6jh9", "3.0.0", "3.1.10"),
                        new VulnerableRange("GHSA-6rrf-47c2-6jh9", "3.2.0", "3.3.1"),
                        new VulnerableRange("GHSA-wvjw-39xc-4jxc", "3.0.0", "3.1.10"),
                        new VulnerableRange("GHSA-wvjw-39xc-4jxc", "3.2.0", "3.3.1")));
    }

    private static SecurityOverride jacksonOverride(String artifactId, VulnerableRange... vulnerableRanges) {
        return new SecurityOverride(
                "tools.jackson", "jackson-bom", "tools.jackson.core", artifactId, "#1520", List.of(vulnerableRanges));
    }

    @MethodSource("securityOverrides")
    @ParameterizedTest
    void keepsTheOverrideOnlyWhileTheQuarkusBomManagesAVulnerableRelease(SecurityOverride override)
            throws IOException, ParserConfigurationException, SAXException, XPathExpressionException {
        // given
        Document project = MavenPoms.parse(POM);
        Document quarkusBom = MavenPoms.parse(quarkusBomPath(project));

        // when
        String quarkusVersion = managedVersion(quarkusBom, override.groupId(), override.artifactId());

        // then
        assertThat(override.vulnerableRanges())
                .as(
                        "Quarkus BOM manages %s:%s %s, outside every vulnerable range: delete the %s import and its"
                                + " version property from pom.xml, remove this entry, and close %s",
                        override.groupId(),
                        override.artifactId(),
                        quarkusVersion,
                        override.bom(),
                        override.trackingIssue())
                .anyMatch(range -> range.contains(quarkusVersion));
    }

    @MethodSource("securityOverrides")
    @ParameterizedTest
    void importsAPatchedReleaseAheadOfTheQuarkusBom(SecurityOverride override)
            throws IOException, ParserConfigurationException, SAXException, XPathExpressionException {
        // given
        Document project = MavenPoms.parse(POM);
        String quarkusBom = property(project, "quarkus.platform.group-id") + ":"
                + property(project, "quarkus.platform.artifact-id");

        // when
        List<ImportedBom> imports = importedBoms(project);

        // then
        assertThat(imports)
                .extracting(ImportedBom::coordinates)
                .as(
                        "Maven keeps the first import that manages an artifact, so %s must precede the Quarkus BOM",
                        override.bom())
                .containsSubsequence(override.bom(), quarkusBom);
        ImportedBom overrideImport = assertThat(imports)
                .as("pom.xml imports %s once", override.bom())
                .filteredOn(imported -> imported.coordinates().equals(override.bom()))
                .singleElement()
                .actual();
        assertThat(override.vulnerableRanges())
                .as("%s must import a release outside every vulnerable range", override)
                .noneMatch(range -> range.contains(overrideImport.version()));
    }

    private static int[] releaseNumbers(String version) {
        assertThat(version)
                .as("the version ranges compare plain releases; compare %s with the advisory by hand", version)
                .matches(PLAIN_RELEASE);
        String[] parts = version.split("\\.", -1);
        int[] numbers = new int[parts.length];
        for (int index = 0; index < parts.length; index++) {
            numbers[index] = Integer.parseInt(parts[index]);
        }
        return numbers;
    }

    private static List<ImportedBom> importedBoms(Document project) throws XPathExpressionException {
        List<ImportedBom> imports = new ArrayList<>();
        int count = Integer.parseInt(evaluate(project, "count(" + IMPORTED_BOMS + ")"));
        for (int position = 1; position <= count; position++) {
            String dependency = "(" + IMPORTED_BOMS + ")[" + position + "]";
            imports.add(new ImportedBom(
                    resolve(project, evaluate(project, dependency + "/groupId")) + ":"
                            + resolve(project, evaluate(project, dependency + "/artifactId")),
                    resolve(project, evaluate(project, dependency + "/version"))));
        }
        return List.copyOf(imports);
    }

    private static Path quarkusBomPath(Document project) throws XPathExpressionException {
        String groupId = property(project, "quarkus.platform.group-id");
        String artifactId = property(project, "quarkus.platform.artifact-id");
        String version = property(project, "quarkus.platform.version");
        String localRepository = System.getProperty(LOCAL_REPOSITORY_PROPERTY, "");
        assertThat(localRepository)
                .as("the Surefire system property %s names Maven's local repository", LOCAL_REPOSITORY_PROPERTY)
                .isNotBlank();
        return Path.of(localRepository)
                .resolve(groupId.replace('.', '/'))
                .resolve(artifactId)
                .resolve(version)
                .resolve(artifactId + "-" + version + ".pom");
    }

    private static String managedVersion(Document bom, String groupId, String artifactId)
            throws XPathExpressionException {
        String version = evaluate(
                bom,
                MANAGED_DEPENDENCIES + "[groupId='" + groupId + "'][artifactId='" + artifactId
                        + "'][not(classifier)]/version");
        return assertThat(version)
                .as("Quarkus BOM entry for %s:%s", groupId, artifactId)
                .isNotBlank()
                .actual();
    }

    private static String resolve(Document project, String value) throws XPathExpressionException {
        Matcher reference = PROPERTY_REFERENCE.matcher(value);
        return reference.matches() ? property(project, reference.group(1)) : value;
    }

    private static String property(Document project, String name) throws XPathExpressionException {
        String value = evaluate(project, "/project/properties/" + name);
        return assertThat(value).as("pom.xml property %s", name).isNotBlank().actual();
    }

    private static String evaluate(Document pom, String expression) throws XPathExpressionException {
        return XPathFactory.newDefaultInstance()
                .newXPath()
                .evaluate(expression, pom)
                .strip();
    }
}
