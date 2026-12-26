# Sync is a subscription, and the server enforces it through a claim in the token

Status: accepted (2026-10-10), not yet implemented — EPIC 32, #75.

ADR 0018 made sync a paid feature and put the check inside `SyncEngine`, but
left open what is sold, who knows that it was bought, and what happens to an
account when it changes hands or stops paying. These are the owner's answers,
from the planning session of 2026-10-10, and the reasoning that went with them.

## What is sold

A **subscription**, monthly or yearly, with a seven-day free trial on the
yearly one through the stores' own introductory offers. No lifetime purchase:
sync has a running cost per account and a one-off price would not cover it.
Prices live in the store consoles, not here. Co-watch is part of the same
entitlement and, as ADR 0022 already says, **both** Companions must hold it.

Purchases happen only where a store SDK exists: Android and iOS, through
RevenueCat's `purchases-kmp` in `:core:billing`'s `androidMain`/`iosMain`
(never `commonMain` — it publishes no web artifacts). Desktop never sells;
a desktop user signs in and is entitled because they paid on a phone. Web
stays deferred and gets no web billing in this epic.

## Who knows: RevenueCat, mirrored into Supabase

RevenueCat owns the entitlement, keyed by `appUserID = auth.uid()`. A
RevenueCat webhook calls a Supabase Edge Function, which checks a shared
secret and writes `public.entitlement(user_id, active, expires_at)`. Clients
may read their own row and nobody but that function may write it.

Amended (#1232): the function does not derive the row from the event. The
event only names the users it concerns; the function reads each one's
current Customer Info from RevenueCat's REST API with a server-side secret
key and writes that, ordered by the read's own timestamp. A single row per
user mirrored event by event could not represent two overlapping purchases,
and depended on delivery order for events with equal timestamps and for a
transfer racing a renewal. The secret key lives only in the function's
environment, never in a binary.

This is **the project's first server-side code**. ADR 0022 counted the
`discard_stale_write()` trigger as the only one and rejected a server-side
join partly because standing up a compute tier was "a larger decision than
this feature". It is the right size for this one: without a mirror, desktop
cannot know anyone paid, and the alternative — each client asking
RevenueCat's REST API — puts a RevenueCat secret in a binary.

## The server enforces it, with flat policies

The gate in `SyncEngine` keeps an honest client honest; it cannot stop a
patched one, and the anon key ships in every binary. So the server checks
too. A Supabase custom-access-token hook reads `entitlement` and stamps a
`sync_until` claim into the user's JWT, and every synced table's policy
becomes

```sql
for all
using (auth.uid() = user_id and (auth.jwt()->>'sync_until')::timestamptz > now())
with check (auth.uid() = user_id and (auth.jwt()->>'sync_until')::timestamptz > now())
```

Both clauses, and one policy per table: a `using` alone would leave an
`insert` checked against the old owner-only `with check`, so a lapsed
account could still write, and any other permissive policy left on the
table would be OR-ed in and reopen it. The pgTAP suite asserts both, and
exactly one policy per table.

That keeps ADR 0022's invariant 4 — every policy a direct comparison, no
subquery, no `security definer` — which a policy reading `entitlement`
directly would have broken on every synced table. The hook is the one place
that joins, and it runs once per token rather than once per row.

The cost is lag. A lapse takes effect when the current token expires (the
TTL, an hour), not the moment it happens; accepted, since the person paid
for that hour anyway. The other direction matters more: a purchase completes
before the webhook lands, so the client waits for its `entitlement` row to
turn active and then refreshes its session, rather than refreshing once and
reading a token that predates the payment. A push the server refuses for this
reason is `SyncOutcome.NotEntitled`, not `Failed` — it is the paywall, not an
error.

Rejected: a sanctioned exception to invariant 4 (one `exists (select … from
entitlement …)` per policy). Revocation would be immediate, but the
invariant exists because RLS is the whole access-control story, and "flat,
except" is the first step to "flat, mostly".

## When it lapses

The account's server rows are **kept and read-locked**: the policies above
stop matching, nothing is purged, and renewing resumes where it stopped, with
local edits made meanwhile merging by last-write-wins. The device's own copy
was never at risk. Only "Delete account" removes server data. Whether keeping
everything forever stays affordable is EPIC 49 (#257).

## Deleting the account

Both stores require in-app account deletion once accounts exist. Every
synced table already references `auth.users(id) on delete cascade`, and so
does `entitlement`, so deleting the user row is the whole job: the mirror
goes with it, and a later webhook for that `appUserID` is refused by the
foreign key. But only a privileged role may delete it.
EPIC 32's issue proposed a `security definer` RPC; ADR 0022's invariant 4
rules that out, so deletion is a second Edge Function, `delete-account`,
which verifies the caller's own JWT and deletes that user with the service
role. The function is the only place the service role is used for a user's
data, and it can only ever reach the caller. Play also wants a deletion path
outside the app; that is a page on the website that explains the in-app
path and offers an email request, not a second implementation.

**Deleting the account erases the device's library, when the library is the
deleted account's.** Signing out keeps it (below); deleting does not. The erase
takes the whole local library when its owner is the account being deleted: the
person asked to remove that data, and keeping a copy would make the deletion a
sign-out with extra steps. When the library belongs to another account (the
person signed in over it and has not chosen yet what to do with it, see "When
the account changes"), it is kept untouched, owner included, and only the
deleted account's server data goes (#1372, which amends the earlier rule that
erased whoever owned it: that erased another account's unsent edits).
The erase is Settings' "Delete all data", reached through the same use case,
so the two cannot diverge, and it runs only after the server confirms: a
failed call leaves the library's data alone (it can still sign the device out,
if renewing the session finds the refresh token rejected). A library that never
synced is adopted by the account before the call, as its first sync would be,
so a process killed after the server confirms cannot leave a library with no
owner for the next sign-in to take. The confirmation says which library the
call erases, before it is made. If the server confirmed and the erase then fails, the account is still
gone, so the outcome says that (`DeletedLocalDataNotErased`) rather than
reporting a failure the person would retry against an account that no longer
exists. Cancelling the caller once the server has confirmed does not stop the
erase, which runs non-cancellable like "Delete all data"; the caller gets the
cancellation rather than an outcome.

## When the account changes

**Signing out keeps the local library.** The app is offline-first and works
signed out; wiping on sign-out would punish the common case (a sign-out to
fix a token, then the same account again) to protect a rare one.

**Signing in as a different account stops and asks** — the engine already
returns `AccountChanged` and pushes nothing. A blocking dialog offers
*Replace with this account's library* (`DiscardLocalData`, the default) or
*Add this device's library to this account* (`MergeLocalDataIntoAccount`).
Cursors reset either way. Replace is the default because the dangerous
direction is the silent one: merging a shared tablet's library into the
wrong person's account cannot be undone from the device, and discarding a
local copy that is already on its own account's server costs a pull.

## Sign-in providers

Google, Apple and GitHub, on every platform. Apple because App Store
guideline 4.8 requires an equivalent privacy-preserving option once any
third-party sign-in exists; Google because it is what most Android users
have; GitHub because it already works and some users want it.

## When it ships

Everything lands dark behind ADR 0018's gates. The release workflow sets
`SYNC_ENABLED`, `SUPABASE_URL` and `SUPABASE_ANON_KEY` only once iOS is in
the App Store (EPIC 35), so Android and iOS gain sync in the same week —
"syncs across your devices" should be true for an iPhone user on day one.
`SYNC_ENTITLEMENT_OVERRIDE` is never set in a release build.

**Amended 2026-11-29 (#1158).** Release builds carry sync before the iOS listing
exists, switched off remotely (ADR 0018's amendment), so the wait is on the
switch and no longer on the build. Until a store SDK exists, access is a manual
`entitlement` row; there is no second allow-list. Serve `syncEnabled` only to builds that include the account-deletion UI
(step 5 of `docs/proposals/sync-launch-readiness.md`); a configured build
without it must never receive the switch on.

**Amended 2026-12-25 (#725).** The client side of the store SDK, decided before it was written:

- **The SDK sells; the server decides.** `purchases-kmp` is used for the paywall, purchase, restore and identity only. `EntitlementProvider` stays the server mirror, so phones, desktop and web read one truth; a purchase reaches it through the webhook, the `entitlement` row and a fresh token (`refreshAfterPurchase`). Reading `CustomerInfo` on a phone would have been a second path that could disagree with what the server accepts.
- **Identity is the signed-in user, from the first call.** The SDK is configured on the first `logIn(auth.uid)` and logged out on sign-out, never started anonymously at launch: an anonymous purchase has no row the server could attach to an account. Paywall reachable only signed in.
- **Dark twice.** A blank store key keeps the SDK out of the build; Remote Config's `paywallEnabled` (default off) keeps it unstarted in a build that carries a key. Neither says anything about what the server accepts.
- **Dev has a Test Store.** The RevenueCat Test Store lets the purchase, webhook and token round trip run against the dev Supabase before any Play or App Store product exists; the real store apps are added to the same project later (`scripts/revenuecat/setup.sh`).
- **Cost:** the SDK's dependency tree carries Google's Play Billing and Play services artifacts (allow-listed by exact coordinates) and the Amazon Appstore SDK (excluded; Google Play only). The merged release manifest gains `com.android.vending.BILLING` and nothing else.

**Amended 2026-12-26 (#1941).** Desktop and web sell too, through a browser checkout rather than a store SDK:

- **A RevenueCat Web Purchase Link, opened in the system browser.** `WebCheckoutGateway` (`:core:billing`, `commonMain`) is the default `PurchaseGateway`; the phone hosts bind their store SDK over it. It appends the signed-in Supabase user id to the link as the App User ID, so the webhook books the sale to the same account. `purchases-kmp` has no web or desktop artifact, so there is no in-app payment UI there, and no payment data ever touches the app.
- **The server still decides.** The paywall opens the link, then asks `EntitlementProvider.refreshAfterPurchase()` every five seconds for two minutes (`awaitUnlock`), and says *processing*, never *failed*, if the mirror has not caught up; "Check again" restarts the wait.
- **Dark the same two ways.** A blank `REVENUECAT_WEB_CHECKOUT_URL` makes the gateway unavailable; Remote Config's `paywallEnabled` gates it in a build that carries a link. A link that is not plain `https` (or carries its own query or fragment) is treated as blank.
- **Cost:** the checkout is a hosted page on a RevenueCat or payment-provider domain, so the app sends the user there with only their account id in the URL. That id is already the key the server mirrors by. Tax and the payment provider are configured on RevenueCat's side, not in this repo.

