// "Delete account" (ADR 0019): the only place the service role touches a
// user's data, and it can only ever reach the caller.
//
// The user id is never taken from the request body or a query parameter. It
// is whatever GoTrue says the caller's own access token belongs to, so the
// worst a caller can do is delete themselves. Every table that holds user
// data references `auth.users(id) on delete cascade`, so deleting the auth
// user is the whole job — rows, entitlement, co-watch rows addressed to them.

export interface Deps {
  supabaseUrl: string;
  anonKey: string;
  serviceKey: string;
  fetch: typeof fetch;
  /**
   * Deadline for each outbound request. A stall throws, and `index.ts`
   * answers 500 rather than holding the caller until the runtime ends the
   * invocation.
   */
  timeoutMs?: number;
}

const REQUEST_TIMEOUT_MS = 10_000;

function json(status: number, body: Record<string, unknown>): Response {
  return new Response(JSON.stringify(body), { status, headers: { "Content-Type": "application/json" } });
}

/** The bearer token from an `Authorization` header, or null. */
export function bearer(header: string | null): string | null {
  if (header === null) return null;
  const m = /^Bearer\s+(\S+)$/i.exec(header.trim());
  return m ? m[1] : null;
}

/**
 * The `exp` and `sub` claims, read without verifying the signature, which this function cannot do without the
 * project's secret. That is safe only because the claims are used to *ask* the admin API, and a 410 deletes
 * nothing. A forged claim can at most make the forger's own device erase its own library.
 */
function tokenClaims(token: string): { exp?: unknown; sub?: unknown } | null {
  const segments = token.split(".");
  if (segments.length !== 3) return null;
  try {
    return JSON.parse(atob(segments[1].replace(/-/g, "+").replace(/_/g, "/"))) as { exp?: unknown; sub?: unknown };
  } catch {
    return null;
  }
}

/** Whether the token's `exp` claim is still in the future. */
export function tokenIsWithinExpiry(token: string, nowMs: number): boolean {
  const exp = tokenClaims(token)?.exp;
  return typeof exp === "number" && exp * 1000 > nowMs;
}

/**
 * Whether GoTrue refused a token because its user no longer exists. Only a 404 from the admin lookup of the token's
 * own `sub` says so. A revoked session, a rate limit, an expired token or a failed lookup does not.
 */
async function userIsGone(token: string, deps: Deps, base: string, timeoutMs: number): Promise<boolean> {
  const claims = tokenClaims(token);
  if (claims === null || !tokenIsWithinExpiry(token, Date.now())) return false;
  if (typeof claims.sub !== "string" || !UUID.test(claims.sub)) return false;
  const res = await deps.fetch(`${base}/auth/v1/admin/users/${claims.sub}`, {
    headers: { apikey: deps.serviceKey, Authorization: `Bearer ${deps.serviceKey}` },
    signal: AbortSignal.timeout(timeoutMs),
  });
  await res.body?.cancel();
  return res.status === 404;
}

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

export async function handle(req: Request, deps: Deps): Promise<Response> {
  if (req.method !== "POST") return json(405, { error: "method not allowed" });
  const token = bearer(req.headers.get("Authorization"));
  if (token === null) return json(401, { error: "missing bearer token" });
  // The anon/service keys are JWTs too on legacy projects; neither names a
  // user, so GoTrue refuses them below — but say so before asking it.
  if (token === deps.anonKey || token === deps.serviceKey) return json(401, { error: "not a user token" });

  const base = deps.supabaseUrl.replace(/\/$/, "");
  const timeoutMs = deps.timeoutMs ?? REQUEST_TIMEOUT_MS;

  // 1. Who is calling? GoTrue verifies the token's signature and expiry and
  //    that the session still exists.
  const who = await deps.fetch(`${base}/auth/v1/user`, {
    headers: { apikey: deps.anonKey, Authorization: `Bearer ${token}` },
    signal: AbortSignal.timeout(timeoutMs),
  });
  if (!who.ok) {
    await who.body?.cancel();
    // A GoTrue outage says nothing about the token: answering 401 would make the
    // client treat a live session as a dead one.
    if (who.status >= 500) return json(502, { error: "auth unavailable" });
    // Gone, not merely refused: an earlier call deleted the user and its response was lost (#1242). 410 lets the client
    // erase the library, so it is answered only when the admin API confirms the user does not exist. A revoked session,
    // a rate limit or an expired token stays a 401 and erases nothing. Nothing is deleted here.
    if (who.status === 401 && await userIsGone(token, deps, base, timeoutMs)) return json(410, { error: "account already deleted" });
    return json(401, { error: "invalid session" });
  }
  const user = await who.json() as { id?: unknown };
  if (typeof user.id !== "string" || !UUID.test(user.id)) return json(401, { error: "invalid session" });

  // 2. Delete exactly that user, hard (not GoTrue's soft delete, which would
  //    keep the row and so keep every cascade from firing).
  const del = await deps.fetch(`${base}/auth/v1/admin/users/${user.id}`, {
    method: "DELETE",
    headers: { apikey: deps.serviceKey, Authorization: `Bearer ${deps.serviceKey}`, "Content-Type": "application/json" },
    body: JSON.stringify({ should_soft_delete: false }),
    signal: AbortSignal.timeout(timeoutMs),
  });
  if (del.ok || del.status === 404) {
    await del.body?.cancel();
    return json(200, { deleted: user.id });
  }
  // Separate arguments, no template string: this is a log line, not a query.
  console.error("admin delete failed: HTTP", del.status, await del.text());
  return json(500, { error: "delete failed" });
}
