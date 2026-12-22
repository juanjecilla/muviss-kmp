// deno test supabase/functions  (see docs/SYNC.md "Entitlement")
import { assert, assertEquals, assertRejects } from "jsr:@std/assert@1.0.13";
import { type EntitlementStore, handle, postgrestStore, type RevenueCat, revenueCatClient } from "./handler.ts";
import type { EntitlementRow } from "./logic.ts";
import { customerInfo, ev, EXP, iso, READ, T, U1, U2 } from "./test_fixtures.ts";

/** Stands in for a RevenueCat secret key; deliberately not key-shaped. */
const KEY = "placeholder-revenuecat-key";

function fakeStore(upsertResult: boolean | ((rows: EntitlementRow[]) => boolean) = true) {
  const writes: EntitlementRow[] = [];
  const store: EntitlementStore = {
    upsert: (rows) => {
      const ok = typeof upsertResult === "function" ? upsertResult(rows) : upsertResult;
      if (ok) writes.push(...rows);
      return Promise.resolve(ok);
    },
  };
  return { store, writes };
}

/** RevenueCat answering per uid; a missing uid is a failed read. */
function fakeRevenueCat(byUser: Record<string, unknown>) {
  const reads: string[] = [];
  const rc: RevenueCat = {
    customerInfo: (u) => {
      reads.push(u);
      return u in byUser ? Promise.resolve(byUser[u]) : Promise.reject(new Error("RevenueCat customer read failed: HTTP 503"));
    },
  };
  return { rc, reads };
}

function req(body: unknown, auth: string | null = "s3cret", method = "POST") {
  const headers = new Headers({ "Content-Type": "application/json" });
  if (auth !== null) headers.set("Authorization", auth);
  return new Request("http://local/revenuecat-webhook", {
    method,
    headers,
    body: method === "POST" ? JSON.stringify(body) : undefined,
  });
}

function deps(store: EntitlementStore, revenueCat: RevenueCat | null, allowedEnvironments?: string) {
  return { secret: "s3cret", allowedEnvironments, store, revenueCat };
}

Deno.test("handle: refuses a wrong secret before reading or writing", async () => {
  const { store, writes } = fakeStore();
  const { rc, reads } = fakeRevenueCat({ [U1]: customerInfo() });
  assertEquals((await handle(req(ev({ type: "RENEWAL" }), "wrong"), deps(store, rc))).status, 401);
  assertEquals([writes.length, reads.length], [0, 0]);
});

Deno.test("handle: 500 when the webhook secret or the RevenueCat key is not configured", async () => {
  const { store, writes } = fakeStore();
  const { rc } = fakeRevenueCat({ [U1]: customerInfo() });
  assertEquals((await handle(req(ev({ type: "RENEWAL" })), { ...deps(store, rc), secret: "" })).status, 500);
  assertEquals((await handle(req(ev({ type: "RENEWAL" })), deps(store, null))).status, 500);
  assertEquals(writes.length, 0);
});

Deno.test("handle: writes what RevenueCat says now, not what the event says", async () => {
  // The event still claims a grant until EXP; RevenueCat says it has ended.
  const { store, writes } = fakeStore();
  const { rc, reads } = fakeRevenueCat({ [U1]: customerInfo({ sync: { expires_date: iso(T), product_identifier: "sync_monthly" } }) });
  const res = await handle(req(ev({ type: "RENEWAL", expiration_at_ms: EXP })), deps(store, rc));
  assertEquals(res.status, 200);
  assertEquals(await res.json(), { applied: 1 });
  assertEquals(reads, [U1]);
  assertEquals(writes, [{ user_id: U1, active: false, expires_at: iso(T), source_event: "RENEWAL:evt-1", source_event_at: iso(READ) }]);
});

Deno.test("handle: an expiration of one purchase keeps the grant another purchase holds", async () => {
  const { store, writes } = fakeStore();
  const { rc } = fakeRevenueCat({
    [U1]: customerInfo({
      sync: { expires_date: iso(EXP), product_identifier: "sync_yearly" },
      subscriptions: { sync_monthly: { is_sandbox: false }, sync_yearly: { is_sandbox: false } },
    }),
  });
  await handle(req(ev({ type: "EXPIRATION", expiration_at_ms: T })), deps(store, rc));
  assertEquals(writes.map((w) => [w.active, w.expires_at]), [[true, iso(EXP)]]);
});

Deno.test("handle: a failed RevenueCat read fails the event and writes nothing", async () => {
  const { store, writes } = fakeStore();
  const { rc } = fakeRevenueCat({});
  await assertRejects(() => handle(req(ev({ type: "RENEWAL" })), deps(store, rc)));
  assertEquals(writes.length, 0);
});

Deno.test("handle: malformed Customer Info fails the event and writes nothing", async () => {
  const { store, writes } = fakeStore();
  const { rc } = fakeRevenueCat({ [U1]: { subscriber: {} } });
  await assertRejects(() => handle(req(ev({ type: "RENEWAL" })), deps(store, rc)));
  assertEquals(writes.length, 0);
});

Deno.test("handle: a transfer writes both sides from RevenueCat", async () => {
  const { store, writes } = fakeStore();
  const { rc, reads } = fakeRevenueCat({ [U1]: customerInfo({ sync: null }), [U2]: customerInfo() });
  const res = await handle(req(ev({ type: "TRANSFER", transferred_from: [U1], transferred_to: [U2] })), deps(store, rc));
  assertEquals(await res.json(), { applied: 2 });
  // Two passes, because one cannot show that both answers held at the same moment.
  assertEquals(reads.sort(), [U1, U1, U2, U2]);
  assertEquals(writes.map((w) => [w.user_id, w.active, w.expires_at]), [
    [U1, false, iso(READ)],
    [U2, true, iso(EXP)],
  ]);
});

Deno.test("handle: a transfer with one failed read writes neither side", async () => {
  const { store, writes } = fakeStore();
  const { rc } = fakeRevenueCat({ [U2]: customerInfo() });
  await assertRejects(() => handle(req(ev({ type: "TRANSFER", transferred_from: [U1], transferred_to: [U2] })), deps(store, rc)));
  assertEquals(writes.length, 0);
});

Deno.test("handle: a deleted user in a transfer does not drop the other rows", async () => {
  // Like PostgREST: one foreign-key violation rejects the whole batch.
  const { store, writes } = fakeStore((rows) => !rows.some((r) => r.user_id === U1));
  const { rc } = fakeRevenueCat({ [U1]: customerInfo({ sync: null }), [U2]: customerInfo() });
  const res = await handle(req(ev({ type: "TRANSFER", transferred_from: [U1], transferred_to: [U2] })), deps(store, rc));
  assertEquals(res.status, 200);
  assertEquals(await res.json(), { applied: 1 });
  assertEquals(writes.map((w) => w.user_id), [U2]);
});

Deno.test("handle: answers 200 for a deleted user", async () => {
  const { store } = fakeStore(false);
  const { rc } = fakeRevenueCat({ [U1]: customerInfo() });
  const res = await handle(req(ev({ type: "RENEWAL" })), deps(store, rc));
  assertEquals(res.status, 200);
  assertEquals((await res.json()).ignored, "user no longer exists");
});

Deno.test("handle: a sandbox grant writes nothing unless sandbox is accepted", async () => {
  const sandbox = customerInfo({ subscriptions: { sync_monthly: { is_sandbox: true } } });
  const prod = fakeStore();
  const res = await handle(req(ev({ type: "RENEWAL" })), deps(prod.store, fakeRevenueCat({ [U1]: sandbox }).rc));
  assertEquals(res.status, 200);
  assertEquals(prod.writes.length, 0);
  const both = fakeStore();
  await handle(req(ev({ type: "RENEWAL" })), deps(both.store, fakeRevenueCat({ [U1]: sandbox }).rc, "SANDBOX,PRODUCTION"));
  assertEquals(both.writes.length, 1);
});

Deno.test("handle: unknown types are 200 and read nothing, non-POST is 405", async () => {
  const { store, writes } = fakeStore();
  const { rc, reads } = fakeRevenueCat({ [U1]: customerInfo() });
  assertEquals((await handle(req(ev({ type: "NEW_THING" })), deps(store, rc))).status, 200);
  assertEquals((await handle(req(null, "s3cret", "GET"), deps(store, rc))).status, 405);
  assertEquals([writes.length, reads.length], [0, 0]);
});

// ------------------------------------------- Order and overlap (#1232) ---

/**
 * The table as `discard_stale_entitlement_event()` keeps it: one row per user,
 * and an update strictly older than the stored one is dropped. pgTAP pins the
 * real trigger (`sync_entitlement.test.sql`).
 */
function fakeTable() {
  const rows = new Map<string, EntitlementRow>();
  const store: EntitlementStore = {
    upsert: (incoming) => {
      for (const row of incoming) {
        const old = rows.get(row.user_id);
        if (!old || Date.parse(row.source_event_at) >= Date.parse(old.source_event_at)) rows.set(row.user_id, row);
      }
      return Promise.resolve(true);
    },
  };
  const access = (u: string) => [rows.get(u)?.active, rows.get(u)?.expires_at];
  return { store, access };
}

/** RevenueCat as it changes: each read answers the state at that moment, stamped with a clock that moves on. */
function liveRevenueCat(state: Record<string, Record<string, unknown> | null>) {
  let now = READ;
  const rc: RevenueCat = {
    customerInfo: (u) =>
      Promise.resolve(customerInfo({
        readAt: now++,
        sync: state[u],
        subscriptions: { sync_monthly: { is_sandbox: false }, sync_yearly: { is_sandbox: false } },
      })),
  };
  return { rc, state };
}

const monthly = { expires_date: iso(T), product_identifier: "sync_monthly" };
const yearly = { expires_date: iso(EXP), product_identifier: "sync_yearly" };
const LATER = EXP + 86_400_000;
const renewed = { ...yearly, expires_date: iso(LATER) };

Deno.test("two events with the same timestamp leave the same row in either order", async () => {
  // The monthly plan ended as the yearly one began; both events carry T.
  const expiration = ev({ type: "EXPIRATION", id: "evt-a", expiration_at_ms: T });
  const purchase = ev({ type: "INITIAL_PURCHASE", id: "evt-b", expiration_at_ms: EXP });
  for (const order of [[expiration, purchase], [purchase, expiration]]) {
    const { store, access } = fakeTable();
    const { rc } = liveRevenueCat({ [U1]: yearly });
    for (const event of order) assertEquals((await handle(req(event), deps(store, rc))).status, 200);
    assertEquals(access(U1), [true, iso(EXP)]);
  }
});

Deno.test("overlapping purchases: access lasts until the last one ends", async () => {
  const { store, access } = fakeTable();
  const { rc, state } = liveRevenueCat({ [U1]: yearly });
  await handle(req(ev({ type: "EXPIRATION", id: "evt-a", expiration_at_ms: T })), deps(store, rc));
  assertEquals(access(U1), [true, iso(EXP)]);

  state[U1] = monthly;
  await handle(req(ev({ type: "EXPIRATION", id: "evt-b" })), deps(store, rc));
  assertEquals(access(U1), [false, iso(T)]);
});

Deno.test("a renewal racing a transfer: the destination keeps the renewed expiry, whichever writes last", async () => {
  for (const transferWritesLast of [true, false]) {
    const { store, access } = fakeTable();
    const { rc, state } = liveRevenueCat({ [U1]: null, [U2]: yearly });

    // The transfer has read both sides and is held just before its write.
    let release = () => {};
    const held = new Promise<void>((r) => release = r);
    let atWrite = () => {};
    const readsDone = new Promise<void>((r) => atWrite = r);
    const slow: EntitlementStore = {
      upsert: async (rows) => {
        atWrite();
        await held;
        return store.upsert(rows);
      },
    };
    const transfer = handle(req(ev({ type: "TRANSFER", transferred_from: [U1], transferred_to: [U2] })), deps(slow, rc));
    await readsDone;

    // The moved purchase renews in that gap, and its own event arrives.
    state[U2] = renewed;
    const renew = () => handle(req(ev({ type: "RENEWAL", id: "evt-2", app_user_id: U2 })), deps(store, rc));
    if (transferWritesLast) {
      await renew();
      release();
      await transfer;
    } else {
      release();
      await transfer;
      await renew();
    }

    assertEquals(access(U2), [true, iso(LATER)]);
    assertEquals(access(U1)[0], false);
  }
});

/** Moves the purchase from U1 to U2 right after the first read, so the two reads of the first pass straddle it. */
function transferDuringFirstPass(): RevenueCat {
  const { rc, state } = liveRevenueCat({ [U1]: yearly, [U2]: null });
  let reads = 0;
  return {
    customerInfo: async (u) => {
      const info = await rc.customerInfo(u);
      if (++reads === 1) Object.assign(state, { [U1]: null, [U2]: yearly });
      return info;
    },
  };
}

Deno.test("a transfer applied between the two reads never leaves both sides, or neither, with access", async () => {
  // The second event is about an earlier move, U2 to U1, still being read as the purchase moves back.
  for (const [from, to] of [[U1, U2], [U2, U1]]) {
    const { store, access } = fakeTable();
    const rc = transferDuringFirstPass();
    const res = await handle(req(ev({ type: "TRANSFER", transferred_from: [from], transferred_to: [to] })), deps(store, rc));
    assertEquals(res.status, 200);
    assertEquals([access(U1)[0], access(U2)], [false, [true, iso(EXP)]]);
  }
});

Deno.test("a transfer whose sides keep changing writes nothing, so RevenueCat retries it", async () => {
  const { store, writes } = fakeStore();
  let expires = EXP;
  const rc: RevenueCat = {
    customerInfo: () => Promise.resolve(customerInfo({ sync: { ...monthly, expires_date: iso(expires += 1_000) } })),
  };
  await assertRejects(() => handle(req(ev({ type: "TRANSFER", transferred_from: [U1], transferred_to: [U2] })), deps(store, rc)));
  assertEquals(writes.length, 0);
});

Deno.test("an event about one user is answered with one read", async () => {
  const { store } = fakeTable();
  const { rc, reads } = fakeRevenueCat({ [U1]: customerInfo() });
  await handle(req(ev({ type: "RENEWAL" })), deps(store, rc));
  assertEquals(reads, [U1]);
});

// ------------------------------------------------------ RevenueCat client ---

function recordingFetch(status: number, body: string) {
  const calls: { url: string; init?: RequestInit }[] = [];
  const f = ((input: string | URL | Request, init?: RequestInit) => {
    calls.push({ url: String(input), init });
    return Promise.resolve(new Response(body, { status }));
  }) as typeof fetch;
  return { f, calls };
}

const stalled =
  ((_input: string | URL | Request, init?: RequestInit) =>
    new Promise<Response>((_, reject) => init?.signal?.addEventListener("abort", () => reject(init.signal!.reason)))) as typeof fetch;

Deno.test("revenueCatClient: reads one subscriber with the secret key and a deadline", async () => {
  const { f, calls } = recordingFetch(200, JSON.stringify(customerInfo()));
  const info = await revenueCatClient(KEY, f).customerInfo(U1);
  assertEquals((info as { request_date_ms: number }).request_date_ms, READ);
  assertEquals(calls.length, 1);
  assertEquals(calls[0].url, `https://api.revenuecat.com/v1/subscribers/${U1}`);
  const headers = new Headers(calls[0].init?.headers);
  assertEquals(headers.get("Authorization"), `Bearer ${KEY}`);
  // An informational read: never move the customer's last_seen.
  assertEquals(headers.get("X-Platform"), null);
  assertEquals(calls[0].init?.method ?? "GET", "GET");
  assert(calls[0].init?.signal instanceof AbortSignal);
});

Deno.test("revenueCatClient: encodes the id", async () => {
  const { f, calls } = recordingFetch(200, "{}");
  await revenueCatClient(KEY, f).customerInfo("a/b c");
  assertEquals(calls[0].url, "https://api.revenuecat.com/v1/subscribers/a%2Fb%20c");
});

Deno.test("revenueCatClient: failures throw without the key or the body", async () => {
  const SENTINEL = "payload-sentinel";
  for (const [status, body] of [[401, SENTINEL], [429, SENTINEL], [500, SENTINEL], [200, `not json ${SENTINEL}`]] as const) {
    const e = await assertRejects(() => revenueCatClient(KEY, recordingFetch(status, body).f).customerInfo(U1));
    const message = (e as Error).message;
    assert(!message.includes(SENTINEL) && !message.includes(KEY), message);
  }
});

Deno.test("revenueCatClient: a stalled read fails instead of hanging", async () => {
  await assertRejects(() => revenueCatClient(KEY, stalled, 5).customerInfo(U1));
});

Deno.test("no failure path logs the key or the Customer Info", async () => {
  const SENTINEL = "payload-sentinel";
  const logged: string[] = [];
  const saved = { error: console.error, warn: console.warn, log: console.log, info: console.info };
  const capture = (...args: unknown[]) => logged.push(args.map(String).join(" "));
  console.error =
    console.warn =
    console.log =
    console.info =
      capture;
  try {
    const leaky = { ...customerInfo(), request_date_ms: SENTINEL };
    const cases: [RevenueCat | null, EntitlementStore][] = [
      [null, fakeStore().store],
      [revenueCatClient(KEY, recordingFetch(500, SENTINEL).f), fakeStore().store],
      [revenueCatClient(KEY, recordingFetch(200, JSON.stringify(leaky)).f), fakeStore().store],
      [revenueCatClient(KEY, stalled, 5), fakeStore().store],
      [
        revenueCatClient(
          KEY,
          recordingFetch(200, JSON.stringify(customerInfo({ subscriptions: { sync_monthly: { is_sandbox: true, note: SENTINEL } } }))).f,
        ),
        fakeStore().store,
      ],
      [
        revenueCatClient(KEY, recordingFetch(200, JSON.stringify(customerInfo())).f),
        postgrestStore("http://local", "service-key", recordingFetch(400, `{"code":"22P02","message":"${SENTINEL}"}`).f),
      ],
    ];
    for (const [rc, store] of cases) {
      try {
        await handle(req(ev({ type: "RENEWAL" })), deps(store, rc));
      } catch (e) {
        // What `index.ts` logs.
        capture(e instanceof Error ? e.message : String(e));
      }
    }
  } finally {
    Object.assign(console, saved);
  }
  assert(logged.length >= 6, logged.join("\n"));
  assert(logged.some((l) => l.startsWith("skipped a user for RENEWAL:evt-1")), logged.join("\n"));
  for (const line of logged) assert(!line.includes(KEY) && !line.includes(SENTINEL), line);
});

// --------------------------------------------------------- PostgREST store ---

Deno.test("postgrestStore: every request has a deadline", async () => {
  const { f, calls } = recordingFetch(201, "");
  await postgrestStore("http://local", "service-key", f).upsert([]);
  assertEquals(calls.length, 1);
  assert(calls[0].init?.signal instanceof AbortSignal);
});

Deno.test("postgrestStore: a stalled request fails instead of hanging", async () => {
  await assertRejects(() => postgrestStore("http://local", "service-key", stalled, 5).upsert([]));
});

Deno.test("postgrestStore: a deleted user is false, other failures throw the SQLSTATE only", async () => {
  assertEquals(await postgrestStore("http://local", "k", recordingFetch(409, `{"code":"23503"}`).f).upsert([]), false);
  const e = await assertRejects(() =>
    postgrestStore("http://local", "k", recordingFetch(400, `{"code":"22P02","message":"row"}`).f).upsert([])
  );
  assertEquals((e as Error).message, "entitlement upsert failed: HTTP 400 code 22P02");
});
