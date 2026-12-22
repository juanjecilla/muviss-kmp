# The Discover Lineup is a served static file, deployed from develop

**Status:** accepted; amended 2026-12-22 (how a Lineup goes live).

Discover's shelves come from a **Lineup**, a versioned JSON file under
`website/public/lineup/`, served from muvissapp.com by GitHub Pages. The app finds
it through the Remote Config key `lineupUrl`, keeps the last good copy, and ships
a bundled one.

Lineup edits are PRs to `develop` and must go live without an app release. `main`
only takes release and hotfix merges (ADR 0025), and Pages publishes one whole
site, so a workflow builds the site from `main`, **overlays `lineup/` from
`develop`**, and deploys. The release-time Pages deploy must overlay it too, or a
release would roll the Lineup back. This is the one thing users get that does not
travel through the release train, which is why the file is schema-validated in CI.

Considered: a ConfigCat JSON value (size limits, no schema check, no review); a
public Supabase table (anonymous access on the sync project, pauses when idle;
kept as a later option in `docs/proposals/lineup-backend.md`, reachable by
changing `lineupUrl`); a separate repository (fast, but the schema and validator
drift from the app); shipping with releases (not backend-driven).

## Amendment, 2026-12-22: every deploy runs from main

The open question above is answered: the Pages environment takes deployments
from `main` only, and the default branch is `develop` (#1478). So a merge into
`develop` cannot deploy, and neither can a schedule, which runs on the default
branch. Every deploy is a run of `deploy-pages.yml` on `main`, and the overlay
is a step of that workflow, so a release, a manual run and a scheduled one all
publish `develop`'s Lineup over `main`'s site.

- **The normal path is manual.** Merge the Lineup into `develop`, then run
  `deploy-pages.yml` on `main`.
- **Dated shelves have a schedule.** `lineup-schedule.yml` compares, once a day,
  the dated shelves on show in `develop`'s Lineup with the ones being served, and
  dispatches `deploy-pages.yml` on `main` only when they differ. A published
  shelf starts and ends with no deploy, because the app reads the dates. An edit
  to an undated shelf waits for the manual run, but goes out with whichever
  deploy comes first: a deploy publishes the whole file.
- **Its permission.** Dispatching a workflow needs `actions: write`, which could
  also start any other workflow. It is given to one job that checks nothing out
  and runs one fixed command; the job that reads the repository has
  `contents: read`. Nothing else in the repository gains a permission.
- **Only data crosses from `develop`.** The overlay copies plain JSON files and
  runs nothing from that checkout. The files are validated on their PR.
- **TMDB is asked before publishing.** `deploy-pages.yml` runs `main`'s
  `scripts/lineup/live.rb` on `develop`'s Lineup with the `TMDB_READ_TOKEN`
  secret, which only that step receives, ahead of any dependency install. It
  does not re-run the schema, which `main` may be behind on. This gives the
  secret to no pull request job.
- **A title deleted from TMDB does not hold the Lineup.** The app skips it, so
  a set file that has lost a few (5%, always at least one) with a shelf's worth
  left only warns in the run's log. A bad id written inline still fails.
- **A Lineup that does not pass is held, not the site.** Bad ids, TMDB down and
  an empty secret are treated alike: the deploy publishes the Lineup already
  being served (Pages replaces the whole site, so it is fetched first), or
  `main`'s copy when none is, and the run is then failed so that it is seen. If
  the served copy cannot be read, nothing deploys. Considered: skipping the
  overlay, which would take the live Lineup back to the last release's; and
  failing the whole deploy, which would let TMDB block a release's site.

Both paths start working with the first release that carries them to `main`.

Considered: allowing `develop` to deploy to the Pages environment. That would let
any workflow on `develop` publish the whole site, to save one dispatch.
