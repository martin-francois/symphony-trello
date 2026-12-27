# Usage reporting maintainer runbook

This page is for the maintainer who owns the PostHog project that receives installation telemetry.
Users do not need it; their controls are in [docs/telemetry-privacy.md](telemetry-privacy.md). The
dashboard queries are in [docs/telemetry-dashboard.md](telemetry-dashboard.md).

Every checklist item below is either done with evidence, open, or unknown. Do not tick an item
without the named evidence.

## Provider setup

PostHog EU, in the maintainer's organization. The two projects, their privacy settings, the
disabled GeoIP transformation, the dashboard, and its insights are defined as code under
`infra/posthog/` and applied with OpenTofu; [docs/posthog-infrastructure.md](posthog-infrastructure.md)
is the operating guide and [ADR 0080](adr/0080-posthog-infrastructure-as-code.md) the decision.
Change the definition first, apply, and read back with `scripts/posthog-infra verify`; do not
change these projects in the PostHog UI. The projects are separate from the maintainer's website
project so that no analytics query joins installation IDs with website visitors; that separation
is a configuration the organization's administrator could undo, not a technical impossibility.

Current deployment, rebuilt from the definition on 2026-09-22 (the projects created by hand that
morning, ids 280816 and 280817, were retired the same day and are pending deletion):

| Role | Project | Id | Dashboard | Purpose |
| --- | --- | --- | --- | --- |
| production | Symphony for Trello | 281084 | 967446 | Reports from installed copies; its token is in the release secret |
| test | Symphony for Trello (test) | 281083 | 967445 | Synthetic events for the fixture check and the erasure harness |

What the definition enforces on both projects, read back by the report on that day (outcome
verified; the retention fields are advisory and unknown because the API returns none for these
projects): client IP discarding on; the GeoIP transformation present and disabled; cookieless
hashing off; session replay, performance, exception, web-vitals, heatmap, and survey capture off;
autocapture, console-log capture, and dead-click capture off; no destinations, batch exports, or
public sharing on any dashboard or insight; timezone UTC. The capture toggles govern what the
PostHog SDKs send and what the project expects; they do not make the ingestion endpoint reject an
arbitrary event posted with the public token, which is why the application sends one custom event
and the dashboard queries filter on it.

Shared organization controls the definition does not own, read on 2026-09-22 and reported by
`verify` as informational: `is_ai_training_opted_in` is false (the organization is not opted in
to model training), `is_ai_data_processing_approved` is true (PostHog's AI features may process
data), and `allow_publicly_shared_resources` is true (sharing stays off per dashboard). They apply
to every project in the organization, including `fmartin.ch`, so a change there is an
organization decision, not a Symphony one.

## Release prerequisites

- [x] Activation: the production project's public token (Project settings, "Project API key",
      starts with `phc_`) is stored as the GitHub repository secret `POSTHOG_PROJECT_TOKEN`, set on
      2026-09-22 from project 281084 by `scripts/posthog-infra release-token` after the rebuild
      (an earlier value from the retired project 280816 was replaced). The release workflow passes it to
      `scripts/package-release-assets.sh` as `SYMPHONY_TRELLO_POSTHOG_PROJECT_TOKEN`, which writes it
      into the `posthog.project-token` key of `src/main/resources/symphony-trello-telemetry.properties`
      only while packaging the release
      archives and verifies the packaged application carries it. The repository keeps the value
      `<unset>`, so source checkouts, tests, CI, and development builds never send. The token is
      public by design: it can only add events. Never put a personal API key or the project's secret
      key in the secret. Removing the secret ships releases that never send.
- [ ] The release that ships the token is the first release that reports. Its release notes must
      state that usage reporting is on by default and how to turn it off; the README and the first
      setup run after the update show the notice.
- [x] Data processing agreement: PostHog's DPA is self-serve from the organization's legal page
      (`app.posthog.com/legal` in PostHog's documentation; use the `eu.posthog.com` equivalent for
      this organization). The maintainer signed it on 2026-10-05 as a private person, in the plain
      format; PostHog countersigns the generated document and PandaDoc delivers the signed copy by
      email. Keep that copy outside the repository.
- [x] Subprocessors and transfers: read `https://posthog.com/subprocessors` for the EU data center
      and note the date read. Read on 2026-10-05 (page dated June 12, 2026): the core list names
      Amazon Web Services (storage, Germany for EU Cloud), Wiz (vulnerability detection, Germany and
      France), PlanetScale (database monitoring, Germany for EU Cloud), Modal Labs (isolated code
      execution, Germany for EU Cloud), and Cloudflare (reverse proxy and edge network, worldwide
      for data in transit). A second list applies only with AI features enabled, which this
      organization keeps off. The DPA references the EU-US, UK, and Swiss-US Data Privacy Framework
      and Standard Contractual Clauses for transfers; confirm that covers the maintainer's Swiss
      obligations. Reading on 2026-10-05, without legal advice: the EU Cloud stores the data in
      Germany, which Switzerland lists as a state with adequate data protection, and the signed DPA
      supplies the framework and clauses for any access from the United States. The maintainer
      confirmed this reading on the same day.
- [x] Product and model development opt-out: PostHog's privacy policy states customer content may be
      used for product and model development unless the customer opts out through the service
      settings, and the DPA states no third party may use it to train AI models. The control is the
      organization field `is_ai_training_opted_in`, read as false on 2026-09-22 (not opted in);
      `verify` reports it. It is an organization-wide setting; keep it false.
- [x] Collection basis review: the design is opt-out with a notice and a five-minute first-worker
      grace period. That is a product decision, not a legal finding. Whether Swiss, EU, or other
      rules on device access and consent apply to this globally published tool has not been settled.
      Decision on 2026-10-05: the maintainer, a private person, accepts opt-out with a notice. The
      reasons are that a report carries a random installation ID and counters, PostHog discards the
      source address, any user can disable reporting and request erasure, and opt-in would leave
      too few reports to be useful. No legal advice was obtained.
- [ ] Dashboard access: only the maintainer's account has access to the organization. Keep it that
      way, or restrict the project with PostHog's access control if more members join.
- [x] Retention: the API returned no `event_retention_months` or `events_retention_enforced`
      value for either project on 2026-09-22 (the verification report marks them UNKNOWN), so the
      effective retention window is unknown. Read both fields again from
      `GET /api/projects/281084/` before release and record them here with the date. `verify`
      read both projects again on 2026-10-05 and both fields were still absent. The published
      source is `https://posthog.com/pricing`, read on 2026-10-05: one year of data retention on the
      free plan, seven years on pay-as-you-go, which this organization uses, and data older than the
      period "may be permanently deleted". The privacy page states the seven years; update it if
      the plan changes. PostHog documents that a retention window hides events from
      queries; it is not evidence of physical deletion of events, profiles, backups, or
      infrastructure logs. The privacy page promises analysis of at most one year of detailed
      events, not a deletion deadline.
- [ ] Person profiles: reports set `$process_person_profile: true` so each installation ID has a
      minimal profile. Confirm in the test project that no profile property other than the ID
      appears, and document the profile lifetime separately from the event window. Read on
      2026-10-05: all 11 profiles in the test project carried exactly one property,
      `$creator_event_uuid`, which PostHog sets itself. The profile lifetime is still undocumented.
      Status: open.
- [x] Wire check in the test project only: `scripts/posthog-infra fixture` sends the documented
      synthetic installations to the test project through the documented event shape and checks
      every panel; it passed on the rebuilt test project (id 281083) on 2026-09-22, and again on
      2026-10-05 after the panel queries that count an installation once across reporting periods
      were applied to both projects. The erasure
      harness (see [docs/telemetry-erasure-verification.md](telemetry-erasure-verification.md))
      sends heartbeats through the application's own serializer and client with that project's
      token; a read-only query of one of its stored events on the same day showed exactly the
      documented properties plus `$geoip_disable`, with `$process_person_profile` consumed at
      ingestion and no `$ip` or `$geoip_*` property added. Repeat both after a schema change.
      Never send synthetic events to the production project.
- [ ] Quota: the organization is on the pay-as-you-go tier with the free monthly allowance of one
      million events. One report per installation per day is far below that, but check "Billing"
      for dropped or quota-limited events before reading any decline in activity as real. A
      quota-limited report is answered with HTTP 200 and is not retried.

## Interpreting the dashboard

- Read the rules at the top of [docs/telemetry-dashboard.md](telemetry-dashboard.md) before drawing
  conclusions. Counts are reporting installations, not people or downloads.
- A drop in active installations can mean a PostHog ingestion problem, a quota limit, a broken
  release, or a firewall change as well as lost users. Check ingestion and quota first.
- Installations that predate telemetry register when they first report, so the first weeks after
  release show a registration spike that is not new adoption.

## Erasure requests

This manual procedure covers installations without automatic erasure: legacy installations
without an ownership credential, releases without the erasure configuration, and refused
automatic erasures. The user-facing side is three steps: run `symphony-trello telemetry disable`,
send the installation and analytics IDs from `symphony-trello telemetry status` through the
private "Report a vulnerability" advisory form (private vulnerability reporting is
enabled on the repository; verified through the GitHub API on 2026-09-22), and wait for the
confirmation. GitHub has no private direct messages, so do not point users anywhere else. The user
has no local step after that: no reset command, no ID rotation, no file edit, no reinstallation.
Never tell a user to delete `telemetry.json` or the state directory; an absent file initializes as
enabled and the next worker start registers a new ID after the grace period.

Five identifiers take part, and they are not interchangeable:

- the installation ID, a UUID from `telemetry.json`;
- the analytics ID, which the application sends as `distinct_id`. A legacy installation sends its
  plain installation UUID. An installation with an ownership credential sends
  `<installation uuid>.<period uuid>`, and each completed automatic erasure starts a new period,
  so one installation can have several analytics IDs over time;
- each report carries its own event UUID (`uuid` in the body);
- PostHog gives the profile a numeric `id` and a profile `uuid` of its own, both returned by the
  person API;
- the deletion status is keyed by that profile `uuid`, not by the analytics ID.

The steps below were executed against the test project with the harness described in
[docs/telemetry-erasure-verification.md](telemetry-erasure-verification.md); steps 1 to 4 were
verified there on 2026-09-22 and steps 5 and 6 on 2026-10-05, after PostHog had processed the
deletion.
Replace `<analytics id>` with one analytics ID from step 1 and keep `$POSTHOG_PERSONAL_API_KEY`
in the maintainer's shell only; the key needs `person:read`, `person:write`, and `query:read`.

1. Confirm the request contains an installation ID or analytics ID and nothing else that
   identifies a person. An analytics ID is either one UUID or two UUIDs joined by a dot; the part
   before the dot is the installation ID. Do not ask for more identifying data. Find every
   analytics ID of the installation with this query (see step 6 for how to run it), and repeat
   steps 2 to 6 for each returned `distinct_id`:

   ```sql
   SELECT DISTINCT distinct_id
   FROM events
   WHERE event = 'installation_heartbeat'
     AND (distinct_id = '<installation uuid>' OR distinct_id LIKE '<installation uuid>.%')
   ```

   PostHog returns at most 100 rows when a query has no `LIMIT`. If you get 100 rows, add
   `LIMIT 50000`, the most PostHog returns, and run the query again. If you get 50,000 rows, the list
   may be incomplete, so do not confirm the erasure.

   The query finds only periods with retained events. Always include the analytics ID the user
   sent, even when the query does not return it. Ask the user to confirm that reporting is disabled
   on that installation. Disabling discards any report that was pending locally, but a report that
   was already on the wire when the user disabled can still arrive, and PostHog deletes only events
   captured before the deletion request. If the user disabled the same day, wait a day before step
   3, and treat any event received after the request as a separate deletion.
2. Find the profile and check that it is mapped to this analytics ID only:

   ```bash
   curl -sS -H "Authorization: Bearer $POSTHOG_PERSONAL_API_KEY" \
     "https://eu.posthog.com/api/projects/281084/persons/?distinct_id=<analytics id>"
   ```

   Expect one result whose `distinct_ids` is exactly `["<analytics id>"]`. If the profile holds any
   other ID, stop and follow [Refused automatic erasure](#refused-automatic-erasure). Record the
   profile `uuid` and the time of this lookup privately before going on: the deletion status in step
   5 is keyed by that `uuid`, and the request time is what tells this deletion's status row apart
   from an older one on the same profile. An empty result means no profile exists now, which does
   not mean the events are gone. `bulk_delete` queues event deletion only for the persons it finds
   (`persons_found`), so with no profile there is no verified self-service way to delete the
   remaining events; skip to step 6 to measure what remains, then follow "When the profile is
   already gone" below.
3. Delete the profile together with its events:

   ```bash
   curl -sS -X POST -H "Authorization: Bearer $POSTHOG_PERSONAL_API_KEY" \
     -H "Content-Type: application/json" \
     -d '{"distinct_ids": ["<analytics id>"], "delete_events": true}' \
     "https://eu.posthog.com/api/projects/281084/persons/bulk_delete/"
   ```

   Read the body, not only the 202: `persons_found` 1, `persons_queued_for_deletion` 1,
   `events_queued_for_deletion` true, `deletion_errors` empty. `persons_deleted` is 0 because the
   deletion is queued. An entry in `deletion_errors` means the person was not deleted; repeat the
   request for it. A repeated request for an already queued deletion is safe; PostHog does not
   queue it twice.
4. Confirm the profile is gone by repeating step 2 and expecting no result. This happens within
   minutes and proves nothing about the events.
5. Wait for the event deletion. PostHog batches it; its documentation says at weekends, its source
   at 05:00 UTC on Sundays. Check with the profile `uuid` from step 2:

   ```bash
   curl -sS -H "Authorization: Bearer $POSTHOG_PERSONAL_API_KEY" \
     "https://eu.posthog.com/api/projects/281084/persons/deletion_status/?status=all&person_uuid=<profile uuid>"
   ```

   Expect a row for that `person_uuid` with `status` `completed`, a non-empty `delete_verified_at`
   timestamp, and a `created_at` no earlier than your step 3 request; that row is the evidence,
   and its timestamp goes into the confirmation. A `pending` row means wait. An older `completed`
   row on the same profile belongs to an earlier deletion and proves nothing about this one. No
   row at all is inaccessible or incomplete evidence, not proof that nothing was queued: check
   that the key has `person:read`, that the listing was not paginated past the row, and that step
   3's response reported `persons_queued_for_deletion` 1; if it did, wait and query again, and if
   the row never appears, treat the case as unresolved below.
6. Verify the events independently of the status row. Run this in the project (SQL insight, or the
   query API with `"refresh": "force_blocking"` so a cached answer cannot mislead) over all events
   retained by the project and expect zero:

   ```sql
   SELECT count() AS remaining_events
   FROM events
   WHERE event = 'installation_heartbeat'
     AND distinct_id = '<analytics id>'
   ```

   Do not filter by person: after step 4 the events still exist for days, still carry the deleted
   profile's UUID, and a person-based filter would hide them. Between steps 4 and 6 the events are
   queryable by `distinct_id` and nothing else about them has changed.
7. Confirm to the user only when step 5 shows `completed` and step 6 returns zero for every
   analytics ID from step 1. Template:

   > The PostHog person profiles for analytics IDs `<analytics ids>` and every
   > `installation_heartbeat` event stored under them were deleted. PostHog verified the event
   > deletion on `<delete_verified_at>`, and a query over all retained events returns no
   > event for those IDs as of `<date>`. This covers the analytics data the maintainer controls;
   > PostHog's own backups and infrastructure logs expire on PostHog's schedules, which the
   > maintainer cannot shorten. Reporting on your installation stays off until you run
   > `symphony-trello telemetry enable`.

When the profile is already gone but step 6 still returns events, or step 5 never shows a row for
a deletion that step 3 reported as queued, the case is unresolved: no supported call has been
verified to delete events that no longer belong to a findable person, and repeating `bulk_delete`
by analytics ID finds nothing to queue. Do not loop on it. Keep the step 2 profile `uuid`, the
step 3 response, and the request time privately, tell the user what remains and that it is being
escalated, and open a PostHog support request with the project id, the analytics ID, the
profile `uuid` if known, and the request time, asking for deletion of the remaining events and a
confirmation. Confirm to the user only after step 6 returns zero. The harness in
[docs/telemetry-erasure-verification.md](telemetry-erasure-verification.md) records the same
identifiers for its synthetic subjects so its own cleanup can be handed over the same way.

Keep the personal API key on the maintainer's machine only. It is never part of the application,
the repository, or the CI configuration.

### Refused automatic erasure

The native service refuses an automatic erasure when the PostHog profile bound to the operation
holds any ID other than the period's analytics ID, or when another profile now holds that ID.
`symphony-trello telemetry erase-status` then reports the refusal and exits with an error.
Reporting stays off until the user runs `symphony-trello telemetry enable`, which starts a new
reporting period under a new analytics ID. The refused period's data is not deleted by that; it
waits for this procedure. Tell the user this plainly.

The user sends the installation and analytics IDs from `symphony-trello telemetry status`
through the private form described above. Then:

1. Run step 2 for the analytics ID. Record the profile `uuid` and every ID on the profile.
2. Investigate how the other IDs reached the profile. The merge filter drops identity-changing
   events, so a merge means the filter failed or an event reached PostHog another way.
3. Delete with steps 3 to 7 only when every ID on the profile belongs to the requesting
   installation. `bulk_delete` removes the whole profile and the events of every merged ID.
   Otherwise, escalate to PostHog support as in the unresolved case above, and ask for deletion of
   this analytics ID's events only.
4. After the case is resolved, archive the refused status flag. Its private name ends with the
   bound profile `uuid`.

### Incomplete automatic erasure

The native service reports an automatic erasure as incomplete when PostHog's deletion record for
the bound profile reads `completed` with a `delete_verified_at` timestamp, the profile is gone,
and a fresh uncached count still finds an event under the period's analytics ID or the profile
`uuid`. PostHog marks a request verified without proving the rows are gone, and a verified request
cannot be queued again, see
[PostHog issue 126750](https://github.com/PostHog/posthog/issues/126750). The test project produced
one such case, verified on 2026-10-09 with its event still readable on 2026-10-31.
`symphony-trello telemetry erase-status` tells the user that the erasure is still being processed
and that the remaining data is deleted within 30 days of the request; it does not claim
completion and does not involve the user. Reporting stays off until the user runs
`symphony-trello telemetry enable`, which starts a new period under a new analytics ID. The
maintainer learns of the case from monitoring, not from the user: the status flag stays, and
`scripts/posthog-infra erasure-flags` reports it as `incomplete` with the bound profile `uuid`
until the flag is archived. Then:

1. Run step 6 with the profile `uuid` from the flag's private name, substituting
   `person_id = '<profile uuid>'` for the analytics ID condition, to measure what remains. Step 2
   returns no profile, because the service removed it once PostHog had queued the event deletion.
2. Ask PostHog support to delete the remaining events of that person, citing
   [PostHog issue 126750](https://github.com/PostHog/posthog/issues/126750), with the project id,
   the profile `uuid` and the request time. `bulk_delete` finds no person to queue for an ID
   without a profile, and the verified deletion record blocks a second request, so there is no
   self-service call for this; an automated removal is a later decision, not something to add now.
3. Archive the incomplete status flag only after step 6 returns zero. Archiving is what clears the
   result: the service never recomputes an incomplete flag, whatever a later request reads. The 30
   days promised to the user run from the erasure request, so open the support request as soon as
   the flag appears.

## Re-enabling after an erasure

The application never rotates or deletes an installation ID. What
`symphony-trello telemetry enable` does to the analytics ID depends on how the data was erased:

- After a completed automatic erasure, an installation with an ownership credential starts a new
  reporting period. Its next reports use `<installation uuid>.<new period uuid>`, and the erased
  analytics ID is never used again. Ordinary disable and enable keep the current period.
- After a manual erasure, the analytics ID does not change. A legacy installation keeps its plain
  UUID, so its next reports reuse the erased ID.

In both cases the next reports carry the same registration date and the counters frozen at the
time of disabling; nothing from the disabled period is backfilled
and no report discarded by the disable is replayed. Those new snapshots do not restore the erased
events, but they do repeat the registration date and the cumulative counters, so the user should
know that enabling again shares those summary facts again.

The rest of this section concerns an analytics ID reused after a manual erasure. Rows 4 to 6 of
the verification note tested on 2026-10-05 whether PostHog then builds a new profile for the reused
ID without maintainer work. It does: once the deletion status was `completed`, the first new
report produced a queryable event and a profile for the same ID, with and without a reset
beforehand, and none of the erased events came back. A re-enabled installation therefore needs no
maintainer step in the tested sequence. Row 8 of the same note, read on 2026-10-17, sets the limit:
the reused ID gets its old profile UUID back, PostHog keeps one deletion record per profile UUID,
and a second `bulk_delete` for that ID answers 202 but records and deletes nothing. A legacy ID can
be erased once by this procedure; tell a user who asks a second time that the request goes to
PostHog support, and open that request with the profile UUID and both request times. The remaining
guidance:

- `POST /api/projects/281084/persons/reset_person_distinct_id/` with body
  `{"distinct_id": "<analytics id>"}` answers 202 whenever the ID exists. Its implementation
  does nothing when the ID has no current profile, which is the case right after an erasure and
  before the first new event. A 202 at that point is not a successful preparation, so do not run
  it during erasure handling and do not report it as done.
- PostHog's own guidance is that reusing a deleted ID while the deletion is still being processed
  gives unexpected results. Wait for step 5 before advising anything about re-enabling.
- If a user reports that they re-enabled and the dashboard shows the ID's events without a
  profile, the call above, made after those new events exist, is the documented repair. Do that
  only for an ID whose deletion status is `completed`, and record here the date and what it
  changed. Never send a heartbeat yourself or create a profile to make the reset work; the user's
  own reports are the only activity that may exist for their ID.
- Do not build a reset into the client. Installations with an ownership credential avoid reuse
  through reporting periods, as
  [ADR 0082](adr/0082-authenticated-erasure-with-reporting-periods.md) records. If the tested
  sequence for a reused ID turns out to need a maintainer step after re-enabling, that is a
  limitation to document in the privacy page, not a reason for a reset command or a new
  installation ID.

## Local diagnostics

The separate [PostHog-native erasure trial](telemetry-erasure-research.md#es256-and-jose-rejected) found no supported
hosted asymmetric verifier and stopped before deploying an erasure handler.
[ADR 0082](adr/0082-authenticated-erasure-with-reporting-periods.md) later chose HMAC ownership
with reporting periods, described under "Authenticated erasure extension" below. Legacy
installations still use the maintainer procedure above. No path reuses an erased analytics ID
automatically.

- `symphony-trello telemetry status` prints the stored and effective mode, the installation and
  analytics IDs, the erasure phase when one exists, the state file path, the next allowed report
  time, and whether the state file is unreadable.
- A corrupt, foreign, or newer-format `telemetry.json` turns reporting off; it never regenerates an
  ID or re-enables reporting on its own. The status output names the problem.
- `SYMPHONY_TRELLO_TELEMETRY_LOG=1` on a worker prints every request body and the response summary
  into the worker log without changing whether anything is sent.

## Authenticated erasure extension

The [implementation and verification evidence](telemetry-erasure-implementation.md) describe the
native service and its durable TEST lifecycle runner. Production activation follows the managed
plan and readback procedure. Provider completion and the hosted observation do not block activation.
Use `symphony-trello telemetry erase` and `symphony-trello telemetry erase-status` only when the
installed release carries the service configuration. Legacy IDs use the manual procedure above.
Never ask a user to send `telemetry.json`; it contains the ownership secret.

For automatic erasure, inspect the exact bound person UUID and its `persons/deletion_status/`
record. "Accepted" and profile disappearance alone do not prove event deletion. After provider
verification, query exact raw distinct-ID events and preserve an unrelated canary during tests.
Do not reset a retired distinct ID or reuse its completed deletion queue key.

Status flags whose private names start with `symphony-erasure-v1|` belong to deletion operations
bound to a person; `symphony-erasure-empty-v2|<analytics id>` and the older
`symphony-erasure-empty-v1` mark periods that had no profile. `ack` archives only complete
person-bound deletion flags; it retains empty results for the delayed late-event check.
Review retained flags with `scripts/posthog-infra erasure-flags production` and archive settled ones
with `--archive`. The command archives empty and complete results older than a day. Before
archiving an empty result it counts that analytics ID's events again. It reports, and never
archives, four cases:

- `late-events`: an event arrived after the empty result. Delete that analytics ID's events with
  the procedure under [Erasure requests](#erasure-requests), then run the command again.
- `incomplete`: PostHog verified the deletion but an event remained. Follow
  [Incomplete automatic erasure](#incomplete-automatic-erasure).
- `refused`: follow [Refused automatic erasure](#refused-automatic-erasure).
- `stale`: a pending or accepted operation older than 14 days. Check the bound person's
  `persons/deletion_status/` record; escalate to PostHog support if deletion never completed.

Archiving a settled result never strands a client, because its next `status` request recreates
the result. The [risk notes](telemetry-erasure-implementation.md#risks-and-how-they-are-handled)
explain why the count matters. Keep the non-deleted flag count below PostHog's 2,000 limit. Preserve
every signing-key version still used by installations and back up provider configuration outside
analytics retention.
