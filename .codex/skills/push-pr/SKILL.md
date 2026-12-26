---
name: push-pr
description: >
  Push a branch and create or update the matching GitHub pull request. Use when
  publishing work, updating a PR, or preparing a branch for human review.
---

# Push PR

## Goals

- Push the current branch without changing remotes behind the user's back.
- Create a ready-for-review, non-draft PR when none exists, or update the
  existing PR.
- Use a draft PR only when the Trello card explicitly asks for a draft PR.
- Keep PR title and body aligned with the full branch scope.
- Distinguish stale-branch problems from auth or permission problems.

## Preconditions

- `gh` is installed and authenticated for this repository.
- Local verification required by `AGENTS.md` has passed or the blocker is known.

## Steps

1. Inspect the branch and diff:

   ```bash
   branch="$(git branch --show-current)"
   git status --short --branch
   git log --oneline --decorate -5
   ```

2. If the prompt ends with a runtime `Codex Review Before Handoff` section,
   finish that review loop first. Then run the required local checks for the
   change, including CI-equivalent local checks when CI cannot run. Without
   that section, just run the required local checks.
3. Before pushing, verify that commits intended for the PR are authored as the
   authenticated GitHub login:

   ```bash
   if ! github_name="$(gh api user --jq '.login // ""')" || [ -z "$github_name" ]; then
     echo "GitHub identity lookup failed: cannot verify PR commit author login" >&2
     exit 1
   fi
   if ! github_email="$(gh api user --jq '.email // ""')"; then
     echo "GitHub identity lookup failed: cannot verify PR commit author email metadata" >&2
     exit 1
   fi
   if [ -z "$github_email" ]; then
     if ! github_email="$(gh api user/emails --jq '[.[] | select(.email | endswith("@users.noreply.github.com")) | .email][0] // ""' 2>/dev/null)"; then
       echo "GitHub identity lookup failed: gh api user/emails needs the user:email scope; run gh auth refresh -s user:email for this account" >&2
       exit 1
     fi
   fi
   if [ -z "$github_email" ]; then
     echo "GitHub identity lookup failed: configure a public email or accessible GitHub noreply email for this account" >&2
     exit 1
   fi
   github_author="$github_name <$github_email>"
   default_branch="$(git remote show origin | sed -n 's/  HEAD branch: //p')"
   if [ -z "$default_branch" ]; then
     default_branch="$(git symbolic-ref --quiet --short refs/remotes/origin/HEAD 2>/dev/null | sed 's#^origin/##' || true)"
   fi
   if [ -z "$default_branch" ]; then
     echo "Git author verification failed: could not resolve origin default branch" >&2
     exit 1
   fi
   if ! git fetch origin "$default_branch"; then
     echo "Git author verification failed: could not fetch origin/$default_branch" >&2
     exit 1
   fi
   base_ref="origin/$default_branch"
   if ! git rev-parse --verify --quiet "$base_ref" >/dev/null; then
     echo "Git author verification failed: missing $base_ref" >&2
     exit 1
   fi
   if ! merge_base="$(git merge-base HEAD "$base_ref")"; then
     echo "Git author verification failed: could not find a merge base with $base_ref" >&2
     exit 1
   fi
   git log --format='%H %an <%ae>' "$merge_base"..HEAD
   symphony_trello_author_rewrite=false
   wrong_authors="$(
     git log --format='%H%x09%an <%ae>' "$merge_base"..HEAD |
       while IFS="$(printf '\t')" read -r commit author; do
         if [ "$author" != "$github_author" ]; then
           printf '%s %s\n' "$commit" "$author"
         fi
       done
   )"
   if [ -n "$wrong_authors" ]; then
     current_branch="$(git branch --show-current)"
     if [ -z "$current_branch" ] || [ "$current_branch" = "$default_branch" ]; then
       printf 'Git author verification failed: expected PR commits authored as %s\n%s\n' "$github_author" "$wrong_authors" >&2
       echo "Refusing to rewrite author metadata on the default branch or an unnamed branch" >&2
       exit 1
     fi
     # Ask GitHub about each commit. Local branch names and remote-tracking refs don't show that a
     # branch started from a fetched pull request.
     if ! outside_commits="$(
       printf '%s\n' "$wrong_authors" |
         while read -r commit author; do
           commit_path="repos/{owner}/{repo}/commits/$commit"
           if ! owners="$(gh api "$commit_path" --jq '.author.login // ""' 2>/dev/null)"; then
             # On a failure, gh prints GitHub's answer.
             case "$owners" in
             (*"No commit found for SHA"*) ;;
             (*) exit 1 ;;
             esac
             # Nobody pushed this commit, so GitHub can't name its owner. It is this checkout's own
             # commit when the reflog shows that it was committed here, and when its author is also
             # its committer. A rebase or cherry-pick keeps the original author.
             case "$author" in
             (*" <codex@openai.com>") continue ;;
             (*) ;;
             esac
             if [ "$author" != "$(git show -s --format='%cn <%ce>' "$commit")" ] ||
               ! git reflog show --format='%H %gs' HEAD | grep "^$commit commit" >/dev/null; then
               printf '%s %s (not created in this checkout)\n' "$commit" "$author"
             fi
             continue
           fi
           # GitHub links codex@openai.com to an account, but it is Codex's generic identity, not a person.
           case "$author" in
           (*" <codex@openai.com>") owners="" ;;
           esac
           pr_authors="$(gh api "$commit_path/pulls" --jq '.[] | .user.login // "ghost"')" || exit 1
           for owner in $owners $pr_authors; do
             if [ "$owner" != "$github_name" ]; then
               printf '%s %s (GitHub account %s)\n' "$commit" "$author" "$owner"
               break
             fi
           done
         done
     )"; then
       echo "Git author verification failed: could not look up the owner of the commits on GitHub" >&2
       exit 1
     fi
     if [ -n "$outside_commits" ]; then
       printf 'Refusing to rewrite commit authors: these commits or their pull request belong to another person\n%s\n' "$outside_commits" >&2
       exit 1
     fi
     printf 'Git author verification will rewrite PR branch commits to %s\n%s\n' "$github_author" "$wrong_authors" >&2
     export GIT_AUTHOR_NAME="$github_name"
     export GIT_AUTHOR_EMAIL="$github_email"
     export GIT_COMMITTER_NAME="$github_name"
     export GIT_COMMITTER_EMAIL="$github_email"
     if ! git rebase --exec 'git commit --amend --no-edit --reset-author' "$merge_base"; then
       echo "Git author verification failed: could not rewrite PR commit authors" >&2
       exit 1
     fi
     unset GIT_AUTHOR_NAME GIT_AUTHOR_EMAIL GIT_COMMITTER_NAME GIT_COMMITTER_EMAIL
     wrong_authors="$(
       git log --format='%H%x09%an <%ae>' "$merge_base"..HEAD |
         while IFS="$(printf '\t')" read -r commit author; do
           if [ "$author" != "$github_author" ]; then
             printf '%s %s\n' "$commit" "$author"
           fi
         done
     )"
     if [ -n "$wrong_authors" ]; then
       printf 'Git author verification failed after rewrite: expected PR commits authored as %s\n%s\n' "$github_author" "$wrong_authors" >&2
       exit 1
     fi
     symphony_trello_author_rewrite=true
   fi
   ```

   This generated workflow explicitly allows a narrow author-only rewrite of the
   current non-default PR branch when the PR range contains wrong-author commits,
   because a card must not reach Human Review with a PR authored as a generic
   Codex identity. Another person stays the author of their commits. Never
   rewrite authors on a pull request that someone else opened, or on a commit
   that GitHub links to another account, or on an unpublished commit that this checkout
   did not create. Do not rewrite the default branch, an
   unnamed branch, or a branch that contains unrelated human-owned work either.
   In each of these cases, stop, do not push, and report the exact commits.
4. Push normally:

   ```bash
   if [ "${symphony_trello_author_rewrite:-false}" = true ]; then
     git push --force-with-lease --force-if-includes -u origin HEAD
   else
     git push -u origin HEAD
   fi
   ```

5. If push is rejected because the branch is stale, use `repo-sync`. If the
   sync changed the candidate, for example through conflict resolution, and
   the prompt has a `Codex Review Before Handoff` section, review that change
   as the section describes. Then rerun checks and push again. Use
   `--force-with-lease --force-if-includes` only after a deliberate history
   rewrite. If Git rejects that push with `remote ref updated since checkout`,
   follow the rejected-push rule in step 9 of `repo-sync`.
6. If push fails because of auth, permissions, or branch protection, surface the
   exact failure. Do not rewrite remotes or switch protocols as a workaround.
7. Create or update the PR:

   ```bash
   gh pr view --json number,state,title,url,isDraft
   ```

   - If there is no open PR, create a ready-for-review PR. Do not pass
     `--draft` unless the Trello card explicitly asks for a draft PR.
   - If the branch is tied to a closed or merged PR, create a new branch or ask
     for the intended publishing path.
   - If an existing PR is draft and the card did not ask for draft, mark it
     ready for review before handoff, for example with `gh pr ready`.
   - Reconsider the title and body on every update.
8. Build the PR body from the target repository's pull request template when
   one is available:

   - Inspect the repository's default/base template source, matching how GitHub
     creates PRs; do not rely on templates that only exist on the unmerged task
     branch.
   - Inspect supported single-template locations under `.github/`, the
     repository root, and `docs/`. Match `pull_request_template` filenames
     case-insensitively with supported `.md` or `.txt` extensions, and use the
     selected single-file template from that documented location precedence.
   - If no single-file template is selected, inspect `PULL_REQUEST_TEMPLATE/`
     directories under `.github/`, the repository root, and `docs/`.
   - If exactly one directory template candidate exists across those supported
     directories, use it.
   - If multiple directory template candidates exist, use one only when the
     Trello card, repository docs, or repository instructions unambiguously name
     the intended template. If the choice is still ambiguous, stop and surface a
     blocker instead of creating a PR with the wrong template.
   - Preserve required headings, checklists, and prompts. Fill sections with
     concrete task details, implementation summary, validation, caveats, and
     linked Trello/GitHub context. Remove placeholders only after replacing them
     with real content.
   - If no template exists, use the normal generated PR body.
9. Include validation evidence and any known limitations.
10. Return the PR URL. When writing it into Trello-visible text, put it on its
    own line as `PR: <https://github.com/owner/repo/pull/123>` so trailing
    punctuation cannot be absorbed into the link.

## Branch-Only Handoff

Use this section when the workflow's Pull Request Handoff Mode selects
`branch_only` and the current branch has no pull request. If a pull request
already exists, follow the normal workflow, including its metadata and
ready-for-review updates.

Complete the branch inspection, local checks, and author verification above.
Before executing any push, write the proposed PR title and description to
`PR.md` in the root of the task checkout, or to the first unused name of
`PR-2.md`, `PR-3.md`, and so on when `PR.md` already exists and an earlier
branch-only handoff of this card did not create it:

```markdown
# Proposed PR title

Proposed PR description, built from the repository PR template as in step 8.
```

Keep that file untracked. Add its name to the local exclude file and stage
only explicit paths. Set `proposal_file` to the name you actually used:

```bash
proposal_file="${proposal_file:-PR.md}"
exclude_file="$(git rev-parse --git-path info/exclude)"
grep -qFx "/$proposal_file" "$exclude_file" 2>/dev/null ||
  printf '%s\n' "/$proposal_file" >> "$exclude_file"
if git diff --cached --name-only | grep -qFx "$proposal_file" ||
  git log --name-only --format= "origin/$default_branch..HEAD" | grep -qFx "$proposal_file"; then
  echo "$proposal_file is staged or committed; remove it from the index and history before pushing" >&2
  exit 1
fi
```

After the file passes these checks, run the Push normally step and follow the
push-failure handling above. Stop without creating a pull request.

## Creating A PR From A Proposed Description

When a later run creates the pull request for a branch that went through a
branch-only handoff:

1. Read the proposed description file's first `# ` heading as the PR title.
2. Copy the description after that heading and its blank separator line into a
   body-only temporary file outside the checkout. Reconcile that body with the
   repository PR template from step 8.
3. Create the PR using the extracted title and `--body-file` with the temporary
   file. The body contains the description without the proposal's title heading.
4. Read the created metadata with `gh pr view --json title,body`. Compare both
   fields with the intended title and reconciled description. Correct any mismatch
   before recording the PR link or handing off the card.
5. Remove the temporary body file after verification. Keep the original proposal
   file untracked after the PR exists.

## Stop Conditions

- The working tree has uncommitted unrelated changes.
- Required checks have not run and there is no clear reason to publish anyway.
- The prompt has a `Codex Review Before Handoff` section and its review loop
  has not run for the current candidate.
- PR metadata would be misleading or incomplete.
- The branch contains wrong-author commits and rewriting them would be unsafe
  because the branch is the default branch, unnamed, or contains unrelated
  human-owned work, or because the pull request or the commits belong to
  another person.
