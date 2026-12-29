package ch.fmartin.symphony.trello;

import static java.nio.file.Path.of;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

final class ContinuousFuzzingWorkflowTest {
    private static final Path WORKFLOW = of(".github/workflows/continuous-fuzzing.yml");
    private static final Path WATCHDOG = of(".github/workflows/continuous-fuzzing-watchdog.yml");
    private static final Path WATCHDOG_MONITOR = of("scripts/monitor-clusterfuzzlite-running");
    private static final Path OSS_FUZZ_BUILD = of("oss-fuzz/build.sh");
    private static final String UNSAFE_WORKAROUND_EXPIRY_CHECK =
            ".clusterfuzzlite/check-unsafe-memory-access-workaround";
    private static final Path STANDALONE_FUZZERS = of("src/test/java/ch/fmartin/symphony/trello/fuzz");
    private static final Path TARGET_SELECTOR = of("scripts/select-clusterfuzzlite-target");
    private static final Path COVERAGE_VERIFIER = of("scripts/verify-clusterfuzzlite-coverage");
    private static final Path TEST_SOURCES = of("src/test/java");
    private static final Pattern PROJECT_IMPORT =
            Pattern.compile("^import (?:static )?(ch\\.fmartin\\.symphony\\.trello\\.[\\w.]+);$", Pattern.MULTILINE);
    // The explicit helper manifest is relative to test_class_root in oss-fuzz/build.sh.
    private static final Pattern COPIED_TEST_HELPERS = Pattern.compile("^  ([\\w/]+)$", Pattern.MULTILINE);
    private static final String CLUSTERFUZZLITE_COMMIT = "884713a6c30a92e5e8544c39945cd7cb630abcd1";
    private static final Pattern UNPINNED_ACTION = Pattern.compile("uses: [^\\s]+@(?![0-9a-f]{40}(?:\\s|$))");
    private static final Pattern PINNED_TEMURIN_IMAGE =
            Pattern.compile("FROM eclipse-temurin:25\\.\\d+\\.\\d+(?:\\.\\d+)?_\\d+-jdk@sha256:[0-9a-f]{64} AS jdk");

    @Test
    void batchFuzzingRunsOnlyOnMainWithPersistentCorporaAndNativeReporting() throws IOException {
        // given
        String source = workflowSource();

        // when
        String batchJob = source.substring(source.indexOf("  batch:"), source.indexOf("  prune:"));

        // then
        assertThat(batchJob)
                .contains(
                        "github.ref == 'refs/heads/main'",
                        "runs-on: ubuntu-latest",
                        "timeout-minutes: 100",
                        "fail-fast: false",
                        "max-parallel: 1",
                        "group: continuous-fuzzing-batch-main-${{ matrix.target }}",
                        "CFL_TARGET: ${{ matrix.target }}",
                        "CFL_FULL_SHARE_SECONDS: ${{ inputs.fuzz_seconds }}",
                        "CFL_AUTOMATIC_BUDGET: ${{ inputs.automatic_budget }}",
                        "scripts/select-clusterfuzzlite-target \"$CFL_TARGET\" \"$CFL_FULL_SHARE_SECONDS\"",
                        "google/clusterfuzzlite/actions/build_fuzzers@" + CLUSTERFUZZLITE_COMMIT,
                        "FUZZ_SECONDS: ${{ steps.target.outputs.fuzz_seconds }}",
                        "LANGUAGE: jvm",
                        "MODE: batch",
                        "GIT_STORE_REPO: https://${{ secrets.CLUSTERFUZZLITE_STORAGE_TOKEN }}@github.com/"
                                + "martin-francois/symphony-trello-fuzzing-storage.git",
                        "name: fuzz-finding-${{ matrix.target }}")
                .doesNotContain("blacksmith-");
        String verifyStep = batchJob.substring(batchJob.indexOf("      - name: Verify corpus persistence"));
        assertThat(verifyStep.substring(0, verifyStep.indexOf("      - name: Encrypt the finding")))
                .as("the verifier reads the target through env, never an expression inside run")
                .contains(
                        "CFL_TARGET: ${{ matrix.target }}",
                        "scripts/verify-clusterfuzzlite-storage corpus \"$CFL_TARGET\"")
                .doesNotContain("corpus \"${{");
    }

    @Test
    void findingsLeaveTheRunnerOnlyEncrypted() throws IOException {
        // given
        String source = workflowSource();

        // when
        List<String> fuzzingJobs = List.of(
                source.substring(source.indexOf("  code-change:"), source.indexOf("  continuous-build:")),
                source.substring(source.indexOf("  batch:"), source.indexOf("  prune:")),
                source.substring(source.indexOf("  prune:"), source.indexOf("  coverage:")),
                source.substring(source.indexOf("  coverage:"), source.indexOf("  report-findings:")));

        // then
        assertThat(source)
                .as("these print the stack trace and the input or publish them in readable form")
                .doesNotContain("actions/run_fuzzers@", "upload-sarif@", "path: out/artifacts");
        assertThat(fuzzingJobs)
                .allSatisfy(job -> assertThat(job)
                        .containsSubsequence(
                                "id: fuzz",
                                "/output.log",
                                "steps.fuzz.outcome == 'failure'",
                                "scripts/fuzz-findings/encrypt \"$RUNNER_TEMP/finding.cms\"",
                                "uses: actions/upload-artifact@",
                                "name: fuzz-finding-",
                                "path: ${{ runner.temp }}/finding.cms"));
    }

    @Test
    void noBuildRunsTheFuzzersInThePublicLog() throws IOException {
        // given
        String source = workflowSource();

        // when
        List<String> buildSteps = Stream.of(source.split("\n      - "))
                .filter(step -> step.contains("build_fuzzers@"))
                .toList();

        // then
        assertThat(buildSteps).isNotEmpty().allSatisfy(step -> assertThat(step).contains("bad-build-check: false"));
    }

    @Test
    void onlyTheReportingJobCanWriteIssues() throws IOException {
        // given
        String source = workflowSource();

        // when
        String reportJob = source.substring(source.indexOf("  report-findings:"), source.indexOf("  continue-batch:"));

        // then
        assertThat(source).containsOnlyOnce("issues: write").doesNotContain("security-events: write");
        assertThat(reportJob)
                .contains(
                        "always()",
                        "github.ref == 'refs/heads/main'",
                        "needs: [batch, prune, coverage]",
                        "issues: write",
                        "scripts/fuzz-findings/report");
    }

    @Test
    void corpusPruningRunsEveryFourthCycleAndCanBeDispatchedManually() throws IOException {
        // given
        String source = workflowSource();

        // when
        String pruneJob = source.substring(source.indexOf("  prune:"));

        // then
        assertThat(source)
                .contains("workflow_dispatch:", "operation:", "fuzz_seconds:", "continue_fuzzing:", "cycle_index:");
        assertThat(pruneJob)
                .contains(
                        "github.ref == 'refs/heads/main'",
                        "inputs.operation == 'prune'",
                        "inputs.continue_fuzzing",
                        "inputs.cycle_index == 3",
                        "always()",
                        "needs: batch",
                        "FUZZ_SECONDS: 600",
                        "MODE: prune",
                        "scripts/verify-clusterfuzzlite-storage corpus")
                .doesNotContain("github.event_name == 'schedule'", "blacksmith-");
    }

    @Test
    void frequentWatchdogRestartsOnlyAnIdleContinuousChain() throws IOException {
        // given
        String watchdog = Files.readString(WATCHDOG);

        // when
        var unpinnedAction = UNPINNED_ACTION.matcher(watchdog);

        // then
        assertThat(watchdog)
                .contains(
                        "push:",
                        "branches:",
                        "- main",
                        "paths:",
                        "- .github/workflows/continuous-fuzzing-watchdog.yml",
                        "workflow_run:",
                        "workflows:",
                        "- Continuous Fuzzing",
                        "types:",
                        "- completed",
                        "workflow_dispatch:",
                        "github.event_name != 'workflow_run'",
                        "github.event.workflow_run.event == 'workflow_dispatch'",
                        "github.event.workflow_run.head_branch == 'main'",
                        "startsWith(github.event.workflow_run.display_title, 'Continuous batch cycle ')",
                        "group: continuous-fuzzing-watchdog",
                        "cancel-in-progress: false",
                        "timeout-minutes: 350",
                        "runs-on: ubuntu-latest",
                        "actions: write",
                        "contents: read",
                        "scripts/queue-clusterfuzzlite-watchdog",
                        "scripts/monitor-clusterfuzzlite-running")
                .doesNotContain("schedule:", "blacksmith-");
        assertThat(unpinnedAction.find())
                .as("watchdog workflow has an unpinned action")
                .isFalse();
    }

    @Test
    void watchdogQueuesItsSuccessorBeforeMonitoringTheContinuousChain() throws IOException {
        // given
        String watchdog = Files.readString(WATCHDOG);
        String monitor = Files.readString(WATCHDOG_MONITOR);
        String source = workflowSource();

        // when
        int queueCall = monitor.indexOf("$script_directory/queue-clusterfuzzlite-watchdog");
        int chainCheck = monitor.indexOf("$script_directory/ensure-clusterfuzzlite-running");

        // then
        assertThat(watchdog)
                .contains(
                        "CFL_WATCH_ITERATIONS: 18",
                        "CFL_WATCH_INTERVAL_SECONDS: 900",
                        "CFL_WATCH_COMMAND_TIMEOUT_SECONDS: 120",
                        "run: scripts/monitor-clusterfuzzlite-running")
                .doesNotContain("schedule:", "blacksmith-");
        assertThat(queueCall).isNotNegative().isLessThan(chainCheck);
        assertThat(source).doesNotContain("schedule:", "  watchdog:");
    }

    @Test
    void watchdogRecoveryEventsCannotStartFromPullRequestRuns() throws IOException {
        // given
        String watchdog = Files.readString(WATCHDOG);

        // when
        String recoveryCondition =
                watchdog.substring(watchdog.indexOf("    if: >-"), watchdog.indexOf("    concurrency:"));

        // then
        assertThat(recoveryCondition)
                .contains(
                        "github.event.workflow_run.event == 'workflow_dispatch'",
                        "github.event.workflow_run.head_branch == 'main'",
                        "startsWith(github.event.workflow_run.display_title, 'Continuous batch cycle ')")
                .doesNotContain("github.event.workflow_run.conclusion != 'success'");
    }

    @Test
    void completedLongBatchDispatchesItsSuccessorAndCarriesDailyMaintenance() throws IOException {
        // given
        String source = workflowSource();

        // when
        String continuationJob = source.substring(source.indexOf("  continue-batch:"));
        String pruneJob = source.substring(source.indexOf("  prune:"), source.indexOf("  coverage:"));
        String coverageJob = coverageJobSource(source);

        // then
        assertThat(source)
                .contains(
                        "format('Continuous batch cycle {0}', inputs.cycle_index)",
                        "continue_fuzzing:",
                        "cycle_index:",
                        "group: >-",
                        "continuous-fuzzing-${{",
                        "inputs.operation == 'batch'",
                        "inputs.operation == 'prune'",
                        "&& 'corpus-main'",
                        "cancel-in-progress: false");
        assertThat(pruneJob)
                .contains("inputs.continue_fuzzing", "inputs.cycle_index == 3")
                .doesNotContain("blacksmith-");
        assertThat(coverageJob)
                .contains("inputs.continue_fuzzing", "inputs.cycle_index == 3")
                .doesNotContain("blacksmith-");
        assertThat(continuationJob)
                .contains(
                        "always()",
                        "!cancelled()",
                        "needs: [batch, prune, coverage]",
                        "needs.batch.result == 'success'",
                        "actions: write",
                        "runs-on: ubuntu-latest",
                        "scripts/continue-clusterfuzzlite-batch")
                .doesNotContain("blacksmith-");
    }

    @Test
    void usefulClusterFuzzLiteModesUseDedicatedVerifiedStorage() throws IOException {
        // given
        String source = workflowSource();

        // when
        String codeChangeJob =
                source.substring(source.indexOf("  code-change:"), source.indexOf("  continuous-build:"));
        String continuousBuildJob = source.substring(source.indexOf("  continuous-build:"), source.indexOf("  batch:"));
        String coverageJob = coverageJobSource(source);

        // then
        assertThat(codeChangeJob)
                .contains(
                        "github.event_name == 'pull_request'",
                        "FUZZ_SECONDS: 300",
                        "MODE: code-change",
                        "storage-repo: https://github.com/martin-francois/symphony-trello-fuzzing-storage.git",
                        "storage-repo-branch: main",
                        "storage-repo-branch-coverage: gh-pages")
                .doesNotContain("CLUSTERFUZZLITE_STORAGE_TOKEN", "parallel-fuzzing: true");
        assertThat(continuousBuildJob).contains("github.event_name == 'push'", "upload-build: true");
        assertThat(continuousBuildJob).doesNotContain("CLUSTERFUZZLITE_STORAGE_TOKEN", "storage-repo:");
        assertThat(coverageJob)
                .contains(
                        "Generate and publish Java 25 fuzzing coverage",
                        "sanitizer: coverage",
                        "CLUSTERFUZZLITE_STORAGE_TOKEN",
                        "scripts/run-clusterfuzzlite-coverage",
                        "scripts/verify-clusterfuzzlite-storage coverage");
        assertThat(source)
                .contains(
                        "storage-repo-branch: main",
                        "storage-repo-branch-coverage: gh-pages",
                        "CLUSTERFUZZLITE_STORAGE_TOKEN")
                .doesNotContain("blacksmith-", "PERSONAL_ACCESS_TOKEN", "contents: write");
    }

    @Test
    void coverageInstallsJava25BeforeRunningTheHostMavenWrapper() throws IOException {
        // given
        String source = workflowSource();

        // when
        String coverageJob = coverageJobSource(source);

        // then
        assertThat(coverageJob)
                .containsSubsequence(
                        "uses: actions/setup-java@",
                        "distribution: temurin",
                        "java-version: \"25.0.5+100000002.0.LTS\"",
                        "scripts/run-clusterfuzzlite-coverage");
    }

    private static String coverageJobSource(String source) {
        return source.substring(source.indexOf("  coverage:"));
    }

    @Test
    void longRunningOperationsHaveIndependentConcurrencyGroups() throws IOException {
        // given
        List<String> expectedGroups = List.of(
                "group: continuous-fuzzing-batch-main-${{ matrix.target }}",
                "group: continuous-fuzzing-prune-main",
                "group: continuous-fuzzing-coverage-main",
                "group: continuous-fuzzing-build-main",
                "group: continuous-fuzzing-code-change-${{ github.event.pull_request.number }}");

        // when
        String source = workflowSource();

        // then
        assertThat(expectedGroups).allSatisfy(group -> assertThat(source).containsOnlyOnce(group));
    }

    @Test
    void workflowActionsArePinnedAndBuildIntegrationReusesOssFuzzPackaging() throws IOException {
        // given
        String workflow = workflowSource();
        String dockerfile = Files.readString(of(".clusterfuzzlite/Dockerfile"));
        String coverageDockerfile = Files.readString(of(".clusterfuzzlite/coverage-runner.Dockerfile"));
        String ossFuzzDockerfile = Files.readString(of("oss-fuzz/Dockerfile"));
        String buildScript = Files.readString(of(".clusterfuzzlite/build.sh"));
        String project = Files.readString(of(".clusterfuzzlite/project.yaml"));

        // when
        var unpinnedAction = UNPINNED_ACTION.matcher(workflow);

        // then
        assertThat(unpinnedAction.find()).as("workflow has an unpinned action").isFalse();
        assertThat(dockerfile)
                .contains(
                        "COPY --from=jdk /opt/java/openjdk/ \"$JAVA_HOME/\"",
                        "FROM gcr.io/oss-fuzz-base/base-builder-jvm@sha256:",
                        "COPY . /src/symphony-trello",
                        "COPY .clusterfuzzlite/build.sh /src/build.sh")
                .doesNotContain("git clone", "api.adoptium.net/v3/binary/latest");
        assertThat(dockerfile).containsPattern(PINNED_TEMURIN_IMAGE);
        assertThat(coverageDockerfile)
                .contains(
                        "FROM gcr.io/oss-fuzz-base/clusterfuzzlite-run-fuzzers:v1@sha256:",
                        "COPY org.jacoco.agent-*-runtime.jar /opt/jacoco-agent.jar",
                        "COPY org.jacoco.cli-*-nodeps.jar /opt/jacoco-cli.jar")
                .doesNotContain("clusterfuzzlite-run-fuzzers:v1\n");
        assertThat(ossFuzzDockerfile)
                .containsPattern(PINNED_TEMURIN_IMAGE)
                .contains("COPY --from=jdk /opt/java/openjdk/ \"$JAVA_HOME/\"")
                .doesNotContain("api.adoptium.net/v3/binary/latest");
        assertThat(buildScript).contains("bash \"$SRC/symphony-trello/oss-fuzz/build.sh\"");
        assertThat(OSS_FUZZ_BUILD)
                .content(StandardCharsets.UTF_8)
                .as("the standalone fuzzers call these test helpers, so OSS-Fuzz must package them")
                .contains(
                        "  TestCards\n",
                        "agent/TrelloHandoffToolFuzzInvariants",
                        "testsupport/TestRepositoryUris",
                        "tracker/InMemoryTrelloBoard",
                        "tracker/TrelloReferenceFuzzInvariants");
        assertThat(project).contains("language: jvm");
    }

    @Test
    void fuzzerJvmGrantsJazzerNativeAccessAndChecksTheUnsafeWorkaroundForExpiry() throws IOException {
        // given
        String ossFuzzBuild = Files.readString(OSS_FUZZ_BUILD);
        String clusterFuzzLiteBuild = Files.readString(of(".clusterfuzzlite/build.sh"));

        // when
        String expiryCheck = Files.readString(of(UNSAFE_WORKAROUND_EXPIRY_CHECK));

        // then
        assertThat(ossFuzzBuild)
                .contains(
                        "jvm_permissions='--enable-native-access=ALL-UNNAMED:-Xshare\\\\:off'",
                        "--sun-misc-unsafe-memory-access=\\${SYMPHONY_TRELLO_FUZZ_UNSAFE_MEMORY_ACCESS:-allow}",
                        "--jvm_args=\"\\$mem_settings:-Djava.awt.headless=true:\\$jvm_permissions:\\$unsafe_memory_access\"");
        assertThat(clusterFuzzLiteBuild)
                .as("the Unsafe workaround (#913) runs only together with its expiry check")
                .contains("bash \"$SRC/symphony-trello/oss-fuzz/build.sh\"\n" + "\"$SRC/symphony-trello/"
                        + UNSAFE_WORKAROUND_EXPIRY_CHECK + "\"\n");
        assertThat(expiryCheck)
                .contains(
                        "SYMPHONY_TRELLO_FUZZ_UNSAFE_MEMORY_ACCESS=warn",
                        "WARNING: A terminally deprecated method in sun.misc.Unsafe has been called");
    }

    @Test
    void everyStandaloneFuzzerIsWiredIntoBatchPruneAndCoverage() throws IOException {
        // given
        Set<String> fuzzerNames = standaloneFuzzerNames();
        String source = workflowSource();

        // when
        int matrixStart = source.indexOf("      matrix:");
        String batchMatrix = source.substring(matrixStart, source.indexOf("    concurrency:", matrixStart));
        String prunedCorpora = source.substring(
                source.indexOf("          scripts/verify-clusterfuzzlite-storage corpus"),
                source.indexOf("  coverage:"));

        // then
        assertThat(fuzzerNames)
                .as("a standalone fuzzer missing from one place is never fuzzed, pruned, or coverage-checked")
                .allSatisfy(fuzzer -> {
                    assertThat(batchMatrix).as("batch matrix").contains("- " + fuzzer + "\n");
                    assertThat(prunedCorpora).as("pruned corpus verification").contains(" " + fuzzer + "\n");
                    assertThat(TARGET_SELECTOR)
                            .as("target budget")
                            .content(StandardCharsets.UTF_8)
                            .contains("[" + fuzzer + "]=");
                    assertThat(COVERAGE_VERIFIER)
                            .as("coverage contract")
                            .content(StandardCharsets.UTF_8)
                            .contains("\"" + fuzzer + "|");
                });
    }

    @Test
    void ossFuzzBuildCopiesEveryTestHelperAStandaloneFuzzerImports() throws IOException {
        // given
        Set<String> importedTestHelpers = testClassesImportedByStandaloneFuzzers();
        String ossFuzzBuild = Files.readString(OSS_FUZZ_BUILD);

        // when
        Set<String> copiedTestHelpers = copiedTestHelpers(ossFuzzBuild);

        // then
        assertThat(importedTestHelpers)
                .as("a test helper missing from the OSS-Fuzz class path fails its fuzzer when the class loads")
                .isNotEmpty()
                .isSubsetOf(copiedTestHelpers);
    }

    @Test
    void everyStandaloneFuzzerHasASeedCorpus() throws IOException {
        // given
        Path corpora = of("oss-fuzz/corpora");

        // when
        Set<String> fuzzerNames = standaloneFuzzerNames();
        Map<String, Integer> seedCounts = new TreeMap<>();
        try (var directories = Files.newDirectoryStream(corpora)) {
            for (Path directory : directories) {
                if (!Files.isDirectory(directory)) {
                    continue;
                }
                int count;
                try (var seeds = Files.list(directory)) {
                    count = Math.toIntExact(seeds.count());
                }
                seedCounts.put(directory.getFileName().toString(), count);
            }
        }

        // then
        assertThat(seedCounts).hasSameSizeAs(fuzzerNames).doesNotContainValue(0);
        assertThat(seedCounts.keySet())
                .as("every standalone fuzzer has exactly one corpus directory")
                .containsExactlyElementsOf(fuzzerNames);
    }

    private static Set<String> standaloneFuzzerNames() throws IOException {
        Set<String> fuzzerNames = new TreeSet<>();
        try (var sources = Files.newDirectoryStream(STANDALONE_FUZZERS, "*Fuzzer.java")) {
            for (Path source : sources) {
                fuzzerNames.add(source.getFileName().toString().replace(".java", ""));
            }
        }
        return fuzzerNames;
    }

    // Class files under target/test-classes, for example ch/fmartin/symphony/trello/tracker/X.class.
    private static Set<String> testClassesImportedByStandaloneFuzzers() throws IOException {
        Set<String> testClasses = new HashSet<>();
        try (var sources = Files.newDirectoryStream(STANDALONE_FUZZERS, "*Fuzzer.java")) {
            for (Path source : sources) {
                Matcher projectImport = PROJECT_IMPORT.matcher(Files.readString(source));
                while (projectImport.find()) {
                    testClassOf(projectImport.group(1)).ifPresent(testClasses::add);
                }
            }
        }
        return testClasses;
    }

    // A static import names a member, so drop trailing segments until a test source matches.
    private static Optional<String> testClassOf(String importedName) {
        for (String name = importedName; name.contains("."); name = name.substring(0, name.lastIndexOf('.'))) {
            String classPath = name.replace('.', '/');
            if (Files.isRegularFile(TEST_SOURCES.resolve(classPath + ".java"))) {
                return Optional.of(classPath + ".class");
            }
        }
        return Optional.empty();
    }

    private static Set<String> copiedTestHelpers(String ossFuzzBuild) throws IOException {
        int start = ossFuzzBuild.indexOf("fuzzer_helpers=(\n");
        int end = ossFuzzBuild.indexOf("\n)", start);
        Matcher copy = COPIED_TEST_HELPERS.matcher(ossFuzzBuild.substring(start, end));
        Set<String> helpers = new HashSet<>();
        while (copy.find()) {
            helpers.add("ch/fmartin/symphony/trello/" + copy.group(1) + ".class");
        }
        if (ossFuzzBuild.contains("cp -R \"$fuzzer_class_dir\" \"$OUT/test-classes/ch/fmartin/symphony/trello/\"")) {
            try (var sources = Files.newDirectoryStream(STANDALONE_FUZZERS, "*.java")) {
                for (Path source : sources) {
                    String classPath =
                            TEST_SOURCES.relativize(source).toString().replace('\\', '/');
                    helpers.add(classPath.substring(0, classPath.length() - ".java".length()) + ".class");
                }
            }
        }
        return helpers;
    }

    private static String workflowSource() throws IOException {
        return Files.readString(WORKFLOW);
    }
}
