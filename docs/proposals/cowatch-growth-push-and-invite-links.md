# Co-watch beyond the first cut: groups, push freshness, invite links, web

Status: **design draft, no code.** Covers #120 (groups larger than two), #121 (a push
channel for Watch Pools), #185 (EPIC 44, invite links) and #119 (co-watch on web, blocked
on #46). Written 2026-12-12 against develop. Nothing here changes an invariant of ADR 0022
except where a section says so.

Related open work this design depends on or must rebase onto:

- #1441 (companion cache reconciled on a full pull) and #1427 (companion sync holds the
  erase lock). Both touch the code the group work reads from. Land or rebase first.
- #1343 (watched-together cross-ticking design, #123). Cross-ticking is excluded by
  ADR 0022 invariant 1. Nothing here reopens it.
- The web sign-in design in `docs/proposals/sign-in-and-desktop-background.md` (#46),
  which #119 depends on.

## Terms

`CONTEXT.md` already defines Companion, Companion Link, Invite Code, Invite Link, Watch
Pool and Shortlist. Two things in this draft are new and are **proposed glossary terms,
not yet in `CONTEXT.md`**:

- **Room**: the set of Companions a person picks for one evening, chosen on the device.
  Proposed only. See the first owner question.
- **Pool coverage**: for a Shortlist over three or more Pools, the number of Pools that
  contain a title. Proposed as a ranking term, not a user-facing one.

Co-watch is a paid feature. Per `CLAUDE.md`, paid features never appear on the landing, so
every co-watch `feat` PR in this design needs the `no-landing` label. The `/invite` web
fallback page (section 3) is the one exception to weigh, and it is an owner question.

---

## 1. Groups larger than two (#120)

### What is true today

- The domain already models participants as a set. `observeCompanions()` returns a list,
  and each Companion's Pool is cached on the device (`observeCompanionPool`). Nothing new
  has to be fetched to rank across three people who are each linked to this device.
- `ShortlistRanking.rank(mine, theirs)` is pairwise. Its signature is the constraint, not
  its logic.
- The server already addresses one copy of a pool per recipient (ADR 0022, "addressed rows,
  not shared rows"). With k Companions, each person publishes k copies. That is linear in
  the number of links, not in the size of a group.

### Design

**A room is local state, not shared state.** The person picks a subset of their Companions
on this device. The room is never published, never stored on the server, and never sent to
another person. That keeps ADR 0022 invariant 2 (no co-owned state) and invariant 1 intact.
If a room is ever saved, shared, or shown to the other Companions, it becomes co-owned
state, and that needs an ADR first. The draft recommends not doing that in this epic.

**Ranking over N pools.**

1. Strict intersection first, as today: titles every selected Pool contains, ranked by
   the existing tiebreakers (runtime, then title).
2. When the strict intersection is empty (common at N >= 4), fall back to **pool coverage**:
   titles held by the most selected Pools, ranked by coverage descending, then runtime.
   Each result carries its coverage count so the UI can say "3 of 5 have this".
3. Never add a title that no selected Pool contains. The "nothing enters a Shortlist that a
   Companion did not already put in a Pool" rule in `CONTEXT.md` still holds.

**Results can disagree across devices, and the UI must say so.** A room is computed on
each device from the links that device holds. If A links to B, B links to C, but A is not
linked to C, then A's room of {A, B, C} is not computable from A's own data for C's pool.
The draft's answer: a room only includes Companions this device is linked to, and the
room view shows "Pools from N of M linked people" when some selected pools are missing or
stale. It does not promise that two people in the same room see the same list. Only a
fully linked room (every pair linked) gives every device the same inputs.

**Participant selector.** One screen, reached from the existing Watch together section,
with a checkbox list of linked Companions. The default for a single linked Companion is
pairwise, which is today's behaviour, so the existing screen does not change for the 1:1
case.

### Storage and cost

No new tables and no migration if the room stays local. The only data growth is the
per-recipient copies that already exist. The check to do before building: measure the
published row count and size per pool at realistic pool sizes, times the link count, on the
dev project. That is an engineering measurement, not a product decision. Do not record live
numbers in the repo.

### Risks

- **Disagreement between devices** (above). Mitigated by the "from N of M" label, not solved.
- **Scoring is a product choice.** Coverage-then-runtime is the proposal. Another ordering
  changes what people see first.
- **Test surface.** `ShortlistRanking` needs cases for: empty strict intersection, one
  missing pool, a title present in exactly one pool (must not appear unless the coverage
  rule admits it, which it does only when it is in a selected pool), and ties on coverage.

### ADR needed?

**Yes, as an amendment, unless the owner accepts "local room only" as within ADR 0022.**
ADR 0022's own text says the exception should be revisited "if the exception ever widens",
and the parity table in `docs/EPICS.md` says "pairwise". A local room is arguably the same
exception, but a document that says "pairwise" should not be silently made false. The
recommendation is a short ADR amendment stating that groups are a local selection over
existing pairwise links, with the disagreement consequence written down.

### Ordered PR-sized work

1. Ranking: generalise `ShortlistRanking` to N pools with coverage fallback. Pure domain,
   unit tests in `commonTest` with underscore names. No UI.
2. Room selection state (local, not persisted) and the "from N of M" label, in the cowatch
   ui module. Android, iOS, Desktop copy through `values/` and `values-es/`.
3. Participant selector screen, reached from the Shortlist. UI tests on JVM.
4. ADR amendment (can land first, as a docs PR).

---

## 2. A push channel so a Pool can be freshened (#121)

### What is true today

- Only a Companion's own device can publish their Pool. Nothing on your device can make
  their data fresher. This is structural (ADR 0022), so the honest answer for the rest of
  the cases is a label, not a fix.
- Freshness today comes from sync: foreground `ON_START`, the manual "Sync now", and
  automatic sync from EPIC 40 (`SyncCoordinator`: periodic and change-driven, WorkManager on
  Android, `BGAppRefreshTask` on iOS, a timer on desktop while the window is open). #86 is
  the same machinery. Check its real coverage before designing a second one.
- Whether a Companion's device publishes **without the app being opened** depends entirely
  on the OS scheduler. Android's periodic minimum is in the order of 15 minutes and
  not guaranteed; iOS background refresh is at the system's discretion. So "within a
  bounded, stated delay" is not something the existing machinery can promise on iOS.

### Options

**A. Keep it pull-only and state the bound honestly.** Publish on every sync cycle the
Companion's device runs. Label each Pool "as of ...". Cost: no new infrastructure. Gap: no
bound on iOS. This is what EPIC 41 shipped.

**B. A server-side wake, then a background publish.** A database trigger or an Edge Function
sends a content-free push to the Companion's registered devices when a link or pool
changes. The device then runs one sync cycle. This needs:

- Device push tokens stored on the server, one per device, under RLS that only the owner
  can read.
- APNs and FCM credentials. APNs needs the Apple developer account and the push
  entitlement, which depend on the iOS release work (EPIC 35, #411).
- An Edge Function. The project has only one server-side function today (`discard_stale_write`
  is a trigger, not a function-as-a-service). ADR 0022 says there are no edge functions
  and standing up a compute tier is a larger decision. So this option is a decision, not a
  feature.
- A push payload that says nothing about the content. The bare fact that "a link changed"
  is still metadata, and that has to be written down as a privacy change in `docs/PRIVACY.md`
  and the Data safety form.

**Recommendation:** Option A now. Measure how often automatic sync actually runs on a
Companion's device (with the owner's real usage, not an estimate) before choosing B. The
bounded-delay requirement is the thing that forces B, and it may not be worth an
infrastructure tier for a feature only two paying people can use.

### Risks

- A push opens a second, always-on channel that the no-social principle does not currently
  have. That is a product decision as much as an engineering one.
- A content-free push still reveals timing. Its privacy effect has to be stated in the
  privacy documents before shipping.
- Entitlement: a push to a device whose owner has lapsed must not trigger a sync. The
  engine's gate already decides this (`SyncEngine.syncNow(trigger)`), so the push should
  only ask for a trigger, never decide.

### ADR needed?

**Yes** for option B. It adds a server-side component and a second reach into a device
(ADR 0021's "add a trigger by asking the engine" would still hold). Option A needs no ADR,
only a note in #121 that the bound is not promised on iOS.

### Ordered PR-sized work

1. Measurement: how often automatic sync runs on a real device (no code, a short note in the
   issue).
2. Owner decision A or B.
3. If B: ADR, then the token table (a migration, Supabase side, number taken when it lands),
   then the Edge Function, then per-platform token registration, then the trigger in the
   engine.

---

## 3. Invite links: `https://muvissapp.com/invite#…` (EPIC 44, #185)

The grilled decisions are recorded in #185 and are not reopened here: fragment payload,
never auto-accept, pending code survives sign-in, drop `muviss://cowatch`, paste on desktop
and web.

### Verify first (the main technical risk)

Before any code, confirm on real devices that the **fragment survives the trip into the app**:

- Android App Links: the intent's data URI should carry the fragment. Confirm with
  `autoVerify` on a release-signed build and on a debug build.
- iOS Universal Links: `NSUserActivity.webpageURL` should carry the fragment. Confirm on a
  device, since the simulator does not exercise the associated-domain flow the same way.

Neither is verified in this draft. If either drops the fragment, the fallback is the query
string, which puts the user id in server logs and link-preview requests. That would reverse
decision 1 and needs an ADR.

### What the fragment does and does not protect

It keeps the code out of GitHub Pages' logs and out of messengers' link-preview crawlers,
which never send a fragment. It does **not** hide the code from the messenger: the sender
types the whole link into a chat, the same as pasting the code. The ADR should say that
plainly, so nobody reads the fragment as end-to-end privacy.

### Slices

1. **ADR** on the fragment shape and the consent flow (needed by #185 itself).
2. **Verification spike** on two devices (Android, iOS), recorded in the ADR.
3. **Website**: `website/public/.well-known/assetlinks.json` and the Apple association file,
   plus an `/invite` Astro page. The page reads the code from `location.hash` client-side
   and never sends it anywhere: no analytics on that page may read `location.hash`.
   The page is a landing page for a paid feature. See the owner question.
4. **Android manifest**: intent filter with `autoVerify` for the `/invite` path. Needs the
   release and upload certificate fingerprints.
5. **iOS**: associated domain entitlement. Blocked on TEAM_ID and the App Group setup
   (`docs/RELEASING.md` section 11), so it can only be started after those.
6. **App**: `InviteCode.toDeepLink()` emits the https form; `decode` accepts the https form
   and the plain code. Route the incoming link to Companions with the code prefilled. Add a
   pending-code holder in `MuvissApp` for the not-signed-in case, completed there, as OAuth
   completion is.
7. **Desktop and web**: paste the link into "Have a code?". `decode` already handles it once
   step 6 lands.

### Data and migrations

None. The pending code is held in memory or in a per-device settings row. Whether it needs to
survive a process kill is a question below, and only the answer decides whether a
migration is needed.

### Risks

- Fragment delivery (above).
- The pending-code holder and sign-in ordering. `OAuthRedirectCompletionTest` shows why this
  completion belongs in `MuvissApp`, not a view model.
- Link previews. The `/invite` page must render something harmless with no fragment.

### ADR needed?

**Yes**, as #185 says. The fragment choice is hard to reverse once messages with links are
in the wild.

---

## 4. Co-watch on web (#119)

Blocked on #46. Once web sign-in exists, co-watch follows the same six-target rule as every
feature (`muviss-test-and-platform-bar`):

- The cowatch data and domain modules already compile for js and wasmJs (`build` compiles
  both). What is missing is a signed-in session on web, which #46 provides.
- Web tests are disabled in the default build (`muviss.webTests=false`, `docs/EPICS.md`
  "Web exemptions"). Re-enabling them is a precondition for claiming parity. The blockers
  recorded there are #172 (the cowatch JS bundle cannot resolve `os`/`path`) and #49
  (compiler OOM under load). Open drafts #1290 and #1321 address parts of this; check them
  before starting.
- Co-watch's **sync** runs on the same session as the rest of sync, so web co-watch
  inherits web's OAuth work and nothing extra.

### Ordered work

1. Re-enable web tests for cowatch's commonTest (depends on #172, #1290, #1321).
2. Web sign-in (see the sign-in design, #46).
3. Co-watch on js and wasmJs with the same tests as the other targets.

### ADR needed?

No new ADR for co-watch on web itself. The sign-in ADR in the companion design covers the
web redirect and session storage.

---

## Questions for the owner

1. **Rooms.** Is a local, unsaved selection of Companions acceptable (no new state, ADR
   amendment only), or do you want a saved, shared room? A saved room is co-owned state and
   needs a design of its own.
2. **Ranking for three or more.** Coverage then runtime (proposed), or another ordering?
3. **Freshness.** Keep pull-only with "as of" labels (Option A), or fund a push tier
   (Option B)? B needs an ADR, APNs/FCM setup, and a privacy text change.
4. **`/invite` page.** Co-watch is paid, so the landing must not describe it. Is a bare
   fallback page with store links and a Copy button acceptable on the landing, given that
   paid features are kept off it?
5. **Pending invite across a kill.** Should a code that arrived before sign-in survive the app
   being killed? Survival needs a stored row (a migration). In-memory is simpler and loses the
   code.
6. **Glossary.** Accept "Room" and "Pool coverage" as glossary terms?
