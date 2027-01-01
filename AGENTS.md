# AGENTS.md

Instructions for any agent working in this repo. **Read `CLAUDE.md` first** — it
carries the architecture, the domain rules that bite, and the setup gotchas.
This file carries the working agreement.

## Undone work gets an issue, in the same session that found it

**Anything raised during a session and not done in that session must exist as a
GitHub issue before the session ends.** An epic, a bug, or a task — the label
matters less than the number.

This applies to every one of these, and the list is not a formality:

- **A gap you chose to leave.** Scoping something out is a decision; an
  undocumented one looks identical to an oversight six weeks later.
- **A bug you found in code you weren't touching.** Especially then. It will not
  find itself twice.
- **Something you could not verify.** "Compiles but never ran", "needs a device I
  don't have", "needs credentials this repo doesn't hold" — say which, and say
  what would prove it.
- **A trap you hit and worked around.** The workaround is in the diff; the trap
  is only in your head.
- **A follow-up the work implies but doesn't include.** New seam with one
  implementation, new table nothing reads yet, new flag with one branch.

### Why

Two habits this repo already has make the cost of skipping it concrete.

Work is scoped so **a single agent implements an epic end to end**, and epics run
in parallel. An agent starting the next one cannot read the last one's mind — it
reads `docs/EPICS.md` and the tracker. Anything that lives only in a session
transcript is, for every practical purpose, gone.

And the failures worth recording are exactly the ones tests do not catch. EPIC 22
shipped green — a full `./gradlew build` across six targets and two thousand
passing tests — and **the app did not start**, because a Koin construction cycle
is only visible when something is actually built. Running it on an emulator found
that and one more. Neither would have been in the diff, and neither was
predictable from the code.

### What a good issue looks like

Not "TODO: fix widget preview". State **what is wrong, what you already know
about why, and what would count as done.** Paste the error. Name the file. Say
what you ruled out. If you verified it is pre-existing rather than yours, say how
you verified it — a future reader should not have to redo that.

If it turns out to be an epic rather than a task, add it to `docs/EPICS.md` as
well and link the issue both ways.

### Where it goes

- **`docs/EPICS.md`** — the map. Every backlog entry carries its issue number.
- **GitHub issues** — the source of truth for undone work.
- **`docs/adr/`** — only for decisions that are hard to reverse, surprising
  without context, and the result of a real trade-off. Not a place to park a
  TODO.
- **`CLAUDE.md`** — for traps that would bite the next agent *while they are
  editing this code*, which is a smaller set than it looks. A trap that only
  matters once belongs in a code comment.

### The one exception

Something you fixed in the same session does not need an issue. Write it in the
commit message instead, with the reasoning — this repo's commit messages carry
the "why", and reviewers read them.

## Waiting on the maintainer: `needs-owner`

Add the `needs-owner` label to any issue or PR that cannot move until the
maintainer acts: a manual review, a manual workflow run, a device or store check,
an account step, a rotation, or a decision only they can make. Labels are the
maintainer's inbox, so one that is not on the item is a step nobody sees.

- The label alone is not a notification. `.github/workflows/needs-owner-notice.yml`
  posts one @-mention comment when the label lands, and the comment is idempotent.
- A workflow that adds the label itself must call `scripts/ci/needs-owner-notice.sh`
  too: a `GITHUB_TOKEN` label event triggers no workflow.
- Saved filter for the open items: `is:open label:needs-owner`
  (`https://github.com/juanjecilla/muviss-kmp/issues?q=is%3Aopen+label%3Aneeds-owner`).
- Remove the label when the maintainer's step is done, not when the work is.

## Branches, PRs and merging (ADR 0025)

- **Branch from `develop`, open the PR against `develop`.** Name it
  `feat/…`, `fix/…`, `chore/…`, and title it as a conventional commit
  (`feat(triage): …`) — the release train reads those titles' squash commits
  to pick the next version (`feat` → minor, otherwise patch, `!` → major).
- **`main` is not a target.** Only `release/*` and `hotfix/*` merge into it, by
  merge commit. A fix for a version in flight is a PR into that version's
  `release/x.y.z` (or `hotfix/x.y.z`). It joins the version's milestone by itself,
  and when it merges the bot opens it again into every newer release branch and
  into `develop` (ADR 0030). A forward PR that conflicts stays open for you to
  resolve, and a forward PR into a release branch holds that version's promotion
  until it merges. `docs/RELEASING.md` § Staged releases has the stages and gates.
- **Merge when it is green and approved, not before.** Wait for every required
  check (`gh pr checks --watch`), then for CodeRabbit's approval:
  1. Read each of its comments and either fix it or reply on the thread with
     why not (`gh api -X POST repos/{owner}/{repo}/pulls/<n>/comments/<id>/replies -f body=...`).
  2. Push the fixes, then comment `@coderabbitai review` if it has not re-reviewed.
  3. Comment `@coderabbitai resolve`: it resolves its threads and, with the
     request-changes workflow on, turns its review into an approval.
  Then squash-merge into `develop` (`gh pr merge --squash`). A PR opened before
  CodeRabbit was installed needs a manual `@coderabbitai review` first. If
  CodeRabbit is unavailable, `gh pr merge --squash --admin` is the fallback
  and the PR says so. Never bypass a red check.
- **One epic, one PR, in order.** The next one branches from the `develop` that
  contains the last.
- **A commit message that quotes the skip-CI marker suppresses its `push` and
  `pull_request` runs.** GitHub honours the marker anywhere in the message, so
  a PR can show no checks at all, and a required check left pending that way
  blocks the merge. It does not stop `pull_request_target` (`release-forward.yml`
  still runs), `schedule` or `workflow_dispatch`. Describe the marker in words
  rather than copying it, and if a head has no runs, push a new commit.

## Every feature reaches the landing in the same PR

muvissapp.com (`website/`) lists every free, user-visible feature, and it
deploys from `main` — so copy merged on `develop` goes live exactly when its
feature is released. When a PR adds or changes something a user can see:

- update `website/src/i18n/en.ts` **and** `es.ts` (`es` is typed against `en`,
  so a missing key is an editor error, but `npm run build` does not type-check);
- update the Play listing in `fastlane/metadata/android/{en-US,es-ES}/full_description.txt`
  if it changes what the app does (limits: `scripts/store/check-listing.sh`);
- if the feature changed a screen in the shot list, regenerate the screenshots
  (`website/README.md`).

**Paid features never go on the landing** (sync, co-watch: `website/README.md`).
A `feat` PR with nothing for the landing — paid, invisible, not user-facing —
carries the `no-landing` label; CI's `landing-guard` fails it otherwise.

The release notes are built from the same `feat`/`fix` subjects, so a `feat` with no user-visible surface (a domain layer with no screen yet, say) must not reach them either. It does one of two things: uses a non-`feat` type (`refactor`, `chore`) when it is not really a feature, or keeps `feat` and adds the `no-notes` label to the PR. `release-notes.sh` reads the label by the PR number that ends the squash subject, so the commit body needs nothing. `landing-guard` requires the label on a `feat` that takes `no-landing` and changes `feature/` or `app/`. A `Notes: none` trailer in a commit body still opts that commit out, for commits already on a release branch. The label does not change the version bump: a `feat` still makes the next release a minor. That is deliberate, because the version follows the commit type (ADR 0025), not what users see (#572).

## Claim ADR and schema numbers when the branch opens, not when it merges

Both of these are sequences that two parallel branches will silently pick the
same value from, and neither collision is caught by anything:

- **ADR numbers.** `0012-sync-is-gated-twice.md` and
  `0012-what-counts-as-a-rewatch.md` both merged as 0012 (issue #26), so every
  "ADR 0012" reference on `main` was ambiguous until the first was renumbered
  to 0018. Nothing failed; the docs were simply wrong.
- **Schema versions.** Two branches each wrote a `7.sqm` claiming v8, for the
  same reason. `verifyMigrations` **cannot see this**: it only checks that the
  `.sqm` chain reproduces the `.sq` files, so two branches each producing a
  valid chain both pass in isolation and conflict only at merge — where the
  person merging has to notice by hand.

So: **the moment your branch knows it needs an ADR or a `.sqm`, write the
number into `docs/EPICS.md` on that branch and push.** Check that line and the
open PRs first, and take the next number nobody holds. A claim is a notice, not
a lock: nothing enforces it, so check again before merging. **If your number is
taken by then (merged by someone else, or claimed earlier), renumber yours** —
it is a file rename and a `git grep`, and it is far cheaper than two documents
sharing an identity on `main`.

## Working in a git worktree

Run `scripts/dev/worktree-setup.sh` once inside a new worktree before any Gradle
task. `local.properties` (the SDK location and every key) is gitignored and does
not follow a worktree, so without it Android tasks fail with `SDK location not
found`. The script copies the main checkout's file and never overwrites one;
`--link` symlinks it instead (follows key rotations), and `--check` reports a
stale copy.

## Before you finish

- The landing and the Play listing reflect the change, or the PR is labelled
  `no-landing` (above).

- `./gradlew spotlessCheck detekt` — what the pre-commit hook runs.
- `./gradlew build allMetadataJar` — every target, not only Android. Android-first
  (ADR 0003) is a **verification order, not a scope limit**. If it dies with
  `Java heap space` or an unexplained "Internal compiler error", that is **#49**,
  not your change: the Kotlin compiler OOMs under concurrency, and every task
  that failed this way has compiled fine on its own straight afterwards.
  `--max-workers=3` is **not** enough on its own — the release iOS framework
  link still OOMed the Gradle daemon at 4 GiB with it. Raise the heap for the
  run instead, without committing it:

  ```bash
  ./gradlew build allMetadataJar \
    -Dorg.gradle.jvmargs="-Xmx12288M -Dfile.encoding=UTF-8" --max-workers=4
  ```

  Physical memory is not the constraint — the machine this was measured on had
  36 GB. `org.gradle.jvmargs=-Xmx4096M` and `kotlin.daemon.jvmargs=-Xmx6144M`
  are, and they are not raised in `gradle.properties` because the same values
  have to hold on CI runners with ~14-16 GB.
- Run the thing if it can be run. `./gradlew :app:androidApp:installDebug` against
  an emulator costs minutes and catches what tests structurally cannot.
- Re-run tests with `--rerun-tasks` after a rebase. Gradle will happily call a
  suite up-to-date from before the merge, and CI's clean checkout will not.
