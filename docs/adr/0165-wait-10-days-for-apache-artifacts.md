---
status: accepted
date: 2026-12-18
decision-makers: [François Martin, Claude]
consulted:
  - "[ADR 0008](0008-renovate-and-github-actions-hardening.md)"
  - "[Renovate minimum release age](https://docs.renovatebot.com/key-concepts/minimum-release-age/)"
  - "[Renovate maven datasource release timestamp](https://github.com/renovatebot/renovate/blob/45.43.2/lib/modules/datasource/maven/index.ts#L263)"
  - "[Maven Surefire 3.7.0 vote thread](https://lists.apache.org/thread/bthj5bd7onn6psxb88kb4qboty35bclg)"
  - "[Maven Surefire 3.7.0 vote result](https://lists.apache.org/thread/h8jcmwkd5zxolmzrlcbr8r6w2f6wj0xr)"
informed: [Future maintainers, Contributors]
---

# Wait 10 Days For Apache Artifacts

## Context and Problem Statement

[ADR 0008](0008-renovate-and-github-actions-hardening.md) gives every ordinary dependency update a
seven-day cooldown. Renovate measures it from the release timestamp of the datasource. For the maven
datasource that timestamp is the `Last-Modified` header of the release's POM on Maven Central.

Apache projects upload a release to Apache's staging repository, hold a release vote that normally
runs at least 72 hours, and only then publish the staged files to Maven Central. Central keeps the time of the staging
upload. Renovate therefore dates an Apache release before its vote, and the seven days run out about
four days after the release.

Maven Surefire 3.7.0, measured on 2026-12-18:

| Event | Time (UTC) |
|---|---|
| POM `Last-Modified` on Maven Central, the date Renovate uses | 2026-12-10 01:17:46 |
| Release vote opened on the Maven dev list | 2026-12-10 07:42:45 |
| Vote result posted: passed | 2026-12-13 09:36:23 |
| `maven-metadata.xml` on Maven Central updated | 2026-12-13 09:48:29 |
| Renovate opened [GitHub PR #79 in outlook-to-imap](https://github.com/martinfrancois/outlook-to-imap/pull/79) for it | 2026-12-17 02:06:57 |

The release existed for 3 days and 16 hours when Renovate offered it. How should the cooldown apply
to Apache artifacts?

## Decision Drivers

* An Apache release must wait about as long after its real release as every other dependency.
* Dependencies whose timestamps are accurate keep the seven-day cooldown.
* Security fixes keep skipping the cooldown, as ADR 0008 requires.
* No package rule may shorten or remove the cooldown.

## Considered Options

* A package rule that gives Apache artifacts a 10-day wait.
* Keep seven days for every dependency.
* Raise the global cooldown to 10 days.
* A custom datasource that dates Apache releases by their vote result.

## Decision Outcome

Chosen option: "A package rule that gives Apache artifacts a 10-day wait", because martinfrancois
decided on 2026-12-18 that Apache Maven artifacts wait 10 days and everything else stays at seven.
Ten days minus a vote that normally runs at least three days leaves about seven days after the
release.

A package rule at the end of `renovate.json` matches `matchDatasources: ["maven"]` and
`matchPackageNames: ["org.apache.**"]` and sets `minimumReleaseAge: "10 days"`. Gradle builds also
use the maven datasource, so the rule needs no Gradle variant. Every Apache artifact this repository
declares has an `org.apache` group: the Maven plugins, `org.apache.maven:apache-maven` and
`org.apache.maven.wrapper:maven-wrapper`. Apache groups outside `org.apache`, such as
`commons-io:commons-io`, are not declared here and are not listed. A change that adds one extends the
rule and the test together.

`vulnerabilityAlerts` still sets `minimumReleaseAge` to null. Renovate copies `vulnerabilityAlerts`
into the `force` block of each rule it builds from a GitHub or OSV alert, and `force` overrides every
package rule, so a security fix for an Apache artifact skips the 10 days too.

### Consequences

* Good, because an Apache update now reaches a pull request about seven days after its vote passed.
* Good, because no other dependency waits longer.
* Good, because security fixes are unaffected.
* Bad, because the rule matches by group name. An Apache project that publishes under another group
  keeps seven days until someone adds its group.
* Bad, because a release whose vote took more than three days still gets less than seven days after
  the vote. Apache also allows shorter, expedited votes, which leave more than seven days.
* Neutral, because the repository now has two release-age values, and the tests must name the one
  allowed package rule.

### Confirmation

This decision remains implemented when:

* the script test `Apache artifacts wait longer than the global cooldown, because Renovate dates them
  before the release vote` passes, which requires exactly one package rule with these settings, a
  wait longer than the global one, and `vulnerabilityAlerts.minimumReleaseAge` null;
* the script tests `Renovate enforces the repository-wide seven-day dependency cooldown` and
  `Nothing quietly exempts a package from the seven-day cooldown` pass, which reject
  `minimumReleaseAge` in any other package rule; and
* a Renovate dry run lists an Apache update between 7 and 10 days old as pending while a
  non-Apache update of the same age is offered. On 2026-12-18, Renovate 45.43.2 with
  `dryRun=lookup` held `maven-surefire-plugin` and `maven-failsafe-plugin` 3.7.0, 8 days old, and
  offered `org.apache.maven:apache-maven` 3.10.3, 11 days old. The same run offered the non-Apache
  updates `semgrep/semgrep` 1.189.0, 9 days old, and `hyperframes` 0.10.35, 7 days old.

## Pros and Cons of the Options

### A Package Rule That Gives Apache Artifacts A 10-Day Wait

One package rule sets `minimumReleaseAge: "10 days"` for `org.apache.**` on the maven datasource.
The global seven days stay in place for everything else.

* Good, because it corrects only the timestamps that are known to be early.
* Good, because the rule is one entry that a reader can find next to the global setting.
* Bad, because the tests can no longer say that no package rule sets `minimumReleaseAge`.

### Keep Seven Days For Every Dependency

Leave `renovate.json` unchanged.

* Good, because there is one release-age value.
* Bad, because Apache releases get about four days of observation after their real release, not
  seven.

### Raise The Global Cooldown To 10 Days

Set the repository-level `minimumReleaseAge` to 10 days, and the pnpm cooldown to match.

* Good, because there is still one release-age value.
* Bad, because every other dependency waits three more days for no reason.
* Bad, because martinfrancois decided that everything else stays at seven days.

### A Custom Datasource That Dates Apache Releases By Their Vote Result

A custom datasource would read the vote result date and give it to Renovate as the release
timestamp.

* Good, because the timestamp would be the real release date.
* Bad, because vote results live on mailing lists with no feed that maps an artifact version to a
  vote.
* Bad, because the `Last-Modified` time of `maven-metadata.xml` changes with each new version, so it
  dates only the newest release of an artifact.
* Bad, because a custom datasource for every Apache artifact is much more code than one rule.

## More Information

martinfrancois uses the same rule settings for the same reason in his other repositories that build
with Maven or Gradle. A change to the reasoning belongs in all of them.
