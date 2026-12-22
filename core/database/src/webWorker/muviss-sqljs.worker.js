// Muviss' own SQL.js Web Worker, replacing @cashapp/sqldelight-sqljs-worker.
//
// WHY A FORK. The vendored worker is sixty lines and has no persistence seam:
// it calls `new SQL.Database()` unconditionally and never exports. There is no
// option, no VFS and no hook to change that, so durable storage cannot be
// reached by configuring the driver — see ADR 0008's EPIC 24 amendment. What it
// does have is a message protocol, and SQLDelight's `WebWorkerDriver` speaks
// only that protocol, so anything answering it is a valid worker. The four
// actions below (`exec`, `begin_transaction`, `end_transaction`,
// `rollback_transaction`) and the `{ id, results }` / `{ id, error }` reply
// shape are copied from it exactly; `flush` is ours.
//
// THIS IS A CLASSIC WORKER, not a module one. `DatabaseFactory.js.kt` passes
// `{ type: "module" }`, but webpack rewrites that to `{ type: void 0 }` and
// emits a classic chunk that pulls its dependencies in with `importScripts` —
// verified by reading the built `webApp.js`. So `importScripts` is defined
// here, top-level `await` is not, and the `if (typeof importScripts ===
// "function")` guard at the bottom is what actually installs the handler.
// ADR 0008 previously claimed the module type was required on its own merits;
// it is not, and the amendment corrects that.
//
// THE INVARIANT. Three rules, and every branch below is one of them.
//   1. A tab writes only while it holds the Web Lock.
//   2. Every write is a compare-and-set: in one readwrite transaction it writes
//      only if the stored generation is the one this tab's database was built from
//      or last wrote. So no write can replace a newer snapshot, even when the
//      checks made earlier were skipped (a promotion whose read failed).
//   3. A tab stops saving for good, and says so, as soon as it cannot vouch for its
//      state: an unreadable startup baseline, a moved generation with changes of its
//      own (promote() or the compare-and-set finds it), or a failed transaction
//      boundary (the driver's pointer is then on a dead transaction). A tab with no
//      changes of its own that finds the generation moved reloads instead of
//      stopping, since it has nothing to lose.
// A failed boundary keeps the lock, so the banner says the last changes are not
// saved rather than that another tab holds the database. A stale tab gives the lock
// up so a reload can take it.

import initSqlJs from "sql.js";

const DB_NAME = "muviss-db";
const STORE = "snapshot";
const KEY = "muviss.db";
// The generation of the snapshot in KEY: how many snapshots have been written
// to it. Every save is a compare-and-set against it (#61), so a tab can only
// overwrite a snapshot that is the one it was built from.
const GENERATION_KEY = "muviss.db.generation";

// Coalesces a burst of writes into one export. `markShowAiredSeen` is a single
// transaction over dozens of episodes, so this is usually the difference
// between one snapshot and one per row — `db.export()` serializes the *whole*
// database, which is the cost this whole design trades against durability.
const DEBOUNCE_MS = 500;

// How long to let the election settle before telling the UI this tab is not the
// writer. See electWriter().
const ELECTION_GRACE_MS = 400;

let db = null;
let dirty = false;
let debounceTimer = null;
// Only one tab persists. See electWriter().
let isWriter = false;
// The main thread's end of the persistence channel, and the last thing we had
// to say on it. See announce().
let persistencePort = null;
let lastPersistence = null;
// True from a failed snapshot write until the next one succeeds. Reported on the
// persistence channel so the banner can say the last changes are not saved (#292).
let lastWriteFailed = false;
// True between `begin_transaction` and its `end_`/`rollback_transaction`. A
// SQLDelight transaction spans several messages, so the debounce (or a `flush`)
// can come due inside one, and sql.js 1.15.2 throws from `export()` during an
// open write transaction (#637). A snapshot due then is kept pending (`dirty`)
// and taken once the transaction is over.
let inTransaction = false;
// The generation the in-memory database was built from (0 when there was no
// snapshot). A save is only written while the stored generation still matches.
let loadedGeneration = 0;
// The bytes stored under loadedGeneration, as far as this tab knows them. A save
// whose export equals these changes nothing (see writeSnapshot). Null when the store
// was empty.
let lastStoredBytes = null;
// True when the startup read failed, so this database may not be the latest one
// and promotion cannot compare against it. See promote().
let loadFailed = false;
// True once a mutation has changed a row in this database. A tab that has not
// changed one holds nothing the stored snapshot lacks (see promote()). Counted
// by rows changed, not by statements run: a startup write such as `ensureRow`
// is an INSERT OR IGNORE that changes nothing on every launch after the first.
let localWrites = false;
// True when another tab saved after this database was built and this tab has
// changes of its own. It never writes again. See becomeStale().
let stale = false;
// True when this tab is out of date and holds nothing worth keeping: the page is
// reloaded to start from the latest snapshot. See promote().
let reloadRequested = false;
// Releases the Web Lock this tab is holding, if it holds one. See giveUpLock().
let releaseLock = null;
// The startup read, which promotion waits for. See loadSnapshot().
let snapshotReady = null;
// The last promotion, so a test can wait for it. See onLockGranted().
let promotionDone = Promise.resolve();
// True once a transaction boundary (BEGIN, COMMIT or ROLLBACK) has thrown and the
// transaction could not be ended either. Nothing here can say then what a snapshot
// would hold, so none is taken from this tab again. See closeTransaction().
let transactionBroken = false;
// True when a statement's failure made SQLite roll the open transaction back, until
// the caller ends it. Writes are refused meanwhile. See the exec case.
let transactionLost = false;
// The sql.js module, used to open the database at startup.
let sqlEngine = null;
// True when the engine or the startup read failed: this tab has no database and
// reports itself as not saving. See promote().
let startupFailed = false;

// --- IndexedDB -------------------------------------------------------------

function openStore() {
  return new Promise((resolve, reject) => {
    const req = indexedDB.open(DB_NAME, 1);
    req.onupgradeneeded = () => {
      if (!req.result.objectStoreNames.contains(STORE)) {
        req.result.createObjectStore(STORE);
      }
    };
    req.onsuccess = () => resolve(req.result);
    req.onerror = () => reject(req.error);
  });
}

// The bytes and their generation, read in one transaction so the pair always
// comes from the same write. A snapshot saved before generations existed has
// bytes and no generation, which reads as generation 0.
async function readSnapshot() {
  const idb = await openStore();
  return await new Promise((resolve, reject) => {
    const tx = idb.transaction(STORE, "readonly");
    const store = tx.objectStore(STORE);
    const bytesReq = store.get(KEY);
    const generationReq = store.get(GENERATION_KEY);
    tx.oncomplete = () => resolve({ bytes: bytesReq.result ?? null, generation: generationReq.result ?? 0 });
    tx.onerror = () => reject(tx.error);
    tx.onabort = () => reject(tx.error ?? new DOMException("snapshot read aborted", "AbortError"));
  });
}

// Opens the database this tab starts from.
async function loadSnapshot() {
  let snapshot;
  try {
    snapshot = await readSnapshot();
  } catch (e) {
    // A private window, a browser with site data blocked, or a corrupt store.
    // Starting empty is exactly the old behaviour, so degrade to it rather
    // than failing the whole database. Remembered, because an empty database
    // cannot be compared with the stored one when the lock is granted.
    console.warn("[muviss] could not read the snapshot; starting empty", e);
    loadFailed = true;
    snapshot = { bytes: null, generation: 0 };
  }
  loadedGeneration = snapshot.generation;
  lastStoredBytes = snapshot.bytes ? new Uint8Array(snapshot.bytes) : null;
  // `new SQL.Database(bytes)` opens the existing file; the no-arg form creates
  // an empty one. Schema creation and migration are decided on the Kotlin side
  // from `PRAGMA user_version` — see SchemaEnsuringDriver.
  db = snapshot.bytes ? new sqlEngine.Database(new Uint8Array(snapshot.bytes)) : new sqlEngine.Database();
}

// Snapshot writes run one at a time, in order. The debounce timer does not wait
// for the write it starts, so two could overlap, and a slow older write that
// succeeded after a newer one failed (a full quota) would clear the warning
// while the newest changes were not saved. One at a time, the last one to finish
// is the newest: its outcome is the one the flag reports.
//
// The database is exported when a save is asked for, not when its turn comes: by
// then a transaction may be open, and sql.js 1.15.2 cannot export during one
// (#637). A save asked for inside a transaction exports nothing; it stays
// pending (`dirty`) and the transaction's end or rollback asks again.
//
// While a write is in flight, at most one export waits behind it, and a newer
// one replaces it: every export is the whole database, so the newest holds
// everything the older one did, and a stalled IndexedDB cannot pile copies up.
let saveChain = Promise.resolve();
let saving = false;
let waiting = null; // { bytes, exportError } for the next write, or null

function saveSnapshot() {
  if (!isWriter || !db || stale || loadFailed || transactionBroken) return saveChain;
  if (inTransaction) {
    dirty = true;
    return saveChain;
  }
  let bytes = null;
  let exportError = null;
  try {
    bytes = db.export();
  } catch (e) {
    exportError = e;
  }
  // A failed export keeps the good copy already waiting: it is still written, and
  // the failure is reported after it, since the newest changes are not in it.
  waiting = exportError && waiting?.bytes ? { bytes: waiting.bytes, exportError } : { bytes, exportError };
  if (!saving) {
    saving = true;
    saveChain = (async () => {
      while (waiting) {
        const next = waiting;
        waiting = null;
        await writeSnapshot(next.bytes, next.exportError);
      }
      saving = false;
    })();
  }
  return saveChain;
}

// Exact comparison, not a hash: a hash collision would skip a real save.
function sameBytes(a, b) {
  if (!a || !b || a.length !== b.length) return false;
  for (let i = 0; i < a.length; i++) {
    if (a[i] !== b[i]) return false;
  }
  return true;
}

async function writeSnapshot(bytes, exportError) {
  try {
    if (stale) return;
    // A save whose export is byte-for-byte the stored snapshot changes nothing, so it
    // is not written: writing it would advance the generation and make another tab
    // that is waiting with changes of its own stale for no reason. This covers an
    // empty or rolled-back transaction and a no-op statement alike.
    if (bytes && !sameBytes(bytes, lastStoredBytes)) {
      const outcome = await putSnapshot(bytes);
      if (!outcome.ok) {
        becomeStale();
        return;
      }
      loadedGeneration = outcome.generation;
      lastStoredBytes = bytes;
    }
    if (exportError) throw exportError;
    // Not cleared while a transaction boundary is broken: a write that began before
    // the failure can finish after it, and clearing the flag then would announce the
    // tab as saving when it is not.
    if (lastWriteFailed && !transactionBroken) {
      lastWriteFailed = false;
      announce();
    }
  } catch (e) {
    reportFailedWrite(e);
  }
}

// A compare-and-set (#61). The write goes in only if the stored generation is
// still the one this database was built from. Reading and writing in one
// readwrite transaction is what makes it safe: IndexedDB runs such transactions
// one at a time against a store, so no other tab can save between the check and
// the put. A mismatch writes nothing and reports the generation that is stored.
async function putSnapshot(bytes) {
  const idb = await openStore();
  return await new Promise((resolve, reject) => {
    const tx = idb.transaction(STORE, "readwrite");
    const store = tx.objectStore(STORE);
    let outcome = null;
    const generationReq = store.get(GENERATION_KEY);
    generationReq.onsuccess = () => {
      const stored = generationReq.result ?? 0;
      if (stored !== loadedGeneration) {
        outcome = { ok: false, generation: stored };
        return;
      }
      store.put(bytes, KEY);
      store.put(stored + 1, GENERATION_KEY);
      outcome = { ok: true, generation: stored + 1 };
    };
    tx.oncomplete = () => resolve(outcome);
    tx.onerror = () => reject(tx.error);
    // A full quota aborts the transaction rather than failing the request,
    // and may fire only `abort`. Unhandled, this promise never settles and
    // every later snapshot waits behind it in `saveChain`.
    tx.onabort = () => reject(tx.error ?? new DOMException("snapshot write aborted", "AbortError"));
  });
}

function reportFailedWrite(e) {
  // A failed snapshot must not fail the query that triggered it: the write
  // is already committed in memory and the tab keeps working. Losing it on
  // reload is the pre-EPIC-24 behaviour, not a new failure — but the person
  // using it should be told (#292): a full origin quota or a window that
  // evicts storage looks exactly like a working tab otherwise.
  console.warn("[muviss] could not write the snapshot", e);
  if (!lastWriteFailed) {
    lastWriteFailed = true;
    announce();
  }
}

// Whether SQLite has a transaction open. sql.js does not expose the autocommit flag,
// so it is asked with a BEGIN, which SQLite refuses inside a transaction without
// disturbing it.
function transactionIsOpen() {
  try {
    db.exec("BEGIN TRANSACTION;");
    db.exec("ROLLBACK TRANSACTION;");
    return false;
  } catch {
    return true;
  }
}

// A transaction boundary threw. SQLite may still hold the transaction open (a deferred
// constraint) or may have undone it already (a full disk). The Kotlin side counts it as
// over whatever the answer (WorkerTransactionDriver, #884), so it is ended here: the
// next BEGIN then opens a real one, and nothing of the failed one is ever saved. Only
// if it cannot be ended does this tab stop saving.
function closeTransaction(e) {
  try {
    db.exec("ROLLBACK TRANSACTION;");
  } catch {
    // Usually "no transaction is active", which is the state wanted. Asked for below.
  }
  if (transactionIsOpen()) {
    breakTransaction(e);
  } else {
    transactionEnded();
  }
}

function transactionEnded() {
  inTransaction = false;
  transactionLost = false;
  // One snapshot per transaction, not per statement inside it. `dirty` is set by a
  // change inside it, or by an earlier one whose snapshot came due meanwhile, so an
  // empty transaction schedules nothing and its generation is not advanced.
  if (dirty) markDirty();
}

// The last resort of closeTransaction(). The lock is kept, because WriteFailed (not
// ReadOnlyTab) is the true banner for a writer whose last changes are not saved.
function breakTransaction(e) {
  transactionBroken = true;
  dirty = false;
  if (debounceTimer !== null) {
    clearTimeout(debounceTimer);
    debounceTimer = null;
  }
  console.warn("[muviss] a transaction could not be ended; this tab will not save", e);
  lastWriteFailed = true;
  announce();
}

function markDirty() {
  dirty = true;
  if (debounceTimer !== null) clearTimeout(debounceTimer);
  debounceTimer = setTimeout(() => {
    debounceTimer = null;
    if (dirty) {
      dirty = false;
      saveSnapshot();
    }
  }, DEBOUNCE_MS);
}

async function flush() {
  if (debounceTimer !== null) {
    clearTimeout(debounceTimer);
    debounceTimer = null;
  }
  if (dirty) {
    dirty = false;
    await saveSnapshot();
  }
}

// --- Single-writer election ------------------------------------------------

// Tells the main thread what this tab's storage is actually doing, so the UI
// can say so (issue #53).
//
// Over a MessageChannel of our own, NOT the channel SQLDelight's driver uses.
// The first attempt did share it, on the strength of reading the *js*
// `web-worker-driver` klib: `WorkerWrapper.execute` registers a per-request
// listener that compares `event.data.id` and ignores what it does not
// recognise, so an extra message is harmless there. The **wasmJs** driver is a
// different implementation and does not behave that way: `WasmWorkerResponse`
// declares `results` as a non-null external property and materialises it before
// looking at the id, so any message without `results` takes the whole app down:
//
//   NullPointerException: null
//     at ...WasmWorkerResultWithRowCount.<init>
//     at ...results_$external_prop_getter__externalAdapter
//
// A private channel is not a workaround for that, it is the correct shape: the
// driver's protocol is the driver's, and this is not part of it.
//
// `lastPersistence` exists because the election finishes first. `electWriter`
// is called from `createDatabase` before `sqlModuleReady` resolves, and the
// port arrives through the handler that waits on it — so the first announcement
// is always made before there is anywhere to send it.
function announce() {
  lastPersistence = {
    writer: isWriter && !stale,
    supported: hasWebLocks() && !startupFailed,
    lastWriteFailed,
    stale,
    reload: reloadRequested,
  };
  if (persistencePort) persistencePort.postMessage(lastPersistence);
}

function hasWebLocks() {
  return Boolean(navigator.locks && navigator.locks.request);
}

// Two tabs are two workers with two independent in-memory databases and one
// IndexedDB slot, so without this the second tab's `db.export()` overwrites the
// first tab's work wholesale and silently. The lock is held for the life of the
// tab: whoever gets it persists, everyone else runs normally in memory and
// never writes. The loser tab's changes are lost on reload — which is what
// every tab did before EPIC 24, so it is not a regression.
//
// THE REQUEST DELIBERATELY QUEUES. `{ ifAvailable: true }` looks like the right
// call — a queued loser is granted the lock the moment the writer's tab closes,
// and then exports a database forked from the snapshot as it stood when *it*
// opened, over everything the writer did since. That is a real bug and it is
// filed. But refusing outright is worse, and measurably so: on an ordinary page
// reload the new worker starts before the outgoing one has been torn down, asks
// while the lock is still held by a tab that is already dying, and — with
// `ifAvailable` — is refused and never asks again. Verified in Chrome: a single
// tab, reloaded once, showed the "open in another tab" banner with no other tab
// open, and `navigator.locks.query()` reported one holder and zero pending. A
// user who reloads would silently stop persisting, permanently. Queuing makes
// that case correct, because the dying worker's lock is released and the queued
// request is granted a moment later.
//
// Queuing has a cost the other way (#61): a granted tab may hold a database
// older than the stored one. onLockGranted() checks for that before the tab
// writes anything.
//
// Web Locks is unavailable in exactly the contexts where nothing is durable
// anyway; there, nobody is the writer and the database is session-only.
function electWriter() {
  if (!hasWebLocks()) {
    console.warn("[muviss] no Web Locks; this tab will not persist");
    announce();
    return;
  }
  navigator.locks
    .request(DB_NAME, () => new Promise((release) => onLockGranted(release)))
    .catch((e) => {
      console.warn("[muviss] lock request failed", e);
      announce();
    });

  // Nothing above says "you are not the writer" — a queued request is simply
  // silent until it is granted, so without this a losing tab would sit in
  // Pending forever and never show the banner.
  //
  // Delayed rather than announced up front, because the winning tab is granted
  // the lock within a few milliseconds and an immediate "not the writer" would
  // flash the banner on every ordinary page load. By the time this fires the
  // winner has already set `isWriter`, so it says nothing.
  setTimeout(() => {
    if (!isWriter) announce();
  }, ELECTION_GRACE_MS);
}

// The lock is granted to a tab that has waited, and this tab's database may be
// older than the stored snapshot: another tab can have saved while this one
// waited, and the other tab has just let go. Before writing anything, the tab
// compares the stored generation with the one its database was built from:
//
//   - the same: nothing was saved since, so this database is the latest one and
//     it may write, including whatever was changed here while it waited;
//   - different, and nothing was changed here: the database holds nothing the
//     stored snapshot lacks, so the page reloads and starts from the latest one
//     (#62). The reload is what a user would do by hand, and it wins the lock
//     at once because this tab gives it up first;
//   - different, and something was changed here: those changes are in neither
//     the stored snapshot nor anything this tab can write without overwriting
//     the other tab's work, so this tab stops saving and says so (#61). The
//     user reloads to start over, which the banner states costs these changes.
//
// If the stored generation cannot be read, nothing here can be decided, so the
// tab takes the lock as it did before. A write is still checked against the
// stored generation, so it still cannot overwrite a newer snapshot.
function onLockGranted(release) {
  releaseLock = release;
  promotionDone = promote();
}

async function promote() {
  try {
    await snapshotReady;
  } catch (e) {
    // The engine or the startup read failed, so there is no database to write. A
    // tab that holds the lock without a database must not keep it: every other tab
    // would wait behind a writer that cannot write. Released, and announced as not
    // saving (not as another tab's), because nothing here can save.
    console.warn("[muviss] the database did not open; this tab will not save", e);
    startupFailed = true;
    giveUpLock();
    announce();
    return;
  }
  let latest = null;
  try {
    latest = await readSnapshot();
  } catch (e) {
    console.warn("[muviss] could not check the snapshot when promoted", e);
  }
  // A tab whose startup read failed built its database from nothing, so it has no
  // baseline to compare against: whatever snapshot is stored is newer than it.
  if (latest && (loadFailed || latest.generation !== loadedGeneration)) {
    if (localWrites) {
      becomeStale();
    } else {
      reloadRequested = true;
      giveUpLock();
      announce();
    }
    return;
  }
  if (loadFailed) {
    // Neither the startup read nor this one could be read, so there is still no
    // baseline. This tab must not become the writer: writing its empty database
    // would replace a snapshot it never saw. It gives the lock up so a tab that
    // can read the store takes it. Reported as not saving, not as read-only: a
    // lone tab has no other tab to blame, and a reload cannot read the store either.
    startupFailed = true;
    giveUpLock();
    announce();
    return;
  }
  isWriter = true;
  announce();
  if (localWrites) saveSnapshot();
}

// Another tab saved after this database was built, and this tab has changes that
// are not in it. Saving either way would overwrite the other tab's work, so this
// tab stops writing and lets go of the lock, which lets a fresh tab (or a reload
// of this one) take it. Nothing is written after this, so nothing is lost
// silently: the banner says what a reload costs.
function becomeStale() {
  stale = true;
  isWriter = false;
  dirty = false;
  waiting = null;
  if (debounceTimer !== null) {
    clearTimeout(debounceTimer);
    debounceTimer = null;
  }
  console.warn("[muviss] another tab saved newer changes; this tab will not save");
  giveUpLock();
  announce();
}

// The lock callback never returns while this tab holds it, so letting go is
// resolving the promise it returned. Dying releases it too, which is the normal
// way the lock is given up; this is for a tab that must give it up while alive.
function giveUpLock() {
  if (releaseLock) {
    const release = releaseLock;
    releaseLock = null;
    release();
  }
}

// --- Database --------------------------------------------------------------

// `snapshotReady` is assigned before this returns, so a caller that awaits it
// (a test, or promote()) never sees the variable still null.
function createDatabase() {
  snapshotReady = initSqlJs({ locateFile: () => "/sql-wasm.wasm" }).then((engine) => {
    sqlEngine = engine;
    return loadSnapshot();
  });
  electWriter();
  return snapshotReady;
}

// Everything but a plain SELECT changes bytes on disk. Rather than parse SQL,
// treat anything that is not a read as dirtying — the debounce means the cost
// of being wrong in this direction is one extra export per burst, while being
// wrong the other way loses data.
function isMutation(sql) {
  // Nothing to run (only whitespace or comments) changes nothing.
  if (sql.replace(/--[^\n]*|\/\*[\s\S]*?\*\//g, "").trim() === "") return false;
  // More than one statement: the read check below only sees the first one, so a
  // `select 1; delete ...` would look like a read. Treated as a change, which is
  // the safe direction (see above).
  if (/;\s*\S/.test(sql)) return true;
  // A WITH is a read unless its statement contains a write keyword. A WITH can
  // lead a write (`WITH c AS (...) INSERT ...`) as well as a SELECT, so the whole
  // statement is searched, on whole words only: a column named `deleted` is not a
  // DELETE. A false positive costs one extra export; a false negative loses data.
  if (/^\s*with\b/i.test(sql)) return /\b(insert|replace|update|delete)\b/i.test(sql);
  return !/^\s*(select|pragma\s+\w+\s*$|explain)/i.test(sql);
}

// A single statement that writes rows and nothing else, whose row count the web
// driver can read (see the exec case). A WITH counts only when it leads a write,
// as in isMutation. The count is the change in total_changes(), which is the
// statement's own rows: the schema has no triggers, and a trigger's rows would
// be counted too if one were added.
function isSingleRowWrite(sql) {
  if (/;\s*\S/.test(sql)) return false;
  if (/^\s*with\b/i.test(sql)) return /\b(insert|replace|update|delete)\b/i.test(sql);
  return /^\s*(insert|replace|update|delete)\b/i.test(sql);
}

// A statement whose only effect is on rows, as INSERT, UPDATE, DELETE or REPLACE
// (or a WITH that leads one) is saved only if a row changed: an INSERT OR IGNORE
// that ignored its row, or an UPDATE that matched none, changed nothing the stored
// snapshot lacks, so saving it would advance the generation for nothing. Anything
// else that mutates (DDL, PRAGMA, ANALYZE, several statements) is always saved,
// because total_changes() does not see a schema change and a migration must not be
// lost on reload.
function isRowWriteOnly(sql) {
  if (/;\s*\S/.test(sql)) return false;
  return /^\s*(insert|replace|update|delete|with)\b/i.test(sql);
}

// Rows changed by this connection so far, across every statement it has run. The
// count is taken before and after each `exec`, not read from getRowsModified():
// that reports only the last INSERT, UPDATE or DELETE in a batch (sql.js 1.15.2),
// so an earlier change in the same batch would go unseen.
function totalChanges() {
  return Number(db.exec("SELECT total_changes();")[0].values[0][0]);
}

// WorkerTransactionDriver sends its boundaries as SQL through `exec`: SQLDelight's driver
// posts the boundary actions only for transactions of its own, which cannot be ended
// safely (#884, #1414). Exactly these texts, and handled as the actions are, so
// `inTransaction` holds either way.
const BOUNDARY_ACTIONS = new Map([
  ["BEGIN TRANSACTION;", "begin_transaction"],
  ["END TRANSACTION;", "end_transaction"],
  ["ROLLBACK TRANSACTION;", "rollback_transaction"],
]);

function actionOf(data) {
  return (data?.action === "exec" && BOUNDARY_ACTIONS.get(data.sql)) || data?.action;
}

function onModuleReady() {
  const data = this.data;

  switch (actionOf(data)) {
    case "exec": {
      if (!data["sql"]) {
        throw new Error("exec: Missing query string");
      }
      // A reload is pending: this tab will not save, and the page reloads from the
      // latest snapshot shortly, which would discard a change made now without the
      // stale warning. Refuse it before it runs, so the caller gets an error rather
      // than a success that is then lost (see promote()).
      if (reloadRequested && isMutation(data.sql)) {
        throw new Error("exec: this tab is reloading to start from the latest snapshot");
      }
      // Some failures (a full disk, out of memory) make SQLite roll the whole transaction
      // back. A caller that caught the error and went on would have each later write
      // committed on its own, and saved without the ones before it.
      if (transactionLost && isMutation(data.sql)) {
        throw new Error("exec: the transaction was rolled back by an earlier failure");
      }
      const before = totalChanges();
      let results;
      try {
        const resultSets = db.exec(data.sql, data.params);
        results = resultSets[0] ?? { values: [] };
        // The web driver reads a write's row count from the first cell of the first
        // result row (SQLDelight's JsWorkerResultWithRowCount and
        // WasmWorkerResultWithRowCount), and a statement with no result set answers
        // empty values, so it counted 0 rows (#1404). A single row write with no result
        // set answers its count in that shape instead. A row write that returns rows
        // (RETURNING) keeps its own result set, and a read never gets a phantom row.
        if (!resultSets[0] && isSingleRowWrite(data.sql)) {
          results = { values: [[totalChanges() - before]], columns: ["changes"] };
        }
      } catch (e) {
        if (inTransaction && !transactionIsOpen()) transactionLost = true;
        throw e;
      } finally {
        // Accounted even when the batch throws: each statement is committed on its
        // own, so the ones before the failing one are in the database already.
        // A statement that changed no row (an INSERT OR IGNORE on a row that
        // exists, say) is not a change this tab holds. See promote().
        const changed = totalChanges() > before;
        if (changed) localWrites = true;
        // A row-only write that changed no row is not saved (see isRowWriteOnly).
        if (changed || (isMutation(data.sql) && !isRowWriteOnly(data.sql))) markDirty();
      }
      return postMessage({ id: data.id, results });
    }
    case "begin_transaction": {
      // Changes committed before this transaction cannot be exported once it is
      // open, and the page may go away before it ends. Export them now, while
      // export() still works, so a pagehide mid-transaction loses nothing older.
      // A save already waiting exported when it was asked for (see saveSnapshot).
      if (dirty && isWriter) {
        if (debounceTimer !== null) {
          clearTimeout(debounceTimer);
          debounceTimer = null;
        }
        dirty = false;
        saveSnapshot();
      }
      try {
        db.exec("BEGIN TRANSACTION;");
      } catch (e) {
        closeTransaction(e);
        throw e;
      }
      inTransaction = true;
      return postMessage({ id: data.id, results: { values: [] } });
    }
    case "end_transaction": {
      try {
        db.exec("END TRANSACTION;");
      } catch (e) {
        closeTransaction(e);
        throw e;
      }
      transactionEnded();
      return postMessage({ id: data.id, results: { values: [] } });
    }
    case "rollback_transaction": {
      try {
        db.exec("ROLLBACK TRANSACTION;");
      } catch (e) {
        closeTransaction(e);
        // With no transaction open its writes are gone, which is what was asked for.
        if (transactionBroken) throw e;
        return postMessage({ id: data.id, results: { values: [] } });
      }
      transactionEnded();
      return postMessage({ id: data.id, results: { values: [] } });
    }
    // Ours, not SQLDelight's: posted by the main thread on `pagehide`, since a
    // worker cannot observe the page going away. Best-effort — the browser may
    // kill the tab before IndexedDB commits, which is what bounds the loss
    // window at DEBOUNCE_MS of idle rather than at zero.
    case "flush":
      return flush().then(() => postMessage({ id: data.id, results: { values: [] } }));
    // Also ours. Hands us the MessagePort that persistence announcements go
    // out on — see announce(). Deliberately answered with **no** reply on this
    // channel: a reply would be a message the driver has to parse, and the
    // whole point of the separate port is that it does not have to.
    case "muviss_persistence_port":
      persistencePort = this.ports[0];
      if (lastPersistence) persistencePort.postMessage(lastPersistence);
      return;
    default:
      throw new Error(`Unsupported action: ${data && data.action}`);
  }
}

function onError(err) {
  return postMessage({ id: this.data.id, error: err });
}

if (typeof importScripts === "function") {
  db = null;
  const sqlModuleReady = createDatabase();
  self.onmessage = (event) => {
    return sqlModuleReady.then(onModuleReady.bind(event)).catch(onError.bind(event));
  };
}
