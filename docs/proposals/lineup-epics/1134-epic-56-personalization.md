# EPIC 56: Personalization submenu (#1134)

Spec: `docs/proposals/discover-lineup.md`, "Personalization (EPIC 56)". This note is the plan layer only.

## Scope
- A Settings submenu "Personalization": Discover category switches, Muted genres (moved from Settings > Content, ADR 0031), Muted genres in search, Taste profile, and the Next Pick group.
- Triage, language and region, and specials stay where they are.
- Category switches hide Lineup categories on Discover (`seasonal`, `editorial`, `spotlight`, `charts`, `forYou`, `genres`, `popular`).

## Slices
- `:models`: the `ShelfCategory` enum. Both `:feature:search` and `:feature:settings` need it, and neither may depend on the other's `:ui`. Putting the enum in `:models` avoids a cycle.
- `:feature:settings:domain`: switch rules (all on by default, the group's default-is-not-data rule).
- `:feature:settings:data`: writes the switches through the Display Preferences group; `DisplayPreferencesRestorer` gains the field.
- `:feature:settings:api`: `observeCategorySwitches()`, which `:feature:search:domain` reads (search depends on settings:api, which the graph rule allows).
- `:feature:settings:ui`: the submenu screen and its route; the Muted genres row moves into it.
- `:feature:search:domain`: filter the Lineup by the switches; built-in shelves map to their category.

## Data and migration
- Category switches are a **Display Preference** (ADR 0036), so they join the synced group. Needs:
  - one `.sqm` (number claimed when the branch opens) adding the switch column or columns, defaulted to on;
  - the `MuvissDataExport` field, **defaulted**, so `backups/v1-export.json` still parses;
  - `ExportShapeTest` and `SyncChangeSetShapeTest` updated;
  - a `supabase/migrations` change in step with `FakeSupabaseServer`;
  - the defaults rule: a device that never changed a switch must not push them.
- ADR 0036's member table lists 26 columns and ten Display Preferences. Adding members amends it, and the CONTEXT.md entry for Display Preferences lists its members, so it changes too.
- Restore of an older backup has no field: the default (all on) applies.

## TMDB cost
- None. Switches filter what is already fetched.

## Risks
- **Depends on sync that is not on develop.** The group sync is #801, #814 and #643, all drafts. Without them the switches are local, and a backup restore would not match another device.
- #1429 (Display Preferences and Muted Genres require the paid entitlement) and #1422 (legacy muted marker) are open drafts. If the group is paid, category switches sync only for paying users, and the landing must say so.
- A new member needs the yield rule from ADR 0036 (a member still at its default yields to the pulled value). That rule must cover the new column.
- Moving the Muted genres row changes Settings navigation. Existing deep links to `MutedGenresRoute` must still work.

## Dependencies on open drafts
- EPIC 54 (`ShelfCategory`, Lineup categories).
- #801, #814, #643 (ADR 0036 group sync). Hard for the synced part.
- #1429 and #1422 (entitlement and legacy marker), affecting which switches are paid.

## ADR
- **Yes, amend ADR 0036** (group membership). A new ADR is not needed.

## Ordered PR-sized work items
1. ADR 0036 amendment and CONTEXT.md Display Preferences entry (after #801 and #814 merge).
2. `ShelfCategory` in `:models`; settings domain switch rules; commonTest.
3. The `.sqm` and fixture, the group column(s), defaulted export field, `DisplayPreferencesRestorer`, shape tests, `supabase/migrations` change and `FakeSupabaseServer` in step.
4. Personalization submenu UI, route, moved Muted genres row; Compose test and golden.
5. Discover reads the switches through `:feature:settings:api`; search domain tests.
6. Landing en and es, Play description if the submenu changes what the app does.

## Questions for the owner
1. One column per category (seven columns) or one encoded column? One stamp either way.
2. Are the switches free to set locally and paid to sync, or free to sync too? #1429 suggests paid.
3. Does a switch off for `forYou` also hide the For you copy that Discover keeps offline?
4. Confirm: default all on for every install, including upgraded ones.
