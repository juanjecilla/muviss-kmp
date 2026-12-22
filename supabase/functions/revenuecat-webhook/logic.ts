// Pure half of the RevenueCat webhook (ADR 0019): authorization, which users
// an event concerns, and the mapping from RevenueCat's Customer Info to a
// `public.entitlement` row. No I/O here, so `deno test` covers every decision
// without a database or a network.
//
// An event is only a signal that something changed. What gets written is
// never derived from the event's own fields: the handler reads each named
// user's current Customer Info from RevenueCat's REST API
// (`GET /v1/subscribers/{app_user_id}`) and writes that (#1232). RevenueCat
// already folds every purchase that grants `sync` into one entitlement, so
// overlapping purchases, events delivered out of order or with equal
// timestamps, and a TRANSFER racing a renewal all resolve to whatever
// RevenueCat says at the moment of the read.
//
// References: RevenueCat "Event Types and Fields"
// (https://www.revenuecat.com/docs/integrations/webhooks/event-types-and-fields)
// and the REST API v1 Customer Info model
// (https://www.revenuecat.com/docs/api-v1/customer-info-model).

/** The RevenueCat entitlement identifier that unlocks sync and co-watch. */
export const SYNC_ENTITLEMENT_ID = "sync";

/**
 * Rendered by the access token hook for an active row with no end date; a
 * row written here with `expires_at: null` and `active: true` means exactly
 * that (a promotional or lifetime grant).
 *
 * `source_event_at` is the instant of the RevenueCat read the row came from
 * (Customer Info's `request_date_ms`), not the event's timestamp: the
 * `discard_stale_entitlement_event()` trigger refuses an update older than
 * the stored one, so a slower, older read can never replace a newer one.
 * `source_event` names the event that prompted the read, for diagnosis.
 */
export interface EntitlementRow {
  user_id: string;
  active: boolean;
  expires_at: string | null;
  source_event: string;
  source_event_at: string;
}

export type Plan =
  | { kind: "ignore"; reason: string }
  | { kind: "reject"; status: number; reason: string }
  /** Read these users' Customer Info from RevenueCat and write what it says. */
  | { kind: "refresh"; userIds: string[]; sourceEvent: string };

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

export function isUuid(value: unknown): value is string {
  return typeof value === "string" && UUID.test(value);
}

/** Event types after which the `sync` entitlement may have changed. */
const ACCESS_EVENTS = new Set([
  "INITIAL_PURCHASE",
  "RENEWAL",
  "UNCANCELLATION",
  "NON_RENEWING_PURCHASE",
  "PRODUCT_CHANGE",
  "SUBSCRIPTION_EXTENDED",
  "TEMPORARY_ENTITLEMENT_GRANT",
  "REFUND_REVERSED",
  // RevenueCat reports a refund as CANCELLATION (cancel_reason CUSTOMER_SUPPORT).
  // Listed in case a REFUND type is ever sent: an access event only triggers a
  // read of Customer Info, so a type that never arrives costs nothing.
  "REFUND",
  "CANCELLATION",
  "BILLING_ISSUE",
  "EXPIRATION",
]);

/**
 * SHA-256 both sides and compare the digests byte by byte without an early
 * exit, so neither the content nor the length of the secret leaks through
 * response timing.
 */
export async function authorized(
  header: string | null,
  secret: string | undefined,
): Promise<boolean> {
  if (!secret || header === null) return false;
  const enc = new TextEncoder();
  const [a, b] = await Promise.all([
    crypto.subtle.digest("SHA-256", enc.encode(header)),
    crypto.subtle.digest("SHA-256", enc.encode(secret)),
  ]);
  const x = new Uint8Array(a);
  const y = new Uint8Array(b);
  let diff = 0;
  for (let i = 0; i < x.length; i++) diff |= x[i] ^ y[i];
  return diff === 0;
}

/** `REVENUECAT_ALLOWED_ENVIRONMENTS`, comma-separated; PRODUCTION if unset. */
export function allowedEnvironments(raw: string | undefined): Set<string> {
  const list = (raw ?? "PRODUCTION")
    .split(",")
    .map((s) => s.trim().toUpperCase())
    .filter((s) => s.length > 0);
  return new Set(list.length > 0 ? list : ["PRODUCTION"]);
}

function concernsSync(event: Record<string, unknown>): boolean {
  const ids = event.entitlement_ids;
  if (Array.isArray(ids)) return ids.includes(SYNC_ENTITLEMENT_ID);
  // `entitlement_id` is deprecated but still sent; only consulted when the
  // array is absent.
  return event.entitlement_id === SYNC_ENTITLEMENT_ID;
}

/**
 * Decide which users one webhook body concerns.
 *
 * - `reject` for a body that is not a RevenueCat event, or whose
 *   `app_user_id` is not a Supabase auth uid (the client must configure
 *   RevenueCat with `appUserID = auth.uid()` before purchasing, ADR 0019).
 *   A 4xx makes RevenueCat retry and shows in its dashboard, which is the
 *   point: such an event is a client bug, not a no-op.
 * - `ignore` (answered 200) for event types that do not change access, for
 *   other entitlements, and for environments not allowed here.
 * - `refresh` names only uids the event itself carries. RevenueCat's read
 *   creates a customer it does not know, so nothing else is ever read.
 */
export function plan(body: unknown, allowedEnvs: Set<string>): Plan {
  if (typeof body !== "object" || body === null) {
    return { kind: "reject", status: 400, reason: "body is not a JSON object" };
  }
  const event = (body as Record<string, unknown>).event;
  if (typeof event !== "object" || event === null) {
    return { kind: "reject", status: 400, reason: "no event" };
  }
  const e = event as Record<string, unknown>;
  const type = e.type;
  if (typeof type !== "string") {
    return { kind: "reject", status: 400, reason: "no event.type" };
  }
  if (type === "TEST") return { kind: "ignore", reason: "TEST event" };

  const environment = typeof e.environment === "string" ? e.environment.toUpperCase() : "";
  // RevenueCat marks `environment` optional on these two. Letting one without
  // it through costs a read of Customer Info, which refuses a sandbox grant
  // on its own; a present environment that is not accepted is still ignored.
  const mayOmitEnvironment = type === "TRANSFER" || type === "TEMPORARY_ENTITLEMENT_GRANT";
  if (!(environment === "" && mayOmitEnvironment) && !allowedEnvs.has(environment)) {
    return { kind: "ignore", reason: `environment ${environment || "(none)"} not accepted` };
  }

  const id = typeof e.id === "string" ? e.id : "";
  const at = typeof e.event_timestamp_ms === "number" ? e.event_timestamp_ms : NaN;
  if (!id || !Number.isFinite(at)) {
    return { kind: "reject", status: 400, reason: "no event.id or event.event_timestamp_ms" };
  }
  const sourceEvent = `${type}:${id}`;

  if (type === "TRANSFER") {
    // A TRANSFER body need not list entitlements; when it does and `sync` is
    // not among them, the purchase that moved grants something else.
    const ids = e.entitlement_ids;
    if (Array.isArray(ids) && ids.length > 0 && !ids.includes(SYNC_ENTITLEMENT_ID)) {
      return { kind: "ignore", reason: `TRANSFER is not for entitlement ${SYNC_ENTITLEMENT_ID}` };
    }
    const uuids = (v: unknown) => (Array.isArray(v) ? v.filter(isUuid) : []);
    // Both sides are read: the source may still hold another purchase, and
    // the destination gets whatever RevenueCat now says it has.
    const userIds = [...new Set([...uuids(e.transferred_from), ...uuids(e.transferred_to)])];
    if (userIds.length === 0) {
      return { kind: "ignore", reason: "TRANSFER between no Supabase users" };
    }
    return { kind: "refresh", userIds, sourceEvent };
  }

  if (!ACCESS_EVENTS.has(type)) {
    return { kind: "ignore", reason: `${type} does not change access` };
  }
  // RevenueCat's temporary-grant sample names no entitlement; one that names
  // none may be ours, and reading it only confirms what Customer Info says.
  const namesNone = e.entitlement_ids === undefined && e.entitlement_id === undefined;
  if (!(namesNone && type === "TEMPORARY_ENTITLEMENT_GRANT") && !concernsSync(e)) {
    return { kind: "ignore", reason: `${type} is not for entitlement ${SYNC_ENTITLEMENT_ID}` };
  }

  const userId = e.app_user_id;
  if (!isUuid(userId)) {
    return { kind: "reject", status: 400, reason: "app_user_id is not a Supabase user id" };
  }
  return { kind: "refresh", userIds: [userId], sourceEvent };
}

/**
 * Customer Info that cannot be read. The message is fixed text: it never
 * carries the payload, which `index.ts` would otherwise log.
 */
export class CustomerInfoError extends Error {
  constructor(what: string) {
    super(`RevenueCat Customer Info is malformed: ${what}`);
    this.name = "CustomerInfoError";
  }
}

export type Snapshot =
  | { kind: "row"; row: EntitlementRow }
  | { kind: "skip"; reason: string };

function obj(v: unknown): Record<string, unknown> | null {
  return typeof v === "object" && v !== null && !Array.isArray(v) ? v as Record<string, unknown> : null;
}

/** Epoch ms of an ISO date, null for null/absent; throws on anything else. */
function dateMs(v: unknown, field: string): number | null {
  if (v === null || v === undefined) return null;
  const ms = typeof v === "string" ? Date.parse(v) : NaN;
  if (!Number.isFinite(ms)) throw new CustomerInfoError(field);
  return ms;
}

/**
 * Whether the purchase behind [productId] was made in the sandbox: true,
 * false, or null when Customer Info does not say.
 */
function sandboxPurchase(subscriber: Record<string, unknown>, productId: unknown, planId: unknown): boolean | null {
  if (typeof productId !== "string") return null;
  const subs = obj(subscriber.subscriptions) ?? {};
  // Google Play products are `<subscription_id>:<base_plan_id>` in RevenueCat
  // (since 2023) while the entitlement names the subscription id and, in
  // `product_plan_identifier`, the base plan; accept either keying.
  // The plan-specific key first: it is the entitlement's own purchase, and a
  // production entry under the bare id must not vouch for a sandbox plan.
  const keys = typeof planId === "string" ? [`${productId}:${planId}`, productId] : [productId];
  for (const key of keys) {
    const sub = obj(subs[key]);
    if (sub && typeof sub.is_sandbox === "boolean") return sub.is_sandbox;
  }
  const plans = Object.keys(subs).filter((k) => k.startsWith(`${productId}:`)).map((k) => obj(subs[k])?.is_sandbox);
  if (plans.length > 0) {
    if (plans.some((f) => f === true)) return true;
    if (plans.every((f) => f === false)) return false;
  }
  const non = obj(subscriber.non_subscriptions)?.[productId];
  if (Array.isArray(non) && non.length > 0) {
    const flags = non.map((p) => obj(p)?.is_sandbox);
    if (flags.some((f) => f === true)) return true;
    if (flags.every((f) => f === false)) return false;
  }
  return null;
}

/**
 * The row for [userId] from one `GET /v1/subscribers/{id}` response body.
 *
 * - No `sync` entitlement: inactive, ending at the read.
 * - `expires_date` null: active with no end (lifetime or promotional).
 * - Otherwise it ends at the later of `expires_date` and
 *   `grace_period_expires_date`, and is active if that is after the read.
 *
 * When sandbox purchases are not accepted and the purchase RevenueCat names
 * for the entitlement is a sandbox one (or Customer Info does not say), the
 * user is skipped: nothing is written, so a sandbox purchase can neither
 * grant sync for free nor lower a production grant already stored.
 */
export function rowFromCustomerInfo(
  userId: string,
  info: unknown,
  sourceEvent: string,
  allowSandbox: boolean,
): Snapshot {
  const root = obj(info);
  if (root === null) throw new CustomerInfoError("not an object");
  const readAt = root.request_date_ms;
  if (typeof readAt !== "number" || !Number.isFinite(readAt)) throw new CustomerInfoError("request_date_ms");
  const subscriber = obj(root.subscriber);
  if (subscriber === null) throw new CustomerInfoError("subscriber");
  // Absent is malformed, not "no entitlement": a partial body must not revoke.
  const entitlements = obj(subscriber.entitlements);
  if (entitlements === null) throw new CustomerInfoError("entitlements");
  const readAtIso = new Date(readAt).toISOString();

  const raw = entitlements[SYNC_ENTITLEMENT_ID];
  if (raw === undefined || raw === null) {
    return {
      kind: "row",
      row: { user_id: userId, active: false, expires_at: readAtIso, source_event: sourceEvent, source_event_at: readAtIso },
    };
  }
  const ent = obj(raw);
  if (ent === null) throw new CustomerInfoError(`entitlements.${SYNC_ENTITLEMENT_ID}`);

  if (!allowSandbox && sandboxPurchase(subscriber, ent.product_identifier, ent.product_plan_identifier) !== false) {
    return { kind: "skip", reason: "the sync entitlement is not from a production purchase" };
  }

  // Only an explicit null is "no end date"; a missing key must not grant forever.
  if (!("expires_date" in ent)) throw new CustomerInfoError("expires_date");
  const expires = dateMs(ent.expires_date, "expires_date");
  const grace = dateMs(ent.grace_period_expires_date, "grace_period_expires_date");
  let active: boolean;
  let expiresAt: string | null;
  if (expires === null) {
    active = true;
    expiresAt = null;
  } else {
    const end = grace === null ? expires : Math.max(expires, grace);
    active = end > readAt;
    expiresAt = new Date(end).toISOString();
  }
  return {
    kind: "row",
    row: { user_id: userId, active, expires_at: expiresAt, source_event: sourceEvent, source_event_at: readAtIso },
  };
}

/** Whether two reads of one user say the same. The end of a grant that is over is left out: with no entitlement it is the time of the read. */
export function sameAccess(a: Snapshot, b: Snapshot): boolean {
  if (a.kind === "skip" || b.kind === "skip") return a.kind === b.kind;
  return a.row.active === b.row.active && (!a.row.active || a.row.expires_at === b.row.expires_at);
}
