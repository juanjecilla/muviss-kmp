// deno test supabase/functions  (see docs/SYNC.md "Entitlement")
import { assert, assertEquals, assertRejects } from "jsr:@std/assert@1.0.13";
import { bearer, handle, tokenIsWithinExpiry } from "./handler.ts";

const UID = "00000000-0000-0000-0000-0000000000a1";

interface Call {
  url: string;
  method: string;
  auth: string | null;
}

function fakeFetch(userStatus: number, userBody: unknown, deleteStatus = 200, adminLookupStatus = 200) {
  const calls: Call[] = [];
  const f = ((input: string | URL | Request, init?: RequestInit) => {
    const url = String(input);
    const headers = new Headers(init?.headers);
    calls.push({ url, method: init?.method ?? "GET", auth: headers.get("Authorization") });
    if (url.endsWith("/auth/v1/user")) {
      return Promise.resolve(new Response(JSON.stringify(userBody), { status: userStatus }));
    }
    if (url.includes("/auth/v1/admin/users/") && (init?.method ?? "GET") === "GET") {
      return Promise.resolve(new Response("{}", { status: adminLookupStatus }));
    }
    return Promise.resolve(new Response("{}", { status: deleteStatus }));
  }) as typeof fetch;
  return { f, calls };
}

function deps(f: typeof fetch) {
  return { supabaseUrl: "http://local/", anonKey: "anon-key", serviceKey: "service-key", fetch: f };
}

function req(auth: string | null, body: unknown = {}, method = "POST") {
  const headers = new Headers();
  if (auth !== null) headers.set("Authorization", auth);
  return new Request("http://local/delete-account", {
    method,
    headers,
    body: method === "POST" ? JSON.stringify(body) : undefined,
  });
}

Deno.test("bearer parses only a Bearer token", () => {
  assertEquals(bearer("Bearer abc"), "abc");
  assertEquals(bearer("bearer abc"), "abc");
  assertEquals(bearer("abc"), null);
  assertEquals(bearer("Bearer "), null);
  assertEquals(bearer(null), null);
});

Deno.test("deletes exactly the user the token resolves to, ignoring the body", async () => {
  const { f, calls } = fakeFetch(200, { id: UID });
  const res = await handle(req("Bearer user-jwt", { user_id: "00000000-0000-0000-0000-0000000000ff" }), deps(f));
  assertEquals(res.status, 200);
  assertEquals(calls.length, 2);
  assertEquals(calls[0], { url: "http://local/auth/v1/user", method: "GET", auth: "Bearer user-jwt" });
  assertEquals(calls[1], { url: `http://local/auth/v1/admin/users/${UID}`, method: "DELETE", auth: "Bearer service-key" });
});

Deno.test("no token, the anon key or the service key never reach the admin API", async () => {
  for (const auth of [null, "Bearer anon-key", "Bearer service-key", "Basic x"]) {
    const { f, calls } = fakeFetch(200, { id: UID });
    const res = await handle(req(auth), deps(f));
    assertEquals(res.status, 401, String(auth));
    assertEquals(calls.length, 0, String(auth));
  }
});

Deno.test("a token GoTrue refuses deletes nothing", async () => {
  const { f, calls } = fakeFetch(401, { msg: "invalid JWT" });
  const res = await handle(req("Bearer forged"), deps(f));
  assertEquals(res.status, 401);
  assertEquals(calls.length, 1);
});

Deno.test("a GoTrue outage is a 502, not an invalid session, and deletes nothing", async () => {
  for (const status of [500, 503]) {
    const { f, calls } = fakeFetch(status, { msg: "upstream" });
    const res = await handle(req("Bearer x"), deps(f));
    assertEquals(res.status, 502, String(status));
    assertEquals(calls.length, 1, String(status));
  }
});

Deno.test("a user payload without a uuid deletes nothing", async () => {
  const { f, calls } = fakeFetch(200, { id: "../users" });
  const res = await handle(req("Bearer x"), deps(f));
  assertEquals(res.status, 401);
  assertEquals(calls.length, 1);
});

Deno.test("an admin failure is a 500, an already-gone user is a 200", async () => {
  assertEquals((await handle(req("Bearer x"), deps(fakeFetch(200, { id: UID }, 500).f))).status, 500);
  assertEquals((await handle(req("Bearer x"), deps(fakeFetch(200, { id: UID }, 404).f))).status, 200);
});

Deno.test("only POST", async () => {
  const { f, calls } = fakeFetch(200, { id: UID });
  assertEquals((await handle(req("Bearer x", null, "GET"), deps(f))).status, 405);
  assertEquals(calls.length, 0);
});

Deno.test("every outbound request has a deadline", async () => {
  const signals: (AbortSignal | null | undefined)[] = [];
  const f = ((input: string | URL | Request, init?: RequestInit) => {
    signals.push(init?.signal);
    const body = String(input).endsWith("/auth/v1/user") ? JSON.stringify({ id: UID }) : "{}";
    return Promise.resolve(new Response(body, { status: 200 }));
  }) as typeof fetch;
  assertEquals((await handle(req("Bearer x"), deps(f))).status, 200);
  assertEquals(signals.length, 2);
  assert(signals.every((x) => x instanceof AbortSignal));
});

Deno.test("a stalled GoTrue fails instead of hanging", async () => {
  const stalled =
    ((_input: string | URL | Request, init?: RequestInit) =>
      new Promise<Response>((_, reject) => init?.signal?.addEventListener("abort", () => reject(init.signal!.reason)))) as typeof fetch;
  await assertRejects(() => handle(req("Bearer x"), { ...deps(stalled), timeoutMs: 5 }));
});

/** An unsigned JWT with the given payload: enough for the `exp` read, which does not verify. */
function jwt(payload: Record<string, unknown>): string {
  const enc = (o: unknown) => btoa(JSON.stringify(o)).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
  return `${enc({ alg: "none" })}.${enc(payload)}.sig`;
}

Deno.test("a live token whose user is gone answers 410 and deletes nothing", async () => {
  const { f, calls } = fakeFetch(401, { msg: "User not found" }, 200, 404);
  const token = jwt({ sub: UID, exp: Math.floor(Date.now() / 1000) + 600 });
  const res = await handle(req(`Bearer ${token}`), deps(f));
  assertEquals(res.status, 410);
  assertEquals(calls.filter((c) => c.method === "DELETE").length, 0, "no delete was attempted");
});

Deno.test("a live token whose user still exists is a 401, never a 410, so the client keeps its library", async () => {
  // A revoked session or a password change: GoTrue refuses the token, the user is still there.
  const { f } = fakeFetch(401, { msg: "session_not_found" }, 200, 200);
  const token = jwt({ sub: UID, exp: Math.floor(Date.now() / 1000) + 600 });
  assertEquals((await handle(req(`Bearer ${token}`), deps(f))).status, 401);
});

Deno.test("a rate limit or forbidden answer from GoTrue is never a 410", async () => {
  const token = jwt({ sub: UID, exp: Math.floor(Date.now() / 1000) + 600 });
  for (const status of [403, 429]) {
    const { f, calls } = fakeFetch(status, { msg: "slow down" }, 200, 404);
    const res = await handle(req(`Bearer ${token}`), deps(f));
    assert(res.status !== 410, `GoTrue ${status} must not read as a deletion`);
    assertEquals(calls.filter((c) => c.url.includes("/admin/users/")).length, 0, "and no lookup is made for it");
  }
});

Deno.test("an expired token refused by GoTrue is still 401", async () => {
  const { f } = fakeFetch(401, { msg: "invalid JWT" });
  const token = jwt({ sub: UID, exp: Math.floor(Date.now() / 1000) - 600 });
  assertEquals((await handle(req(`Bearer ${token}`), deps(f))).status, 401);
});

Deno.test("tokenIsWithinExpiry reads exp and refuses anything malformed", () => {
  const nowMs = 1_000_000;
  assert(tokenIsWithinExpiry(jwt({ exp: 1_001 }), nowMs));
  assert(!tokenIsWithinExpiry(jwt({ exp: 1_000 }), nowMs));
  assert(!tokenIsWithinExpiry(jwt({}), nowMs));
  assert(!tokenIsWithinExpiry("not-a-jwt", nowMs));
  assertEquals(tokenIsWithinExpiry("a.%%%.c", nowMs), false);
});
