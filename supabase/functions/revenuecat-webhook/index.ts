// RevenueCat -> public.entitlement (ADR 0019, EPIC 32 #75).
//
// RevenueCat calls this for every subscription event. It must be configured
// with an Authorization header whose value is exactly REVENUECAT_WEBHOOK_SECRET
// (RevenueCat sends the configured value verbatim). The gateway's JWT check is
// off for this function (`[functions.revenuecat-webhook] verify_jwt = false`).
//
// The event only says which users to look at; what is written is each user's
// current Customer Info, read from RevenueCat's REST API (#1232).
//
// Env:
//   REVENUECAT_WEBHOOK_SECRET        required; the shared secret
//   REVENUECAT_SECRET_API_KEY        required; a RevenueCat secret API key
//                                    (REST API v1), read server-side only.
//                                    Without it every event is answered 500
//                                    and nothing is written.
//   REVENUECAT_ALLOWED_ENVIRONMENTS  optional; default PRODUCTION. Set
//                                    "SANDBOX,PRODUCTION" for store testing.
//   SUPABASE_URL, SUPABASE_SERVICE_ROLE_KEY  injected by the runtime
import { handle, postgrestStore, revenueCatClient } from "./handler.ts";

const store = postgrestStore(Deno.env.get("SUPABASE_URL") ?? "", Deno.env.get("SUPABASE_SERVICE_ROLE_KEY") ?? "");
const revenueCatKey = Deno.env.get("REVENUECAT_SECRET_API_KEY") ?? "";
const revenueCat = revenueCatKey ? revenueCatClient(revenueCatKey) : null;

Deno.serve(async (req) => {
  try {
    return await handle(req, {
      secret: Deno.env.get("REVENUECAT_WEBHOOK_SECRET"),
      allowedEnvironments: Deno.env.get("REVENUECAT_ALLOWED_ENVIRONMENTS"),
      store,
      revenueCat,
    });
  } catch (e) {
    // A RevenueCat or storage failure: answer 5xx so RevenueCat retries the
    // event. Every error thrown on this path carries fixed text only.
    console.error(e instanceof Error ? e.message : String(e));
    return new Response(JSON.stringify({ error: "internal" }), {
      status: 500,
      headers: { "Content-Type": "application/json" },
    });
  }
});
