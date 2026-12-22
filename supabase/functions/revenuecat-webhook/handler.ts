// The request half of the RevenueCat webhook. Storage and RevenueCat are
// injected so the tests can drive it without a database or a network;
// `index.ts` binds them to PostgREST (service role) and RevenueCat's REST API.
import { allowedEnvironments, authorized, type EntitlementRow, plan, rowFromCustomerInfo, sameAccess, type Snapshot } from "./logic.ts";

export interface EntitlementStore {
  /**
   * Upsert on `user_id`. Returns false when a row names a user that no longer
   * exists (a deleted account), which is answered 200: retrying cannot help.
   */
  upsert(rows: EntitlementRow[]): Promise<boolean>;
}

export interface RevenueCat {
  /**
   * The body of `GET /v1/subscribers/{appUserId}`. Throws on a timeout, a
   * non-2xx answer or a body that is not JSON, with a message that carries
   * neither the key nor the body.
   */
  customerInfo(appUserId: string): Promise<unknown>;
}

export interface Deps {
  secret: string | undefined;
  allowedEnvironments: string | undefined;
  store: EntitlementStore;
  /** Null when `REVENUECAT_SECRET_API_KEY` is not set. */
  revenueCat: RevenueCat | null;
}

function json(status: number, body: Record<string, unknown>): Response {
  return new Response(JSON.stringify(body), { status, headers: { "Content-Type": "application/json" } });
}

export async function handle(req: Request, deps: Deps): Promise<Response> {
  if (req.method !== "POST") return json(405, { error: "method not allowed" });
  // Misconfigured, not unauthorized: a 5xx makes RevenueCat retry once the
  // setting is in place, where a 401 would read as RevenueCat's mistake.
  if (!deps.secret) {
    console.error("REVENUECAT_WEBHOOK_SECRET is not set");
    return json(500, { error: "not configured" });
  }
  if (deps.revenueCat === null) {
    console.error("REVENUECAT_SECRET_API_KEY is not set");
    return json(500, { error: "not configured" });
  }
  if (!(await authorized(req.headers.get("Authorization"), deps.secret))) {
    return json(401, { error: "unauthorized" });
  }

  let body: unknown;
  try {
    body = await req.json();
  } catch {
    return json(400, { error: "body is not JSON" });
  }

  const envs = allowedEnvironments(deps.allowedEnvironments);
  const p = plan(body, envs);
  switch (p.kind) {
    case "reject":
      console.warn(`rejected: ${p.reason}`);
      return json(p.status, { error: p.reason });
    case "ignore":
      return json(200, { ignored: p.reason });
    case "refresh": {
      // Every read before any write: if one fails, the whole event is
      // answered 500 (RevenueCat retries it) and nothing is written.
      const snapshots = await settledSnapshots(deps.revenueCat, p.userIds, p.sourceEvent, envs.has("SANDBOX"));
      const rows: EntitlementRow[] = [];
      const skipped: string[] = [];
      for (const s of snapshots) {
        if (s.kind === "row") rows.push(s.row);
        else {
          // Fixed text and the event id only, so a systematic skip shows up.
          console.warn(`skipped a user for ${p.sourceEvent}: ${s.reason}`);
          skipped.push(s.reason);
        }
      }
      if (rows.length === 0) return json(200, { ignored: skipped[0] ?? "nothing to write" });
      const applied = await upsertEach(deps.store, rows);
      return json(200, applied > 0 ? { applied } : { ignored: "user no longer exists" });
    }
  }
}

/** Passes over a transfer's users before giving up; RevenueCat then retries the event. */
const MAX_PASSES = 3;

/**
 * Each user's current entitlement. RevenueCat has no read that covers two
 * users, so a purchase that moves between the reads of a TRANSFER would show
 * on both sides, or on neither (#1232). Several users are therefore read until
 * two passes in a row agree, which means the answers held at the same moment.
 */
async function settledSnapshots(rc: RevenueCat, userIds: string[], sourceEvent: string, allowSandbox: boolean): Promise<Snapshot[]> {
  const pass = async () => {
    const infos = await Promise.all(userIds.map((u) => rc.customerInfo(u)));
    return userIds.map((u, i) => rowFromCustomerInfo(u, infos[i], sourceEvent, allowSandbox));
  };
  let last = await pass();
  if (userIds.length === 1) return last;
  for (let n = 2; n <= MAX_PASSES; n++) {
    const next = await pass();
    if (next.every((s, i) => sameAccess(s, last[i]))) return next;
    last = next;
  }
  throw new Error("RevenueCat's answer for a transfer kept changing");
}

/**
 * Upsert the rows as one batch and, when that is refused because a user no
 * longer exists, one row at a time: a single deleted account in a TRANSFER
 * must not cost every other side its update. Returns how many rows landed.
 */
async function upsertEach(store: EntitlementStore, rows: EntitlementRow[]): Promise<number> {
  if (await store.upsert(rows)) return rows.length;
  if (rows.length === 1) return 0;
  let applied = 0;
  for (const row of rows) {
    if (await store.upsert([row])) applied++;
  }
  return applied;
}

/** Deadline for each outbound request, well inside an Edge Function's run time. */
export const REQUEST_TIMEOUT_MS = 10_000;

const REVENUECAT_API = "https://api.revenuecat.com/v1";

/**
 * RevenueCat's REST API v1 with a secret key. `GET /subscribers/{id}` creates
 * a customer RevenueCat does not know (answering 201), which is why the
 * webhook only ever reads uids an event named. No `X-Platform` header: this
 * is an informational read and must not move the customer's `last_seen`.
 */
export function revenueCatClient(
  apiKey: string,
  fetchFn: typeof fetch = fetch,
  timeoutMs: number = REQUEST_TIMEOUT_MS,
): RevenueCat {
  return {
    async customerInfo(appUserId) {
      // A stall throws, and `index.ts` answers 500 so RevenueCat retries.
      const res = await fetchFn(`${REVENUECAT_API}/subscribers/${encodeURIComponent(appUserId)}`, {
        headers: { Authorization: `Bearer ${apiKey}`, Accept: "application/json" },
        signal: AbortSignal.timeout(timeoutMs),
      });
      if (!res.ok) {
        await res.body?.cancel();
        throw new Error(`RevenueCat customer read failed: HTTP ${res.status}`);
      }
      try {
        return await res.json();
      } catch {
        throw new Error("RevenueCat customer read failed: body is not JSON");
      }
    },
  };
}

/** PostgREST-backed store, authenticated as the service role (bypasses RLS). */
export function postgrestStore(
  supabaseUrl: string,
  serviceKey: string,
  fetchFn: typeof fetch = fetch,
  timeoutMs: number = REQUEST_TIMEOUT_MS,
): EntitlementStore {
  const base = `${supabaseUrl.replace(/\/$/, "")}/rest/v1/entitlement`;
  const headers = {
    apikey: serviceKey,
    Authorization: `Bearer ${serviceKey}`,
    "Content-Type": "application/json",
  };
  return {
    async upsert(rows) {
      const res = await fetchFn(`${base}?on_conflict=user_id`, {
        method: "POST",
        headers: { ...headers, Prefer: "resolution=merge-duplicates,return=minimal" },
        body: JSON.stringify(rows),
        // A stall throws, and `index.ts` answers 500 so RevenueCat retries.
        signal: AbortSignal.timeout(timeoutMs),
      });
      if (res.ok) return true;
      const text = await res.text();
      // 23503: foreign_key_violation — the auth user was deleted.
      if (res.status === 409 && text.includes("23503")) return false;
      // Only the SQLSTATE: PostgREST's message can quote the row.
      const code = /"code"\s*:\s*"([0-9A-Z]{5}|PGRST\d+)"/.exec(text)?.[1] ?? "unknown";
      throw new Error(`entitlement upsert failed: HTTP ${res.status} code ${code}`);
    },
  };
}
