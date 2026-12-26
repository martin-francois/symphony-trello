package ch.fmartin.symphony.trello.setup;

import static ch.fmartin.symphony.trello.setup.InstallerScriptFixture.run;
import static ch.fmartin.symphony.trello.setup.InstallerScriptFixture.withEnvironment;
import static ch.fmartin.symphony.trello.setup.InstallerScriptFixture.writeExecutable;
import static org.assertj.core.api.Assertions.assertThat;

import ch.fmartin.symphony.trello.setup.InstallerScriptFixture.ProcessResult;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/// Runs the shell blocks of the shipped `push-pr` and `repo-sync` skills against real Git
/// repositories, because these blocks rewrite and force-push branches in users' repositories.
final class CodexSkillGitHistoryTest {
    private static final Path SKILLS_ROOT = Path.of(".codex", "skills");
    private static final Pattern SHELL_BLOCK = Pattern.compile("(?s)```bash\n(.*?)```");
    private static final String AUTHOR_VERIFICATION = "git commit --amend --no-edit --reset-author";
    private static final String MAINTAINER = "maintainer <maintainer@example.invalid>";
    private static final String CONTRIBUTOR = "contributor <contributor@example.invalid>";
    private static final String CODEX = "Codex <codex@openai.com>";
    private static final String FAKE_GH = """
            #!/usr/bin/env bash
            case "$*" in
            "api user --jq .login"*) echo maintainer ;;
            "api user --jq .email"*) echo maintainer@example.invalid ;;
            "api repos/{owner}/{repo}/commits/"*)
              commit="${2##*/commits/}"
              answer="$FAKE_COMMIT_AUTHOR"
              if [ "$commit" != "${commit%/pulls}" ]; then
                commit="${commit%/pulls}"
                answer="$FAKE_PR_AUTHOR"
              fi
              if [ -z "$(git --git-dir="$FAKE_GITHUB" for-each-ref --contains "$commit" 2>/dev/null)" ]; then
                echo "{\\"message\\":\\"No commit found for SHA: $commit\\",\\"status\\":\\"422\\"}"
                exit 1
              fi
              case "$answer" in
              none) ;;
              unavailable) echo 'gh: Bad Gateway (HTTP 502)' >&2; exit 1 ;;
              *) echo "$answer" ;;
              esac
              ;;
            *) echo "unexpected gh call: $*" >&2; exit 64 ;;
            esac
            """;

    @TempDir
    Path tempDir;

    private Path checkout;
    private Map<String, String> environment;

    @BeforeEach
    void createPublishedFeatureBranch() throws Exception {
        Path bin = Files.createDirectory(tempDir.resolve("bin"));
        writeExecutable(bin.resolve("gh"), FAKE_GH);
        Path home = Files.createDirectory(tempDir.resolve("home"));
        environment = Map.of(
                "PATH",
                bin + File.pathSeparator + System.getenv("PATH"),
                "HOME",
                home.toString(),
                "GIT_CONFIG_NOSYSTEM",
                "1",
                "GIT_CONFIG_GLOBAL",
                home.resolve(".gitconfig").toString());
        Path origin = tempDir.resolve("origin.git");
        checkout = tempDir.resolve("checkout");
        git(tempDir, "init", "--quiet", "--bare", "-b", "main", origin.toString());
        cloneInto(origin, checkout);
        commit(checkout, "base", MAINTAINER);
        git(checkout, "push", "--quiet", "-u", "origin", "main");
        git(checkout, "switch", "--quiet", "-c", "feature");
    }

    @Test
    void pushPrLeavesCommitsOfAnotherPersonsPullRequestUnchanged() throws Exception {
        // given
        commit(checkout, "contribution", CONTRIBUTOR);
        commit(checkout, "review fix", CODEX);
        git(checkout, "push", "--quiet", "-u", "origin", "feature");
        String head = head(checkout, "HEAD");

        // when
        ProcessResult result = verifyAuthors("contributor", "");

        // then
        assertThat(result.exitCode()).as(result.output()).isOne();
        assertThat(result.stderr())
                .contains(CONTRIBUTOR + " (GitHub account contributor)", CODEX + " (GitHub account contributor)");
        assertThat(head(checkout, "HEAD")).isEqualTo(head);
    }

    @Test
    void pushPrLeavesCommitsOfAFetchedPullRequestUnchangedOnADifferentlyNamedBranch() throws Exception {
        // given
        commit(checkout, "contribution", CONTRIBUTOR);
        git(checkout, "push", "--quiet", "origin", "HEAD:refs/pull/8/head");
        git(checkout, "switch", "--quiet", "-c", "review-8", "main");
        git(checkout, "fetch", "--quiet", "origin", "refs/pull/8/head");
        git(checkout, "merge", "--quiet", "--ff-only", "FETCH_HEAD");
        String head = head(checkout, "HEAD");

        // when
        ProcessResult result = verifyAuthors("contributor", "contributor");

        // then
        assertThat(result.exitCode()).as(result.output()).isOne();
        assertThat(result.stderr()).contains("belong to another person", head + " " + CONTRIBUTOR);
        assertThat(head(checkout, "HEAD")).isEqualTo(head);
    }

    @Test
    void pushPrLeavesALocallyRebasedCommitOfAnotherPersonUnchanged() throws Exception {
        // given
        commit(checkout, "contribution", CONTRIBUTOR);
        git(checkout, "push", "--quiet", "origin", "HEAD:refs/pull/8/head");
        git(checkout, "switch", "--quiet", "main");
        commit(checkout, "newer base", MAINTAINER);
        git(checkout, "push", "--quiet", "origin", "main");
        git(checkout, "rebase", "--quiet", "main", "feature");
        String head = head(checkout, "HEAD");

        // when
        ProcessResult result = verifyAuthors("contributor", "contributor");

        // then
        assertThat(result.exitCode()).as(result.output()).isOne();
        assertThat(result.stderr()).contains("belong to another person", head + " " + CONTRIBUTOR);
        assertThat(head(checkout, "HEAD")).isEqualTo(head);
    }

    @Test
    void pushPrLeavesAnUnpublishedCommitFromAnotherCloneUnchanged() throws Exception {
        // given
        Path otherCheckout = tempDir.resolve("other");
        cloneInto(tempDir.resolve("origin.git"), otherCheckout);
        git(otherCheckout, "config", "user.name", "contributor");
        git(otherCheckout, "config", "user.email", "contributor@example.invalid");
        commit(otherCheckout, "contribution", CONTRIBUTOR);
        git(checkout, "pull", "--quiet", "--ff-only", otherCheckout.toString(), "main");
        String head = head(checkout, "HEAD");

        // when
        ProcessResult result = verifyAuthors("none", "");

        // then
        assertThat(result.exitCode()).as(result.output()).isOne();
        assertThat(result.stderr()).contains("belong to another person", head + " " + CONTRIBUTOR);
        assertThat(head(checkout, "HEAD")).isEqualTo(head);
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "maintainer"})
    void pushPrLeavesCommitsLinkedToAnotherAccountUnchanged(String pullRequestAuthor) throws Exception {
        // given
        commit(checkout, "contribution", CONTRIBUTOR);
        git(checkout, "push", "--quiet", "-u", "origin", "feature");
        String head = head(checkout, "HEAD");

        // when
        ProcessResult result = verifyAuthors(pullRequestAuthor, "contributor");

        // then
        assertThat(result.exitCode()).as(result.output()).isOne();
        assertThat(result.stderr()).contains("belong to another person", head + " " + CONTRIBUTOR);
        assertThat(head(checkout, "HEAD")).isEqualTo(head);
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "maintainer"})
    void pushPrRewritesGenericAuthorsOnTheTaskBranch(String pullRequestAuthor) throws Exception {
        // given
        commit(checkout, "published by codex", CODEX);
        git(checkout, "push", "--quiet", "-u", "origin", "feature");
        git(checkout, "config", "user.name", "agent");
        git(checkout, "config", "user.email", "agent@example.invalid");
        commit(checkout, "unpublished", "agent <agent@example.invalid>");

        // when
        ProcessResult result = verifyAuthors(pullRequestAuthor, "codex");

        // then
        result.assertSuccess();
        assertThat(git(checkout, "log", "--format=%an <%ae>", "origin/main..feature"))
                .isEqualToIgnoringNewLines(MAINTAINER + MAINTAINER);
    }

    @ParameterizedTest
    @ValueSource(strings = {"pull request", "commit"})
    void pushPrDoesNotRewriteWhenTheOwnerLookupFails(String failingLookup) throws Exception {
        // given
        commit(checkout, "contribution", CONTRIBUTOR);
        git(checkout, "push", "--quiet", "-u", "origin", "feature");
        String head = head(checkout, "HEAD");
        boolean pullRequestLookupFails = failingLookup.equals("pull request");

        // when
        ProcessResult result = verifyAuthors(
                pullRequestLookupFails ? "unavailable" : "maintainer", pullRequestLookupFails ? "" : "unavailable");

        // then
        assertThat(result.exitCode()).as(result.output()).isOne();
        assertThat(result.stderr()).contains("could not look up the owner of the commits");
        assertThat(head(checkout, "HEAD")).isEqualTo(head);
    }

    @Test
    void repoSyncPushRefusesToDropCommitsFetchedAfterTheRewriteStarted() throws Exception {
        // given
        String newerHead = rewriteBranchWhileRemoteAdvances();

        // when
        ProcessResult result = runSkillBlock("repo-sync", "--force-with-lease", Map.of());

        // then
        assertThat(result.exitCode()).as(result.output()).isNotZero();
        assertThat(result.stderr()).contains("remote ref updated since checkout");
        assertThat(remoteHead()).isEqualTo(newerHead);
    }

    @Test
    void pushPrRefusesToDropCommitsFetchedAfterTheRewriteStarted() throws Exception {
        // given
        String newerHead = rewriteBranchWhileRemoteAdvances();

        // when
        ProcessResult result = runSkillBlock(
                "push-pr", "git push --force-with-lease", Map.of("symphony_trello_author_rewrite", "true"));

        // then
        assertThat(result.exitCode()).as(result.output()).isNotZero();
        assertThat(result.stderr()).contains("remote ref updated since checkout");
        assertThat(remoteHead()).isEqualTo(newerHead);
    }

    @Test
    void repoSyncPushesARewriteOfTheCurrentRemoteHead() throws Exception {
        // given
        commit(checkout, "task", MAINTAINER);
        git(checkout, "push", "--quiet", "-u", "origin", "feature");
        git(checkout, "commit", "--quiet", "--amend", "-m", "task, rewritten");

        // when
        ProcessResult result = runSkillBlock("repo-sync", "--force-with-lease", Map.of());

        // then
        result.assertSuccess();
        assertThat(remoteHead()).isEqualTo(head(checkout, "HEAD"));
    }

    /// Another person pushes while the branch is rewritten, and a later fetch moves the
    /// remote-tracking ref, so a plain tracking lease no longer protects the new commit.
    private String rewriteBranchWhileRemoteAdvances() throws Exception {
        commit(checkout, "task", MAINTAINER);
        git(checkout, "push", "--quiet", "-u", "origin", "feature");
        Path otherCheckout = tempDir.resolve("other");
        cloneInto(tempDir.resolve("origin.git"), otherCheckout);
        git(otherCheckout, "switch", "--quiet", "feature");
        commit(otherCheckout, "newer remote work", CONTRIBUTOR);
        git(otherCheckout, "push", "--quiet", "origin", "feature");
        git(checkout, "commit", "--quiet", "--amend", "-m", "task, rewritten");
        git(checkout, "fetch", "--quiet", "origin");
        return head(otherCheckout, "HEAD");
    }

    private ProcessResult verifyAuthors(String pullRequestAuthor, String commitAuthor) throws Exception {
        return runSkillBlock(
                "push-pr",
                AUTHOR_VERIFICATION,
                Map.of(
                        "FAKE_PR_AUTHOR",
                        pullRequestAuthor,
                        "FAKE_COMMIT_AUTHOR",
                        commitAuthor,
                        "FAKE_GITHUB",
                        tempDir.resolve("origin.git").toString()));
    }

    private ProcessResult runSkillBlock(String skill, String marker, Map<String, String> variables) throws Exception {
        return run(
                withEnvironment(environment, variables),
                checkout,
                "bash",
                "-euo",
                "pipefail",
                "-c",
                shellBlock(skill, marker));
    }

    private static String shellBlock(String skill, String marker) throws IOException {
        Matcher blocks =
                SHELL_BLOCK.matcher(Files.readString(SKILLS_ROOT.resolve(skill).resolve("SKILL.md")));
        var matching = new ArrayList<String>();
        while (blocks.find()) {
            if (blocks.group(1).contains(marker)) {
                matching.add(blocks.group(1).stripIndent());
            }
        }
        assertThat(matching)
                .as("shell blocks of %s that contain %s", skill, marker)
                .hasSize(1);
        return matching.getFirst();
    }

    private void cloneInto(Path origin, Path target) throws Exception {
        git(tempDir, "clone", "--quiet", origin.toString(), target.toString());
        git(target, "config", "user.name", "maintainer");
        git(target, "config", "user.email", "maintainer@example.invalid");
    }

    private void commit(Path repository, String subject, String author) throws Exception {
        Files.writeString(repository.resolve(subject + ".txt"), subject);
        git(repository, "add", "--all");
        git(repository, "commit", "--quiet", "--author", author, "-m", subject);
    }

    private String remoteHead() throws Exception {
        return head(tempDir.resolve("origin.git"), "feature");
    }

    private String head(Path repository, String revision) throws Exception {
        return git(repository, "rev-parse", revision).strip();
    }

    private String git(Path directory, String... arguments) throws Exception {
        String[] command = new String[arguments.length + 1];
        command[0] = "git";
        System.arraycopy(arguments, 0, command, 1, arguments.length);
        ProcessResult result = run(environment, directory, command);
        result.assertSuccess();
        return result.stdout();
    }
}
