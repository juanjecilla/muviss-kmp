# Staged releases: a week on internal, a week on open beta, then production

ADR 0025 gave each release a Monday cut, an internal RC, and a hand-merged PR into `main` behind a production approval. One release could be open at a time. This ADR keeps the weekly cut but gives every version three weeks, one per stage. It amends ADR 0025's "one release in flight", "the owner merges into `main`" and "`versionCode` is the commit count". Its other decisions stay: git flow, production runs the RC binary, the computed ramp, and the release App.

## Decision

**Every version walks three stages on Play, unless something stops it.**

| When | Stage | What happens |
|---|---|---|
| Monday 23:00 UTC (week 0) | internal | The train cuts `release/X.Y.Z` and the RC goes to the internal track, as before. |
| Sunday (week 0, six days later) | open beta | The same RC binary is promoted from internal to the beta (open testing) track. |
| Sunday (week 1) | production | `release/X.Y.Z` is merged into `main` (`release.yml` tags `vX.Y.Z`), and the same run promotes the beta release to production at 20%. The daily ramp takes it to 100%. |

- **Up to three versions are in flight**, at most one per stage: on a Monday, one version is ramping in production, one is in beta, and the train cuts a new one for internal. The train no longer skips because a `release/*` branch exists; it skips only when `develop` has nothing new, or when a version is still sitting in internal (it was held, so the new cut would collide on that track).
- **The production step is fully automatic.** The `production` environment approval is dropped from the scheduled path; the gates below and the crash-gated ramp are what stop a bad version. The manual brakes stay: `play-promote.yml` halts and resumes, and a `release-blocker` issue stops the next step. A manual dispatch that changes production (`promote`, `rollout`, `upload` to production) waits for the `production` environment's approval; halt, resume, and internal or beta uploads do not (#1545).

**A promotion happens only when every gate passes.** The Sunday job checks each version due a step, and holds it (and says why on its release issue) if any of these fail:
- an open issue or PR in the version's milestone labelled `release-blocker`;
- an open PR into its `release/X.Y.Z` branch (a fix in flight);
- the Sentry crash gate (ADR 0025's, `fastlane/sentry_gate.rb`) finds an unhandled issue first seen in that build;
- ~~the store notes still carry the `DRAFT:` marker~~ — removed 2026-10-26, see the amendment below: the train writes the notes and the Sunday steps never read them;
- the branch head is not the newest RC (a commit landed after the last candidate was built), or that RC's build or Play upload did not succeed;
- CI on the branch head is not green;
- for production: the version has not had its full week on beta (a held beta step pushes production back with it).

A held version is retried every Sunday, and by hand (`release-promote.yml`, dispatch). Production, as today, never rebuilds.

**Each version has a milestone and a release issue.** The train creates milestone `X.Y.Z` and an issue "Release X.Y.Z" carrying its schedule (internal / beta / production dates), the RC it is on, and every hold with its reason. The Sunday job and `release.yml` update it; it closes when the version reaches 100%. The milestone is how work is pinned to a version: a PR into `release/X.Y.Z` gets the milestone automatically, and `release-blocker` is a label anyone can put on an issue in it.

**A fix targets the version it is for, and moves forward by itself.** A PR merged into `release/X.Y.Z` (or `hotfix/X.Y.Z`) opens forward PRs, as the release App, into every newer open `release/*` branch and into `develop`, each linking the original. A forward PR that conflicts stays open for a person; a forward PR into a release branch is itself a fix in flight, so it holds that version's promotion until it merges. Each push to a release branch is still a new RC.

**`versionCode` comes from the version, not the commit count**: `major × 1 000 000 + minor × 10 000 + patch × 100 + rcN` (for example 1.1.0-rc4 → 1010004). With several release branches, commit counts on different branches can coincide, and Play rejects a reused `versionCode`. The formula is unique per candidate, rises with every version and every RC, and starts above every count-based code already uploaded (the highest was under 200). It caps `rcN` at 99 and minor and patch at 99. A hotfix is a patch version, so it fits.

## Why

- **Each stage gets a real audience before the next**: internal is the owner's own devices, open beta is volunteers on many devices, production is everyone. Six to seven days per stage is long enough to see crash reports and reviews, and short enough that a weekly cadence still ships weekly.
- **A release happens unless someone stops it**, as in ADR 0025, now at every stage. The owner can test any version on any track, and the default is to ship.
- **Fully automatic production was chosen over keeping the approval click**, because every condition the owner would check before clicking is a gate, and the ramp's crash gate still holds the rollout at 20% if the build crashes. The trade-off: a regression nobody filed and Sentry does not see reaches 20% of users before anyone looks. `play-promote.yml` halt is the brake.
- **Forward propagation keeps the newer lines fixed.** With three branches open, a fix made only on the oldest would quietly disappear in the next version. Opening the forward PRs automatically makes forgetting the exception, not the rule.

## Consequences

- `release-train.yml` stops skipping on an open `release/*` branch (only on one still in internal), and creates the milestone, the release issue and the `release-blocker` label.
- A new `release-promote.yml` runs every Sunday (and on dispatch) and does the beta and production steps; the production step merges `release/X.Y.Z` into `main` with a merge commit, as the release App, so `release.yml` tags it, and then promotes beta → production itself. Production runs before beta in the same run, so a newer RC never takes the beta track while the older one is still read from it. A promotion that fails after the merge is retried alone, without merging again.
- `release.yml` promotes only on a manual merge, behind the `production` environment, from the **beta** track (or internal, for an RC that never went to beta).
- The daily ramp times and closes the release Play has in production, read from its versionCode, not the newest tag: with several versions in flight those can differ. The back-merge into `develop` is now mostly empty, because fixes were already forwarded; it stays as the safety net and carries the tag.
- The fastlane `promote` lane gains internal → beta. `app/androidApp/build.gradle.kts` derives `versionCode` from the version, and the RC workflow passes `rcN`.
- `docs/RELEASING.md`, `AGENTS.md` and `CLAUDE.md` describe the stages, the gates and where to point a fix.
- iOS (TestFlight internal → external → App Store) walks the same three stages, independently, as ADR 0033 records; desktop can follow when it joins the train (#79).

## Amendment, 2026-10-26: the notes gate is gone

The `DRAFT:` notes gate held 1.2.0 at internal for a week and, through the stagger rule, stopped the train from cutting 1.3.0. A gate on text nobody had been asked to write does not protect anything. The train now writes final notes itself (`scripts/release/release-notes.sh`): at the cut, and again on every push to the release branch, so fixes are included. A person may still edit them and the train then keeps their text. The Sunday steps no longer read the notes. `release-notes-guard` still refuses a hand-made `DRAFT:` file on a PR into `main`. See `docs/RELEASING.md`, "Release notes".

## Amendment, 2026-11-03: a hand-run beta step keeps the cadence

"A full week on beta" is counted from the Sunday the step was due. 1.2.0's beta step was held on Sunday 2026-10-25 and dispatched on Monday 10-26; counted from the Monday, production fell due Monday 11-02, the Sunday 11-01 run skipped it, and one version per stage then held 1.3.0 and the 1.4.0 cut: the train lost a week. A beta step run on a Monday or Tuesday is now recorded as the Sunday before (`ReleaseStages.beta_done_day`), so that version gets 5 to 6 days on beta instead of seven and production stays on the Sunday cadence. From Wednesday on the step counts as the day it ran. The Play beta step also records `production_on`. Same day: the Sunday merge passes `--admin` so the release App's bypass reaches the server (`gh` refuses a BLOCKED PR client-side otherwise), and the CI gate is judged per check name (#699).

## Amendment, 2026-11-16: the back-merge approves and merges itself

The decision made the release App a bypass actor on `main`, so a release reaches production with no person in the loop. The way back was left manual: `release.yml` opens `back-merge/vX.Y.Z → develop` as the App, `develop` asks for one approval, and CodeRabbit skips App-authored PRs. The 1.4.0 back-merge (#887) sat green for a day until an admin merged it, and every release before it needed the same (#890).

`back-merge-auto.yml` now approves that PR as a second App, the approver, and merges it with a merge commit as the release App. Four alternatives were weighed. Making the release App a bypass actor on `develop`, as it is on `main`, would move the gate from GitHub's ruleset into our script for the branch all daily work lands on. Having the Sunday step merge it would leave `develop` without the release for up to a week. An approval from the release App itself does not count, because it is the author. An approval from the workflow token needs the repository to let Actions approve pull requests, and that switch is not scoped: a workflow on any pushed branch could then approve its own PR, so `develop`'s one approval would hold only against people who cannot push. The approver App holds Pull requests write and nothing else, and its key is a secret of the `back-merge` environment, restricted to `develop`. A `workflow_run` job runs on the default branch and can read it; a workflow on another branch cannot. So only code already merged into `develop` can give the approval, and the ruleset and its required checks are unchanged and still enforced by GitHub. The cost is a second App to create by hand and a second key to rotate.

The approval is not a review, so it covers only what needs none: a PR whose head is still the commit the release tag is on. A hand resolution on the branch waits for a person, and a back-merge PR open for more than a day is flagged on the release issue by the nightly train run. Forward PRs (#573) stay with a person. See `docs/RELEASING.md`, "Back-merges".

## Amendment, 2026-12-03: a forward PR that is the same change approves itself

The 2026-11-16 amendment left forward PRs (#573) with a person, because each one carries a fix into another branch. `forward-auto.yml` now approves and merges a forward PR as the approver App, but only when git shows it is the fix already merged: one commit on the base, committed by the release App, whose tree is the original's change applied to its parent, with the original standing-approved by the repository owner or CodeRabbit and by no one else, and the required checks green on that commit. A conflict, a person's edit, an extra commit or a release-notes file the forward left out keeps it open for a person. The approval is pinned to that commit, and a merge that finds a moved head dismisses it. No ruleset, secret or App permission changed. See `docs/RELEASING.md`, "Forward PRs (#573)".

## Amendment, 2026-12-12: a hotfix goes straight to production

A hotfix is a patch to a version already in production, and it cannot wait for the stages. Internal holds the newest candidates, and Play refuses a lower versionCode there ("does not allow any existing users to upgrade"), so hotfix/1.7.1's candidate was rejected by the internal upload while 1.8.0 and 1.9.0 sat on that track. The owner's decision: a hotfix never visits internal or beta. `release-rc.yml` skips the internal upload for `hotfix/*` and still publishes the pre-release; merging the hotfix into `main` sends the candidate's AAB, from that pre-release, straight to production, at the fraction a staged release has or 100% when none is staged (`fastlane android upload track:production branch:hotfix`, which refuses a code below the track's newest before uploading), then the daily ramp takes it to 100% as for any release. Listing and screenshots stay on the internal lane. The rest of this ADR is unchanged: a `release/*` version still walks internal → beta → production, and a hotfix never joins the stagger rule or the Sunday step. A hotfix at 20% is replaced by the next version's production step, so its fix must be forward-merged first (see `docs/RELEASING.md`, "Hotfixes go straight to production"). `docs/RELEASING.md` describes the procedure; #1493 records what Play refused.
Two owner decisions of the same day: a hotfix that arrives while a production release is staged replaces it and takes its fraction (1.0 when nothing is staged; `fastlane/play_target.rb`), and a fix RC uploaded to beta does not reset the beta week. The replacement on Play is not verified (see #1522); until it is, a hotfix during a live ramp is a manual check.

## Amendment, 2026-12-14: a fix propagates to every line that lacks it

A fix made on production (a PR merged into `main`) forwards to every open `release/*` line and to `develop`, unless the merge is this repository's own release or hotfix branch: its own merge already forwarded the fix, so it is skipped. `main-source-guard` admits only `release/*` and `hotfix/*` heads, so a PR into `main` from any other head cannot merge. The other production-fix case is a fork's PR with such a head: it is forwarded like any fix, and its forwards need a person, because `forward-approve.sh` approves only originals merged into a release or hotfix branch (#1559). Each forward into a release line that carries a change yields an RC on that line's own track (a forward into `develop` yields none, since `develop` has no RC); a line that already has the fix gets neither a PR nor an RC, and the RC it already has is its carrier. If that RC's run failed before it published, the line is present without a candidate carrying the fix. Rerun that run only while its commit is still the branch head: a rerun builds the commit that run used, so it lacks a fix pushed later. Otherwise push a new commit without `[skip ci]` to start a new RC run from the branch head (a `GITHUB_TOKEN` push and a `[skip ci]` commit start no RC run). "Already has it" is decided by the state of the fix's own paths on the target, not by the commit or the PR (`scripts/release/forward-fix.sh`, `docs/RELEASING.md`, "Present or not"). A candidate for beta or internal is refused by name when it is below production's newest, because it could not be accepted there. Automatic: the RC, the forward, and the approval of a clean forward that meets every criterion. A forward from a fork's release or hotfix PR merged into `main` is opened and held for a person, since its approval accepts only originals merged into a release or hotfix branch (#1559). Manual: the `production` deployment approval on a manual merge (the Sunday path has none), a forward that conflicts on code (a person resolves it; #1550 is the back-merge resolver only and does not change this), and a back-merge that conflicts with `develop` on any path, notes-only included, until #1550 lands (`ship-release.yml` refuses a dirty back-merge, and the notes resolver applies to forwards only).
