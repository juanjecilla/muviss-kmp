// Shared by the webhook's tests. Not a test file itself (`*_test.ts` only).

export const U1 = "00000000-0000-0000-0000-0000000000a1";
export const U2 = "00000000-0000-0000-0000-0000000000a2";
export const T = Date.UTC(2026, 9, 10, 12, 0, 0);
export const READ = T + 5_000;
export const EXP = Date.UTC(2026, 10, 10, 12, 0, 0);
export const iso = (ms: number) => new Date(ms).toISOString();

export function ev(fields: Record<string, unknown>) {
  return {
    api_version: "1.0",
    event: {
      id: "evt-1",
      event_timestamp_ms: T,
      app_user_id: U1,
      entitlement_ids: ["sync"],
      environment: "PRODUCTION",
      expiration_at_ms: EXP,
      ...fields,
    },
  };
}

/** A `GET /v1/subscribers/{id}` body, shaped like RevenueCat's own sample. */
export function customerInfo(opts: {
  readAt?: number;
  sync?: Record<string, unknown> | null;
  subscriptions?: Record<string, unknown>;
  nonSubscriptions?: Record<string, unknown>;
} = {}) {
  const entitlements: Record<string, unknown> = {};
  if (opts.sync !== null) {
    entitlements.sync = opts.sync ?? {
      expires_date: iso(EXP),
      grace_period_expires_date: null,
      product_identifier: "sync_monthly",
      purchase_date: iso(T),
    };
  }
  return {
    request_date: iso(opts.readAt ?? READ),
    request_date_ms: opts.readAt ?? READ,
    subscriber: {
      entitlements,
      first_seen: iso(T),
      original_app_user_id: U1,
      non_subscriptions: opts.nonSubscriptions ?? {},
      subscriptions: opts.subscriptions ?? {
        sync_monthly: { expires_date: iso(EXP), is_sandbox: false, store: "play_store" },
      },
    },
  };
}
