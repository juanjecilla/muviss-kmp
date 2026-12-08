// deno test supabase/functions  (see docs/SYNC.md "Entitlement")
import { assert, assertEquals, assertThrows } from "jsr:@std/assert@1.0.13";
import { allowedEnvironments, authorized, CustomerInfoError, plan, rowFromCustomerInfo } from "./logic.ts";
import { customerInfo, ev, EXP, iso, READ, T, U1, U2 } from "./test_fixtures.ts";

const PROD = allowedEnvironments(undefined);

Deno.test("authorized: only the exact secret passes", async () => {
  assert(await authorized("s3cret", "s3cret"));
  assert(!(await authorized("s3cre", "s3cret")));
  assert(!(await authorized("Bearer s3cret", "s3cret")));
  assert(!(await authorized(null, "s3cret")));
  assert(!(await authorized("", "")));
  assert(!(await authorized("anything", undefined)));
});

Deno.test("allowedEnvironments defaults to PRODUCTION", () => {
  assertEquals([...PROD], ["PRODUCTION"]);
  assertEquals([...allowedEnvironments(" sandbox , PRODUCTION")], ["SANDBOX", "PRODUCTION"]);
  assertEquals([...allowedEnvironments(",")], ["PRODUCTION"]);
});

// ------------------------------------------------------------------- plan ---

Deno.test("every access event refreshes the user it names, whatever its own dates say", () => {
  for (
    const type of [
      "INITIAL_PURCHASE",
      "RENEWAL",
      "UNCANCELLATION",
      "NON_RENEWING_PURCHASE",
      "PRODUCT_CHANGE",
      "SUBSCRIPTION_EXTENDED",
      "TEMPORARY_ENTITLEMENT_GRANT",
      "REFUND_REVERSED",
      "REFUND",
      "CANCELLATION",
      "BILLING_ISSUE",
      "EXPIRATION",
    ]
  ) {
    assertEquals(plan(ev({ type, expiration_at_ms: null }), PROD), {
      kind: "refresh",
      userIds: [U1],
      sourceEvent: `${type}:evt-1`,
    }, type);
  }
});

Deno.test("events that do not change access are ignored", () => {
  for (const type of ["TEST", "SUBSCRIPTION_PAUSED", "SUBSCRIBER_ALIAS", "EXPERIMENT_ENROLLMENT", "SOMETHING_NEW"]) {
    assertEquals(plan(ev({ type }), PROD).kind, "ignore", type);
  }
});

Deno.test("other entitlements are ignored", () => {
  assertEquals(plan(ev({ type: "INITIAL_PURCHASE", entitlement_ids: ["pro"] }), PROD).kind, "ignore");
  // Deprecated singular field, consulted only without the array.
  assertEquals(plan(ev({ type: "INITIAL_PURCHASE", entitlement_ids: undefined, entitlement_id: "sync" }), PROD).kind, "refresh");
});

Deno.test("sandbox is ignored unless allowed", () => {
  assertEquals(plan(ev({ type: "INITIAL_PURCHASE", environment: "SANDBOX" }), PROD).kind, "ignore");
  assertEquals(plan(ev({ type: "INITIAL_PURCHASE", environment: "SANDBOX" }), allowedEnvironments("SANDBOX")).kind, "refresh");
});

Deno.test("a transfer or temporary grant without an environment is still read", () => {
  // RevenueCat marks `environment` optional on both, and its temporary-grant
  // sample also omits `entitlement_ids`. The read itself still refuses a sandbox grant.
  const transfer = plan(ev({ type: "TRANSFER", environment: undefined, transferred_from: [U1], transferred_to: [U2] }), PROD);
  assertEquals(transfer, { kind: "refresh", userIds: [U1, U2], sourceEvent: "TRANSFER:evt-1" });
  const grant = plan(ev({ type: "TEMPORARY_ENTITLEMENT_GRANT", environment: undefined, entitlement_ids: undefined }), PROD);
  assertEquals(grant, { kind: "refresh", userIds: [U1], sourceEvent: "TEMPORARY_ENTITLEMENT_GRANT:evt-1" });
  // An environment that is present and not accepted is still ignored.
  assertEquals(plan(ev({ type: "TRANSFER", environment: "SANDBOX", transferred_to: [U2] }), PROD).kind, "ignore");
  assertEquals(plan(ev({ type: "TEMPORARY_ENTITLEMENT_GRANT", environment: "SANDBOX" }), PROD).kind, "ignore");
  // Other events still need one.
  assertEquals(plan(ev({ type: "INITIAL_PURCHASE", environment: undefined }), PROD).kind, "ignore");
  // A temporary grant that names other entitlements is still not ours.
  assertEquals(plan(ev({ type: "TEMPORARY_ENTITLEMENT_GRANT", entitlement_ids: ["pro"] }), PROD).kind, "ignore");
});

Deno.test("a non-uuid app_user_id is rejected", () => {
  const p = plan(ev({ type: "INITIAL_PURCHASE", app_user_id: "$RCAnonymousID:abc" }), PROD);
  assertEquals(p.kind, "reject");
});

Deno.test("malformed bodies are rejected", () => {
  assertEquals(plan(null, PROD).kind, "reject");
  assertEquals(plan({}, PROD).kind, "reject");
  assertEquals(plan({ event: {} }, PROD).kind, "reject");
  assertEquals(plan(ev({ type: "RENEWAL", id: undefined }), PROD).kind, "reject");
});

Deno.test("a transfer refreshes both sides, Supabase uids only, once each", () => {
  const p = plan(ev({ type: "TRANSFER", transferred_from: [U1, "$RCAnonymousID:x", U2], transferred_to: [U2] }), PROD);
  assertEquals(p, { kind: "refresh", userIds: [U1, U2], sourceEvent: "TRANSFER:evt-1" });
});

Deno.test("a transfer that names only other entitlements is ignored", () => {
  const body = ev({ type: "TRANSFER", transferred_from: [U1], transferred_to: [U2], entitlement_ids: ["pro"] });
  assertEquals(plan(body, PROD).kind, "ignore");
});

Deno.test("a transfer without entitlement ids still refreshes", () => {
  const body = ev({ type: "TRANSFER", transferred_from: [U1], transferred_to: [U2] });
  delete (body.event as Record<string, unknown>).entitlement_ids;
  assertEquals(plan(body, PROD).kind, "refresh");
  assertEquals(plan(ev({ type: "TRANSFER", transferred_from: [U1], transferred_to: [U2], entitlement_ids: [] }), PROD).kind, "refresh");
});

Deno.test("transfer between non-Supabase ids is ignored", () => {
  assertEquals(plan(ev({ type: "TRANSFER", transferred_from: ["a"], transferred_to: ["b"] }), PROD).kind, "ignore");
});

// --------------------------------------------------- Customer Info -> row ---

function row(info: unknown, allowSandbox = false) {
  const s = rowFromCustomerInfo(U1, info, "RENEWAL:evt-1", allowSandbox);
  assert(s.kind === "row", s.kind === "skip" ? s.reason : "");
  return s.row;
}

Deno.test("a live entitlement grants until it ends, stamped with the read's time", () => {
  assertEquals(row(customerInfo()), {
    user_id: U1,
    active: true,
    expires_at: iso(EXP),
    source_event: "RENEWAL:evt-1",
    source_event_at: iso(READ),
  });
});

Deno.test("an entitlement with no end date is active with no end", () => {
  const r = row(customerInfo({ sync: { expires_date: null, product_identifier: "sync_monthly" } }));
  assertEquals([r.active, r.expires_at], [true, null]);
});

Deno.test("an ended entitlement is inactive at its end", () => {
  const r = row(customerInfo({ sync: { expires_date: iso(T), product_identifier: "sync_monthly" } }));
  assertEquals([r.active, r.expires_at], [false, iso(T)]);
});

Deno.test("no sync entitlement is inactive, ending at the read", () => {
  const r = row(customerInfo({ sync: null }));
  assertEquals([r.active, r.expires_at, r.source_event_at], [false, iso(READ), iso(READ)]);
});

Deno.test("a billing-issue grace period keeps access past the period's end", () => {
  const GRACE = T + 16 * 86_400_000;
  const r = row(
    customerInfo({ sync: { expires_date: iso(T), grace_period_expires_date: iso(GRACE), product_identifier: "sync_monthly" } }),
  );
  assertEquals([r.active, r.expires_at], [true, iso(GRACE)]);
  // An earlier grace end never shortens the period.
  const q = row(customerInfo({ sync: { expires_date: iso(EXP), grace_period_expires_date: iso(T), product_identifier: "sync_monthly" } }));
  assertEquals([q.active, q.expires_at], [true, iso(EXP)]);
});

Deno.test("overlapping purchases: RevenueCat's folded entitlement wins over one product's expiry", () => {
  // One product expired, another still grants: Customer Info's entitlement
  // already names the live one, so the row stays active.
  const info = customerInfo({
    sync: { expires_date: iso(EXP), product_identifier: "sync_yearly" },
    subscriptions: {
      sync_monthly: { expires_date: iso(T), is_sandbox: false },
      sync_yearly: { expires_date: iso(EXP), is_sandbox: false },
    },
  });
  assertEquals(row(info).active, true);
});

Deno.test("a sandbox grant is skipped unless sandbox is accepted", () => {
  const sandbox = customerInfo({ subscriptions: { sync_monthly: { expires_date: iso(EXP), is_sandbox: true } } });
  assertEquals(rowFromCustomerInfo(U1, sandbox, "RENEWAL:evt-1", false).kind, "skip");
  assertEquals(row(sandbox, true).active, true);
  // A purchase Customer Info cannot place is not proven production either.
  assertEquals(rowFromCustomerInfo(U1, customerInfo({ subscriptions: {} }), "RENEWAL:evt-1", false).kind, "skip");
  // Non-subscription purchases are looked up too.
  const lifetime = customerInfo({
    sync: { expires_date: null, product_identifier: "sync_lifetime" },
    subscriptions: {},
    nonSubscriptions: { sync_lifetime: [{ id: "p1", is_sandbox: false }] },
  });
  assertEquals(row(lifetime).active, true);
  // Google Play: the entitlement names the subscription and its base plan.
  const play = (subscriptions: Record<string, unknown>) =>
    customerInfo({ sync: { expires_date: iso(EXP), product_identifier: "sync", product_plan_identifier: "monthly" }, subscriptions });
  assertEquals(row(play({ "sync:monthly": { is_sandbox: false } })).active, true);
  assertEquals(row(play({ sync: { is_sandbox: false } })).active, true);
  assertEquals(rowFromCustomerInfo(U1, play({ "sync:monthly": { is_sandbox: true } }), "RENEWAL:evt-1", false).kind, "skip");
  // The entitlement's own plan decides; a production entry under the bare id must not mask it.
  const masked = play({ sync: { is_sandbox: false }, "sync:monthly": { is_sandbox: true } });
  assertEquals(rowFromCustomerInfo(U1, masked, "RENEWAL:evt-1", false).kind, "skip");
  const unplanned = customerInfo({
    sync: { expires_date: iso(EXP), product_identifier: "sync" },
    subscriptions: { "sync:yearly": { is_sandbox: false } },
  });
  assertEquals(row(unplanned).active, true);
  const mixed = customerInfo({
    sync: { expires_date: null, product_identifier: "sync_lifetime" },
    subscriptions: {},
    nonSubscriptions: { sync_lifetime: [{ id: "p1", is_sandbox: false }, { id: "p2", is_sandbox: true }] },
  });
  assertEquals(rowFromCustomerInfo(U1, mixed, "RENEWAL:evt-1", false).kind, "skip");
});

Deno.test("a missing field is malformed, never a grant or a revocation", () => {
  // No `expires_date` key at all must not read as "no end date".
  assertThrows(
    () => rowFromCustomerInfo(U1, customerInfo({ sync: { product_identifier: "sync_monthly" } }), "RENEWAL:evt-1", true),
    CustomerInfoError,
  );
  // No `entitlements` object must not read as "no sync entitlement".
  assertThrows(
    () => rowFromCustomerInfo(U1, { request_date_ms: READ, subscriber: { subscriptions: {} } }, "RENEWAL:evt-1", true),
    CustomerInfoError,
  );
});

Deno.test("malformed Customer Info throws, with no payload in the message", () => {
  const SENTINEL = "payload-sentinel";
  const bad: unknown[] = [
    null,
    { request_date_ms: "soon", subscriber: { entitlements: {} } },
    { request_date_ms: READ },
    { request_date_ms: READ, subscriber: { entitlements: [] } },
    { request_date_ms: READ, subscriber: { entitlements: { sync: SENTINEL } } },
    { request_date_ms: READ, subscriber: { entitlements: { sync: { expires_date: SENTINEL } } } },
  ];
  for (const info of bad) {
    const e = assertThrows(() => rowFromCustomerInfo(U1, info, "RENEWAL:evt-1", true), CustomerInfoError);
    assert(!e.message.includes(SENTINEL), e.message);
  }
});
