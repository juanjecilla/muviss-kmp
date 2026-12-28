@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package com.codingpit.muviss.core.common.crash

/**
 * [SentryJs]'s `wasmJs` actual. A Kotlin function type crossing the `js(...)`
 * boundary here (see below) is still marked [kotlin.js.ExperimentalWasmJsInterop]
 * on this target — the opt-in above, rather than suppressing the warning,
 * since `kotlin.js.ExperimentalWasmJsInterop` on the plain `js` target would
 * be an unnecessary opt-in there instead (confirmed: the `js` actual compiles
 * clean without it), one more of the small differences this file and
 * `SentryJs.js.kt` accept for the reasons `WebCrashBackend.kt` explains,
 * otherwise byte-for-byte the same code — kept in step deliberately rather
 * than merged, the same choice `DatabaseFactory.js.kt`/`DatabaseFactory.wasmJs.kt`
 * already made.
 *
 * `document`/`window` are referenced only *inside* the `js(...)` strings
 * below, as bare global identifiers — true in any browser main-thread
 * context regardless of a Kotlin import — rather than through
 * `kotlinx.browser`, so there is nothing to import. Plain Kotlin function
 * types (`() -> Unit`, `(String) -> String`) cross the `js(...)` boundary as
 * directly-callable JS functions on both js and wasmJs — the compiler wraps
 * them — so there is no need for a SAM-convertible `external` interface the
 * way `org.w3c.dom.EventListener` is; that type predates this and a plain
 * function type is the more direct route where, as here, nothing else needs
 * the wrapper type's name.
 */
internal actual object SentryJs {
    actual fun load(url: String, onLoad: () -> Unit) {
        injectScript(url, onLoad)
    }

    @Suppress("LongParameterList") // mirrors CrashReportingConfig's four fields plus two callbacks
    actual fun init(
        dsn: String,
        environment: String,
        release: String,
        dist: String,
        isEnabled: () -> Boolean,
        scrub: (String) -> String,
    ) {
        sentryInit(dsn, environment, release, dist, isEnabled, scrub) { type, category -> isNetworkBreadcrumb(type, category) }
    }

    actual fun captureException(type: String, message: String, stack: String) {
        sentryCaptureException(type, message, stack)
    }

    actual fun addBreadcrumb(category: String, message: String) {
        sentryAddBreadcrumb(category, message)
    }
}

@Suppress("UnusedParameter")
private fun injectScript(url: String, onLoad: () -> Unit): Unit = js(
    """(function () {
        var s = document.createElement("script");
        s.src = url;
        s.crossOrigin = "anonymous";
        s.onload = function () { onLoad(); };
        document.head.appendChild(s);
    })()""",
)

/**
 * `dataCollection` (rather than the older `sendDefaultPii` boolean some
 * Sentry SDKs still use) is `@sentry/browser` 11's own option for this —
 * checked against its published `.d.ts` on 2026-09-29. `userInfo: false`
 * matches `SentryBackend.kt`'s `sendDefaultPii = false`; `cookies`,
 * `httpHeaders` and `urlQueryParams` are turned off on top of it because
 * this SDK version's automatic fetch/XHR breadcrumbs would otherwise attach
 * the TMDB key riding along as a `?api_key=` query parameter (the exact leak
 * `CrashScrubber` exists for) before `beforeBreadcrumb` even runs.
 *
 * `event`/`breadcrumb` fields scrubbed below cover what `SentryBackend.scrubbed()`
 * (`SentryBackend.kt`) covers — `message`, `exception[].value`, `tags`,
 * `contexts` and `extra`, at any depth — and, specific to web, each exception's
 * `type`, its stack frames' `filename`/`abs_path`, and its `mechanism.data`
 * (keys and values). Those web additions are not in `SentryBackend`. The `trace`
 * context is skipped for the reason `CrashScrubber.scrubContexts` gives.
 *
 * The SDK records no requests by itself (#1668): fetch/XHR breadcrumbs are
 * switched off at the integration and refused again in `beforeBreadcrumb`,
 * `event.request` is dropped whole, and `httpClientIntegration` (failed-request
 * capture) is not one of this SDK's defaults, so it is simply never added.
 *
 * No sessions either (#1692): `BrowserSession` is a default, and a `session`
 * envelope does not pass through `beforeSend`, so the consent switch cannot
 * stop it. An `integrations` array is merged with the defaults; only the
 * function form can remove one.
 */
@Suppress("UnusedParameter", "LongParameterList")
private fun sentryInit(
    dsn: String,
    environment: String,
    release: String,
    dist: String,
    isEnabled: () -> Boolean,
    scrub: (String) -> String,
    isNetwork: (String, String) -> Boolean,
): Unit = js(
    """(function () {
        function scrubText(v) { return (typeof v === "string") ? scrub(v) : v; }
        // Returns a scrubbed copy and never writes into the caller's objects: breadcrumb
        // data holds their own console arguments. Each kind of value has a branch here:
        // primitives, strings, symbols (scrubbed as text), functions and RegExp (named,
        // scrubbed), Date (kept, Sentry serializes it by toJSON), Map and Set (entries),
        // arrays, plain and class objects (own enumerable fields), Error (name, message,
        // stack). A shared reference is copied once (`done`); a cycle becomes
        // "[Circular]"; past MAX_DEPTH or MAX_NODES a branch becomes "[Truncated]";
        // a throwing getter or proxy becomes "[Unreadable]".
        var MAX_DEPTH = 50;
        var MAX_NODES = 10000;
        function read(o, k) { try { return o[k]; } catch (e) { return "[Unreadable]"; } }
        function setOwn(o, k, v) {
            Object.defineProperty(o, k, { value: v, enumerable: true, writable: true, configurable: true });
        }
        // Keys already taken in one copied object get the same `#2`, `#3`… suffix as CrashScrubber's UniqueKeys,
        // so two entries whose scrubbed names collide both survive. The next suffix per base key is kept, so n
        // colliding keys cost n claims.
        function newKeys() { return { taken: new Set(), next: new Map() }; }
        function claimKey(keys, key) {
            if (!keys.taken.has(key)) { keys.taken.add(key); return key; }
            var n = keys.next.get(key) || 2;
            for (;;) {
                var candidate = key + " #" + n;
                n++;
                if (!keys.taken.has(candidate)) { keys.taken.add(candidate); keys.next.set(key, n); return candidate; }
            }
        }
        function scrubCopy(v, skippedKey) {
            return copyValue(v, skippedKey, { done: new Map(), ancestors: [], nodes: 0 });
        }
        function copyValue(v, skippedKey, ctx) {
            if (typeof v === "string") return scrubText(v);
            if (typeof v === "symbol") return scrubText(String(v));
            if (typeof v === "function") return "[Function " + scrubText(String(v.name || "anonymous")) + "]";
            if (!v || typeof v !== "object") return v;
            // A base Date: Sentry serializes it by toJSON, and a subclass may override that.
            if (v instanceof Date) return new Date(Date.prototype.getTime.call(v));
            if (v instanceof RegExp) return scrubText(String(v));
            if (ctx.done.has(v)) return ctx.done.get(v);
            if (ctx.ancestors.indexOf(v) >= 0) return "[Circular]";
            if (ctx.ancestors.length >= MAX_DEPTH || ctx.nodes >= MAX_NODES) return "[Truncated]";
            ctx.ancestors.push(v);
            var out;
            try { out = copyObject(v, skippedKey, ctx); }
            catch (e) { out = "[Unreadable]"; }
            finally { ctx.ancestors.pop(); }
            ctx.done.set(v, out);
            return out;
        }
        // Every entry visited (object key, Map entry, Set item, array element) costs one node,
        // primitives included, so a million-element array stops at MAX_NODES.
        function take(ctx) {
            if (ctx.nodes >= MAX_NODES) return false;
            ctx.nodes++;
            return true;
        }
        function field(o, k, skippedKey, ctx) {
            var value = read(o, k);
            return (k === skippedKey) ? value : copyValue(value, undefined, ctx);
        }
        function copyObject(v, skippedKey, ctx) {
            if (v instanceof Map || v instanceof Set) {
                var items = [];
                var it = (v instanceof Map) ? v.entries() : v.values();
                var step;
                while (!(step = it.next()).done) {
                    if (!take(ctx)) { items.push("[Truncated]"); break; }
                    items.push((v instanceof Map)
                        ? [copyValue(step.value[0], undefined, ctx), copyValue(step.value[1], undefined, ctx)]
                        : copyValue(step.value, undefined, ctx));
                }
                return items;
            }
            var out = Array.isArray(v) ? [] : {};
            var keys = newKeys();
            if (v instanceof Error) {
                // Each of these is copied once, through the same recursive scrub as any other field,
                // so an object-valued name/message/stack is an isolated scrubbed copy under its own key.
                // Each one is charged to the budget before its getter runs, so getters that build
                // fresh Error trees cannot exceed MAX_NODES; past it the getter is never read.
                ["name", "message", "stack"].forEach(function (k) {
                    var key = claimKey(keys, k);
                    if (!take(ctx)) { setOwn(out, key, "[Truncated]"); return; }
                    setOwn(out, key, field(v, k, skippedKey, ctx));
                });
            }
            for (var k in v) {
                // An Error's own name/message/stack were copied above, and charged there; a second copy would only be
                // a suffixed duplicate, so they are skipped before the budget check and charged once.
                if (v instanceof Error && (k === "name" || k === "message" || k === "stack")) continue;
                if (!take(ctx)) {
                    if (Array.isArray(out)) out.push("[Truncated]");
                    else setOwn(out, claimKey(keys, "[Truncated]"), "[Truncated]");
                    break;
                }
                if (!Object.prototype.hasOwnProperty.call(v, k)) continue;
                setOwn(out, claimKey(keys, scrubText(k)), field(v, k, skippedKey, ctx));
            }
            return out;
        }
        function isNetworkCrumb(b) { return isNetwork(b.type || "", b.category || ""); }
        function scrubEvent(event) {
            if (event.message) event.message = scrubText(event.message);
            if (event.exception && event.exception.values) {
                event.exception.values.forEach(function (ex) {
                    if (ex.value) ex.value = scrubText(ex.value);
                    if (ex.type) ex.type = scrubText(ex.type);
                    if (ex.mechanism && ex.mechanism.data) ex.mechanism.data = scrubCopy(ex.mechanism.data);
                    if (ex.stacktrace && ex.stacktrace.frames) {
                        ex.stacktrace.frames.forEach(function (f) {
                            if (f.filename) f.filename = scrubText(f.filename);
                            if (f.abs_path) f.abs_path = scrubText(f.abs_path);
                        });
                    }
                });
            }
            delete event.request;
            if (event.breadcrumbs) {
                // Retained breadcrumbs were scrubbed in beforeBreadcrumb; scrub again as a backstop.
                event.breadcrumbs = event.breadcrumbs.filter(function (b) { return !isNetworkCrumb(b); }).map(function (b) {
                    if (b.message) b.message = scrubText(b.message);
                    if (b.data) b.data = scrubCopy(b.data);
                    return b;
                });
            }
            if (event.tags) event.tags = scrubCopy(event.tags);
            if (event.contexts) event.contexts = scrubCopy(event.contexts, "trace");
            if (event.extra) event.extra = scrubCopy(event.extra);
            return event;
        }
        window.Sentry.init({
            dsn: dsn,
            environment: environment,
            release: release,
            dist: dist,
            dataCollection: { userInfo: false, cookies: false, httpHeaders: false, urlQueryParams: false },
            integrations: function (defaults) {
                return defaults
                    .filter(function (i) { return i.name !== "BrowserSession" && i.name !== "Breadcrumbs"; })
                    .concat([window.Sentry.breadcrumbsIntegration({ fetch: false, xhr: false })]);
            },
            beforeSend: function (event) {
                return isEnabled() ? scrubEvent(event) : null;
            },
            beforeBreadcrumb: function (breadcrumb) {
                if (!isEnabled()) return null;
                if (isNetworkCrumb(breadcrumb)) return null;
                if (breadcrumb.message) breadcrumb.message = scrubText(breadcrumb.message);
                if (breadcrumb.data) breadcrumb.data = scrubCopy(breadcrumb.data);
                return breadcrumb;
            },
        });
    })()""",
)

/**
 * Kotlin/JS's `Throwable` never crosses this boundary — [WebCrashBackend]
 * hands over [type]/[message]/[stack] as plain, already-scrubbed strings
 * (see `CrashScrubber`), and this builds a synthetic `Error` from them so
 * Sentry's stack parser has the `Name: message\n    at ...` shape it expects.
 * That keeps this function identical to the wasmJs actual, where a Kotlin
 * `Throwable` is a Wasm GC object with no JS `Error` representation to pass
 * across at all.
 */
@Suppress("UnusedParameter")
private fun sentryCaptureException(type: String, message: String, stack: String): Unit = js(
    """(function () {
        var e = new Error(message);
        e.name = type;
        e.stack = type + ": " + message + "\n" + stack;
        window.Sentry.captureException(e);
    })()""",
)

/**
 * A navigation crumb on the browser SDK's own breadcrumb trail. Goes through the
 * `beforeBreadcrumb` already installed by [sentryInit] (which scrubs it), so no
 * second `Sentry.init` is involved.
 */
@Suppress("UnusedParameter")
private fun sentryAddBreadcrumb(category: String, message: String): Unit = js(
    """(function () {
        window.Sentry.addBreadcrumb({ category: category, message: message, type: "navigation", level: "info" });
    })()""",
)
