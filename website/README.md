# muvissapp.com

The Muviss landing: Astro, static, deployed to this repo's GitHub Pages by
`.github/workflows/deploy-pages.yml` (see `docs/RELEASING.md` §10).

```bash
npm install
npm run dev       # http://localhost:4321
npm run build     # → dist/
npm run preview
```

Node version is pinned in `.nvmrc`.

## Rules

- **Every free, user-visible feature is here, added in the PR that ships it**
  (`AGENTS.md`). The site deploys from `main` only, so copy merged on
  `develop` goes live when its feature is released (ADR 0025). CI's
  `landing-guard` fails a `feat` PR that changes the app but not `website/`,
  unless it is labelled `no-landing`.
- **`public/lineup/` is the exception: it is `develop`'s, always.** It holds
  Discover's shelves (ADR 0040), and every deploy replaces it with `develop`'s
  copy. See `docs/RELEASING.md` §14 for changing and publishing it.
- **Free features only.** Sync and co-watch are paid (they need an Entitlement:
  ADR 0018, ADR 0022) and never appear here. Say "paid", never "premium":
  `CONTEXT.md` lists "premium/pro" under _Avoid_, because the app has paid
  features, not a tier.
- **No third-party requests.** Fonts are self-hosted, and there are no
  analytics and no CDN. The page promises privacy, so it keeps it.
- **All copy lives in `src/i18n/en.ts` and `src/i18n/es.ts`.** `es` is typed
  as `en`'s `Dictionary`, so an editor flags drift. Note that `npm run build`
  does not type-check (there is no `astro check` wired up).
- **`/privacy/` is `docs/PRIVACY.md`**, loaded through `src/content.config.ts`.
  Edit the policy there, never here. It is the URL the store listings use.
- **Colours mirror `MuvissPalette`**
  (`core/designsystem/.../theme/Color.kt`) in `src/styles/global.css`. The
  font is the app's bundled Schibsted Grotesk.
- **Download badges come from `src/config/links.ts`.** `null` means
  "Coming soon" (#170).

## Screenshots (#168)

Generated, not captured: StoreShot (`app/shared/src/jvmTest/.../storeshot/`)
renders the real app over a seeded, entirely fictional catalogue and writes
`public/screenshots/<name>-light.png` and `<name>-dark.png`, 1080×1920, along
with the Play screenshots. Regenerate after a UI change:

```bash
./gradlew :app:shared:jvmTest --tests '*StoreShotTest*' -Pstoreshot
```

| name | screen |
|---|---|
| `detail-seasons` | A show's detail, current season expanded with episodes ticked (hero) |
| `library` | Library, Watching filter |
| `watch-next` | Progress → Watch next |
| `triage` | A triage card with the verdict buttons |
| `profile-stats` | Profile stats and charts |

StoreShot forces the release build's sync gate off, so no screenshot can show
sync or co-watch UI, whatever this machine's `local.properties` says.

`public/og.png` is generated from `assets/og.svg`:
`rsvg-convert -w 1200 -h 630 assets/og.svg -o public/og.png`.
