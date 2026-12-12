# Git flow, a weekly release train, and production gets the tested RC

> **Amended by ADR 0030 (2026-10-12):** three versions in flight (internal → open beta → production, a week each), production merged and promoted automatically, `versionCode` derived from the version.

ADR 0024 shipped every store from one `vX.Y.Z` tag pushed by hand onto `main`, and `main` took every merged PR. That worked while nothing had ever been released. Once versions reach users, `main` has to mean "what users run", and building a release has to stop depending on someone remembering to cut it. This supersedes ADR 0024's "one tag triggers everything" mechanism. Its other decisions stay: local-only v1, fastlane, internal first, and one version line for every platform.

## Decision

**Git flow.**
- `develop` is the default branch, and every day-to-day PR targets it (squash merge).
- `main` only ever receives `release/X.Y.Z` and `hotfix/X.Y.Z` branches, by merge commit, so `main` and `develop` share history and the back-merge stays clean.
- A PR check (`main-source-guard`) enforces the head-branch rule, because rulesets cannot express it.
- Rulesets on both branches require a PR, CI and one approval. The approval is CodeRabbit's (free for public repos), given once its comments are resolved. Admins can bypass.

**Only release branches and `main` distribute anything.**
- Every push to `release/*` or `hotfix/*` is a release candidate. It is tagged `vX.Y.Z-rcN`, built as a signed AAB, uploaded to Play's internal track, and published as a GitHub pre-release.
- `develop` builds nothing distributable.

**Production gets the RC binary, not a rebuild.** Merging the release PR into `main`:
- tags `vX.Y.Z` on the merge commit;
- promotes the newest RC from internal to production at 20%, behind the `production` environment's required reviewer;
- attaches that same RC AAB, plus the desktop installers, to the GitHub Release;
- opens a back-merge PR from `main` into `develop`.

The RC already carries the final `versionName`: the version pattern drops `-rcN`.

**A weekly train cuts the release.**
- A nightly cron runs on `RELEASE_TRAIN_DAY` (default Monday, 23:00 UTC).
- It cuts `release/<next>` from `develop` if `develop` has non-merge commits since the newest final tag.
- The version comes from conventional commits: breaking → major, `feat` → minor, otherwise patch.
- One release is in flight at a time. While a `release/*` branch exists the train skips and reports on a "Release train blocked" issue. Hotfixes are exempt.

**The rollout ramps itself.** A daily job raises production along a ramp counted from the release tag's age: day 0 → 20%, day 2 → 50%, day 4 → 100%. It only ever raises the fraction and never touches a halted release. Halting and resuming are manual (`play-promote.yml`).

**A bot identity for automation.** A private GitHub App, `muviss-release`, pushes the train's branches and the release tags, and opens back-merge PRs. Anything done with `GITHUB_TOKEN` starts no workflow: a train branch pushed with it would never build an RC, and a back-merge PR opened with it would never get CI. A tag ruleset limits `v*` tags to admins and that App.

## Why

- **`versionCode` is `git rev-list --count HEAD`**, and it has to rise on every upload. If `develop` uploaded builds, a later release from `main` could carry a lower count than an earlier `develop` build, and Play would reject it. Keeping uploads to release branches, whose count grows into `main`, keeps the scheme without inventing a new one.
- **Promoting the RC means production runs exactly the bits testers had.** A rebuild on `main` would differ only by a merge commit. But it would be a binary nobody installed, and the store path is the one place where "nobody ran this" has bitten this repo before (EPIC 22).
- **The train turns "someone remembers to release" into "a release happens unless someone stops it".** Skipping when nothing changed avoids empty releases. Skipping while a release is open avoids two candidates fighting over the internal track and "promote the latest".
- **The ramp is computed, not stored**, so nothing has to write repo state from a workflow. Halting is the brake because Play already models it. There is no crash-*rate* gate (Sentry session pings were dropped in #145), but there is a crash gate (#193, 2026-10-08): before each raise the ramp asks Sentry for unhandled issues whose first release is this one (`firstRelease:"com.codingpit.muviss@X.Y.Z+code" error.unhandled:true is:unresolved`). **Threshold: any one holds the fraction where it is.** It never halts or lowers on its own — a person halts (`play-promote.yml`) or resolves the issues and the next daily run raises. It fails closed: no token, an HTTP error or an unreadable answer also hold, because not being able to look is not the same as nothing crashing. Logic and tests: `fastlane/sentry_gate.rb`, `fastlane/test/sentry_gate_test.rb`.

## Consequences

- PRs target `develop`. `docs/RELEASING.md`, `AGENTS.md` and `CLAUDE.md` describe the flow. `scripts/release/start-release.sh` replaces `cut-release.sh`.
- Release notes are written on the release branch, in `fastlane/release-notes/vX.Y.Z/<locale>.txt`. The train seeds them as drafts, and a PR into `main` fails while the draft marker remains.
- The landing deploys from `main`, so website copy merged on `develop` goes live when its feature is released. A PR check (`landing-guard`) makes every `feat` PR that touches the app touch `website/` too, or carry the `no-landing` label.
- Owner setup (the App, rulesets, environment, keystore, Play account) is `scripts/release/owner-setup.sh`.
- iOS (TestFlight) and signed desktop installers are not in the train yet (#78, #79, #179). When they are, they join the RC and release jobs and keep the same version line.

## Amendment, 2026-12-12: who approves

The line above says the approval is CodeRabbit's alone. It was never that narrow. The rulesets on `develop` and `main` require one approving review from any reviewer, and `scripts/release/owner-setup.sh` configures them that way. CodeRabbit is the reviewer for ordinary PRs. It is not the only approver:

- the approver App (ADR 0030, the 2026-11-16 and 2026-12-03 amendments) approves a back-merge PR, and a forward PR that is provably the same change, as a workflow;
- any other reviewer with write access can give the approval.

Admins can still bypass the rulesets, as the original line says. The rule the decision keeps is unchanged: nothing reaches `develop` or `main` without a PR, green CI and one approving review.
