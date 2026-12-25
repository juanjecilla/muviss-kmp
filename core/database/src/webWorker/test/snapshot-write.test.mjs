// Snapshot-write failures reach the persistence channel (#292).
//
// The worker is one classic-worker script with no exports, so it is loaded the
// way a browser would run it: into a fresh realm with the browser globals it
// touches faked. Its `import` of sql.js is the one line that cannot run there;
// it is swapped for a stub, since nothing here executes SQL. Top-level `let`s
// are shared by every script run in the same realm, which is how the test sets
// the worker's state and calls its functions.
//
// Run: node --test core/database/src/webWorker/test/snapshot-write.test.mjs
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import vm from "node:vm";

const WORKER = new URL("../muviss-sqljs.worker.js", import.meta.url);
const IMPORT = 'import initSqlJs from "sql.js";';
const KEY = "muviss.db";

// An IndexedDB whose `put` fails when `failing` is true as it settles, and
// whose transaction only aborts (as a full quota does) when `aborting` is. With
// `throwing`, `put` itself throws synchronously instead, as a DataCloneError
// does. With `hold`, each put waits until the test releases it, to make writes
// overlap.
// The generation record is read by `get` and written by `put`, like the snapshot
// itself. Only the snapshot's put is a write that can fail or be held, so the
// generation put rides along with it and is applied only when the snapshot
// write succeeds.
function fakeIndexedDb() {
  const fake = { failing: false, aborting: false, throwing: false, puts: [], holds: [], generation: 0 };
  fake.open = () => {
    const req = {};
    queueMicrotask(() => {
      req.result = {
        objectStoreNames: { contains: () => true },
        transaction: () => {
          const tx = {
            objectStore: () => ({
              get: () => {
                const getReq = {};
                queueMicrotask(() => {
                  getReq.result = fake.generation;
                  // As in a browser, an exception from a request handler aborts the transaction.
                  try {
                    getReq.onsuccess();
                  } catch (e) {
                    tx.error = e;
                    tx.onabort?.();
                  }
                });
                return getReq;
              },
              put: (value, key) => {
                if (key !== KEY) {
                  tx.nextGeneration = value;
                  return;
                }
                if (fake.throwing) throw new Error("DataCloneError");
                const settle = () => {
                  if (fake.aborting) {
                    tx.error = new Error("QuotaExceededError");
                    tx.onabort?.();
                  } else if (fake.failing) {
                    tx.error = new Error("QuotaExceededError");
                    tx.onerror();
                  } else {
                    fake.puts.push(value);
                    fake.generation = tx.nextGeneration;
                    tx.oncomplete();
                  }
                };
                if (fake.hold) fake.holds.push(settle);
                else queueMicrotask(settle);
              },
            }),
          };
          return tx;
        },
      };
      req.onsuccess();
    });
    return req;
  };
  return fake;
}

// `sqlite`, when given, is the database the worker runs against (see fakeSqlite).
function loadWorker(sqlite = null) {
  const source = readFileSync(WORKER, "utf8");
  assert.ok(source.includes(IMPORT), "the worker's sql.js import moved; update this test");
  const indexedDB = fakeIndexedDb();
  const announced = [];
  const context = vm.createContext({
    indexedDB,
    navigator: { locks: { request: () => new Promise(() => {}) } },
    console: { warn() {}, log() {}, error() {} },
    setTimeout,
    clearTimeout,
    queueMicrotask,
    Promise,
    DOMException,
  });
  vm.runInContext(source.replace(IMPORT, "const initSqlJs = async () => ({});"), context);
  // Copied on this side: an object made in the worker's realm has that realm's
  // Object.prototype, and deepEqual would refuse it.
  Object.assign(context, { __version: { n: 0 }, __post: (m) => announced.push({ ...m }), __sqlite: sqlite });
  vm.runInContext(
    "isWriter = true; postMessage = () => {};" +
      `db = ${sqlite ? "__sqlite" : "{ export: () => `snapshot ${++__version.n}` }"};` +
      "persistencePort = { postMessage: __post };",
    context,
  );
  const run = (code) => vm.runInContext(code, context);
  return { indexedDB, announced, run };
}

test("a failed put is announced, and the next successful write clears it", async () => {
  const { indexedDB, announced, run } = loadWorker();

  indexedDB.failing = true;
  await run("saveSnapshot()");
  assert.deepEqual(announced.at(-1), { writer: true, supported: true, lastWriteFailed: true, stale: false, reload: false });

  indexedDB.failing = false;
  await run("saveSnapshot()");
  assert.deepEqual(announced.at(-1), { writer: true, supported: true, lastWriteFailed: false, stale: false, reload: false });
  assert.equal(indexedDB.puts.length, 1);
});

test("a put that throws synchronously is a failed write, and the next good one clears it", async () => {
  const { indexedDB, announced, run } = loadWorker();

  indexedDB.throwing = true;
  await run("saveSnapshot()");
  assert.deepEqual(announced.at(-1), { writer: true, supported: true, lastWriteFailed: true, stale: false, reload: false });

  indexedDB.throwing = false;
  await run("saveSnapshot()");
  assert.deepEqual(announced.at(-1), { writer: true, supported: true, lastWriteFailed: false, stale: false, reload: false });
  assert.equal(indexedDB.puts.length, 1);
});

test("a second failure in a row is not announced again", async () => {
  const { indexedDB, announced, run } = loadWorker();
  indexedDB.failing = true;
  await run("saveSnapshot()");
  await run("saveSnapshot()");
  assert.equal(announced.length, 1);
});

test("writes run in order, so an older write cannot clear a newer failure", async () => {
  const { indexedDB, announced, run } = loadWorker();
  indexedDB.hold = true;

  // The older write will succeed, the newer one will fail. Unserialized, the
  // newer put could be issued first and the older success would land last.
  const older = run("saveSnapshot()");
  const newer = run("saveSnapshot()");
  await new Promise((r) => setTimeout(r, 10));
  assert.equal(indexedDB.holds.length, 1, "the newer write started before the older one finished");

  indexedDB.holds.shift()(); // the older write succeeds
  await new Promise((r) => setTimeout(r, 10));
  indexedDB.failing = true;
  await new Promise((r) => setTimeout(r, 10));
  indexedDB.holds.shift()(); // the newer write fails
  await Promise.all([older, newer]);

  assert.deepEqual(indexedDB.puts, ["snapshot 1"]);
  assert.equal(announced.at(-1).lastWriteFailed, true);
});

test("an aborted transaction is a failed write, and does not block the next one", async () => {
  const { indexedDB, announced, run } = loadWorker();
  const settled = (p) =>
    Promise.race([p, new Promise((_, reject) => setTimeout(() => reject(new Error("write never settled")), 200))]);

  indexedDB.aborting = true;
  await settled(run("saveSnapshot()"));
  assert.equal(announced.at(-1).lastWriteFailed, true);

  indexedDB.aborting = false;
  await settled(run("saveSnapshot()"));
  assert.equal(announced.at(-1).lastWriteFailed, false);
  assert.deepEqual(indexedDB.puts, ["snapshot 2"]);
});

// #637: sql.js 1.15.2 throws from export() inside an open write transaction. A
// snapshot that comes due then must wait for the transaction, not fail.
test("a snapshot due inside a transaction waits for it instead of failing", async () => {
  const { indexedDB, announced, run } = loadWorker();
  run(
    "db = { exec: (sql) => { if (/^BEGIN/.test(sql)) db.open = true; if (/^(END|ROLLBACK)/.test(sql)) db.open = false; return /total_changes/.test(sql) ? [{ values: [[0]] }] : []; }," +
      " export: () => { if (db.open) throw new Error('cannot export during a transaction'); return `snapshot ${++__version.n}`; } };" +
      "postMessage = () => {};",
  );
  run('onModuleReady.call({ data: { action: "begin_transaction", id: 1 } })');
  await run("saveSnapshot()");
  assert.equal(indexedDB.puts.length, 0, "nothing exported mid-transaction");
  assert.equal(announced.length, 0, "and no unsaved-changes banner");

  run('onModuleReady.call({ data: { action: "end_transaction", id: 2 } })');
  await run("flush()");
  assert.deepEqual(indexedDB.puts, ["snapshot 1"]);
  assert.equal(announced.length, 0);
});

test("a snapshot due inside a rolled-back transaction is still taken", async () => {
  const { indexedDB, run } = loadWorker();
  run("db.exec = (sql) => (/total_changes/.test(sql) ? [{ values: [[0]] }] : []); postMessage = () => {};");
  run('onModuleReady.call({ data: { action: "begin_transaction", id: 1 } })');
  await run("saveSnapshot()");
  run('onModuleReady.call({ data: { action: "rollback_transaction", id: 2 } })');
  await run("flush()");
  assert.deepEqual(indexedDB.puts, ["snapshot 1"]);
});

// A stand-in for the SQLite connection, with the behaviour the worker depends on:
// a transaction holds its writes until END, a failed END may leave the transaction
// open (a deferred constraint) or undo it (a full disk, or an I/O error), and
// export() cannot run inside an open transaction. `fail` names the next boundary to
// throw, once; `undone` makes the throw also undo the transaction. A write counts one
// changed row, cumulatively, so total_changes() moves as SQLite's does: without that
// a row-only write never marks the tab dirty, and a test of "nothing is saved" has no
// pending save for the transactionBroken guard to refuse (#909).
function fakeSqlite({ begin = false, end = false, rollback = false, undone = false } = {}) {
  const faults = { begin, end, rollback };
  const undo = (sqlite) => {
    sqlite.open = false;
    sqlite.pending = [];
  };
  const sqlite = {
    open: false,
    pending: [],
    committed: [],
    changes: 0,
    exec(sql) {
      const verb = sql.trim().split(/\s+/)[0].toUpperCase();
      if (verb === "BEGIN") {
        if (faults.begin) {
          faults.begin = false;
          throw new Error("begin failed");
        }
        sqlite.open = true;
        return [];
      }
      if (verb === "END") {
        if (faults.end) {
          faults.end = false;
          if (undone) undo(sqlite);
          throw new Error("end failed");
        }
        sqlite.committed.push(...sqlite.pending);
        undo(sqlite);
        return [];
      }
      if (verb === "ROLLBACK") {
        if (faults.rollback) {
          faults.rollback = false;
          if (undone) undo(sqlite);
          throw new Error("rollback failed");
        }
        undo(sqlite);
        return [];
      }
      if (/total_changes/i.test(sql)) return [{ values: [[sqlite.changes]] }];
      sqlite.changes += 1;
      if (sqlite.open) sqlite.pending.push(sql);
      else sqlite.committed.push(sql);
      return [];
    },
    // The stored snapshot is the committed text, so a test can read what was saved.
    export() {
      if (sqlite.open) throw new Error("cannot export during a transaction");
      return sqlite.committed.join(";");
    },
    close() {},
  };
  return sqlite;
}

// The Kotlin side, as SQLDelight 2.4.1's WebWorkerDriver runs its transactions
// (read from the compiled driver): a transaction moves the driver's current
// pointer to itself before it sends BEGIN, sends BEGIN only when it has no
// enclosing transaction, sends END or ROLLBACK only from the outermost one, and
// moves the pointer back only when that send succeeds. So after a throw the
// pointer stays on a transaction that is over, and the next transaction is nested.
function kotlinDriver(run) {
  const send = (action, sql) =>
    run(`onModuleReady.call({ data: { action: ${JSON.stringify(action)}, sql: ${JSON.stringify(sql ?? "")}, id: 1 } })`);
  let current = null;
  return {
    begin() {
      const tx = { enclosing: current };
      current = tx;
      if (tx.enclosing === null) send("begin_transaction");
      return tx;
    },
    end(tx, successful) {
      if (tx.enclosing === null) send(successful ? "end_transaction" : "rollback_transaction");
      current = tx.enclosing;
    },
    exec: (sql) => send("exec", sql),
  };
}

// After a failed boundary the later write is pending (the fake counts its row), and the
// worker still believes it is inside the failed transaction, which alone would defer the
// save. Clearing that belief leaves the transactionBroken guard as the only thing between
// the pending write and the store.
function pendingWriteIsRefused(run) {
  assert.equal(run("dirty"), true, "the later write should be pending");
  run("inTransaction = false");
}

// The control for the three tests below: the same two transactions with every boundary
// succeeding are saved, so their "nothing is saved" is the guard's doing, not an
// idle tab's.
test("the same transactions with every boundary succeeding are saved", async () => {
  const { indexedDB, announced, run } = loadWorker(fakeSqlite());
  const driver = kotlinDriver(run);
  const t1 = driver.begin();
  driver.exec("UPDATE t SET x = 1");
  driver.end(t1, true);
  const t2 = driver.begin();
  driver.exec("INSERT B");
  driver.end(t2, true);
  await run("flush()");
  // One snapshot per committed transaction; the last holds both.
  assert.match(indexedDB.puts.at(-1), /UPDATE t SET x = 1.*INSERT B/);
  assert.deepEqual(announced, []);
});

// A COMMIT that throws leaves the driver's pointer on a transaction that is over.
// Its next transaction is nested: no BEGIN, and its writes run outside any
// transaction. Those must not reach the store, and the failure must be announced.
test("a COMMIT that throws keeps the tab from saving anything after it", async () => {
  const { indexedDB, announced, run } = loadWorker(fakeSqlite({ end: true, undone: true }));
  const driver = kotlinDriver(run);
  const t1 = driver.begin();
  driver.exec("UPDATE t SET x = 1");
  assert.throws(() => driver.end(t1, true), /end failed/);
  const t2 = driver.begin();
  driver.exec("INSERT B");
  driver.end(t2, false);
  pendingWriteIsRefused(run);
  await run("flush()");
  assert.deepEqual(indexedDB.puts, []);
  assert.equal(announced.at(-1).lastWriteFailed, true);
});

// A ROLLBACK that throws after SQLite already undid the transaction: the nested
// transaction's writes then autocommit. Nothing autocommitted may be saved either.
test("a ROLLBACK that throws keeps the tab from saving the writes that follow it", async () => {
  const { indexedDB, announced, run } = loadWorker(fakeSqlite({ rollback: true, undone: true }));
  const driver = kotlinDriver(run);
  const t1 = driver.begin();
  driver.exec("UPDATE t SET x = 1");
  assert.throws(() => driver.end(t1, false), /rollback failed/);
  const t2 = driver.begin();
  driver.exec("INSERT B");
  driver.end(t2, true);
  pendingWriteIsRefused(run);
  await run("flush()");
  assert.deepEqual(indexedDB.puts, []);
  assert.equal(announced.at(-1).lastWriteFailed, true);
});

// A BEGIN that throws: the pointer is already on the transaction, so the next one is
// nested and runs without a transaction. Its writes must not be saved either.
test("a BEGIN that throws keeps the tab from saving the writes that follow it", async () => {
  const { indexedDB, announced, run } = loadWorker(fakeSqlite({ begin: true }));
  const driver = kotlinDriver(run);
  assert.throws(() => driver.begin(), /begin failed/);
  const t2 = driver.begin();
  driver.exec("INSERT B");
  driver.end(t2, true);
  pendingWriteIsRefused(run);
  await run("flush()");
  assert.deepEqual(indexedDB.puts, []);
  assert.equal(announced.at(-1).lastWriteFailed, true);
});

test("changes committed before a transaction are saved before it opens", async () => {
  const { indexedDB, announced, run } = loadWorker();
  // The UPDATE changes one row, so the fake counts it, as SQLite would.
  run(
    "db = { changes: 0, exec: (sql) => { if (/^BEGIN/.test(sql)) db.open = true; if (/^(END|ROLLBACK)/.test(sql)) db.open = false; if (/^UPDATE/.test(sql)) db.changes += 1; return /total_changes/.test(sql) ? [{ values: [[db.changes]] }] : []; }," +
      " export: () => { if (db.open) throw new Error('cannot export during a transaction'); return `snapshot ${++__version.n}`; } };" +
      "postMessage = () => {};",
  );
  run('onModuleReady.call({ data: { action: "exec", sql: "UPDATE t SET x = 1", id: 1 } })');
  run('onModuleReady.call({ data: { action: "begin_transaction", id: 2 } })');
  // The page goes away here, mid-transaction: the earlier write must already be on its way.
  await run("saveChain");
  assert.deepEqual(indexedDB.puts, ["snapshot 1"]);
  assert.equal(announced.length, 0);
});

test("a save queued behind a slow one still holds the changes made before a transaction", async () => {
  const { indexedDB, announced, run } = loadWorker();
  run(
    "db = { exec: (sql) => { if (/^BEGIN/.test(sql)) db.open = true; if (/^(END|ROLLBACK)/.test(sql)) db.open = false; return /total_changes/.test(sql) ? [{ values: [[0]] }] : []; }," +
      " export: () => { if (db.open) throw new Error('cannot export during a transaction'); return `snapshot ${++__version.n}`; } };" +
      "postMessage = () => {};",
  );
  indexedDB.hold = true;
  const first = run("saveSnapshot()"); // a slow write in flight
  await new Promise((r) => setTimeout(r, 10));
  const second = run("saveSnapshot()"); // the debounce fires again: queued behind it
  run('onModuleReady.call({ data: { action: "begin_transaction", id: 1 } })');
  indexedDB.holds.shift()();
  await new Promise((r) => setTimeout(r, 10));
  indexedDB.holds.shift()();
  await Promise.all([first, second]);
  assert.deepEqual(indexedDB.puts, ["snapshot 1", "snapshot 2"]);
  assert.equal(announced.length, 0);
});

test("a stalled write keeps one export waiting, the newest", async () => {
  const { indexedDB, run } = loadWorker();
  indexedDB.hold = true;
  const done = run("saveSnapshot()"); // stalls
  await new Promise((r) => setTimeout(r, 10));
  for (let i = 0; i < 5; i++) run("saveSnapshot()"); // five more debounces meanwhile
  assert.equal(run("waiting.bytes"), "snapshot 6", "only the newest export is kept");
  indexedDB.holds.shift()();
  await new Promise((r) => setTimeout(r, 10));
  indexedDB.holds.shift()();
  await done;
  assert.deepEqual(indexedDB.puts, ["snapshot 1", "snapshot 6"]);
});

test("a failed export keeps the good copy waiting and still reports the failure", async () => {
  const { indexedDB, announced, run } = loadWorker();
  indexedDB.hold = true;
  const done = run("saveSnapshot()"); // snapshot 1, stalls
  await new Promise((r) => setTimeout(r, 10));
  run("saveSnapshot()"); // snapshot 2 waits
  run("db.export = () => { throw new Error('export failed'); }; saveSnapshot()");
  indexedDB.holds.shift()();
  await new Promise((r) => setTimeout(r, 10));
  indexedDB.holds.shift()();
  await done;
  assert.deepEqual(indexedDB.puts, ["snapshot 1", "snapshot 2"]);
  assert.equal(announced.at(-1).lastWriteFailed, true);
});

// A save that began before a transaction boundary failed can finish after it. Its
// success must not clear the failure: the tab stopped saving, and announcing it as
// saving again would hide that the newest changes are not saved.
test("a save in flight when a transaction boundary fails does not clear the failure", async () => {
  const { indexedDB, announced, run } = loadWorker();
  indexedDB.hold = true;
  run("saveSnapshot()");
  await new Promise((resolve) => setTimeout(resolve, 10));
  assert.equal(indexedDB.holds.length, 1, "the save is waiting on its IndexedDB write");
  run('breakTransaction(new Error("boundary failed"))');
  indexedDB.holds.forEach((release) => release());
  await run("saveChain");
  assert.equal(announced.at(-1).lastWriteFailed, true, "the failure is still announced");
});

// The worker's own classification of what counts as a write (see isMutation).
test("a WITH statement is a read unless it writes, on whole words only", () => {
  const { run } = loadWorker();
  const mutates = (sql) => run(`isMutation(${JSON.stringify(sql)})`);
  // The rewatch queries in EpisodePlay.sq: reads, and must not dirty a writer.
  assert.equal(mutates("WITH p AS (SELECT mediaId FROM episodePlay WHERE deleted = 0) SELECT mediaId FROM p"), false);
  assert.equal(mutates("WITH c AS (SELECT 1 AS n) SELECT n FROM c"), false);
  assert.equal(mutates("WITH c AS (SELECT 1) INSERT INTO t SELECT * FROM c"), true);
  assert.equal(mutates("WITH c AS (SELECT 1) DELETE FROM t"), true);
  assert.equal(mutates("WITH c AS (SELECT 1) REPLACE INTO t SELECT * FROM c"), true);
  assert.equal(mutates("WITH c AS (SELECT 1) UPDATE t SET x = 1"), true);
});

// stripSqlComments must strip what the regex it replaced stripped, and must stay
// linear on an unclosed `/*` followed by many more (the regex took quadratic time).
test("comment stripping matches the regex it replaced, and is linear", () => {
  const { run } = loadWorker();
  const strip = (sql) => run(`stripSqlComments(${JSON.stringify(sql)})`);
  const regex = (sql) => sql.replace(/--[^\n]*|\/\*[\s\S]*?\*\//g, "");
  const cases = [
    "SELECT 1 -- trailing\nFROM t",
    "/* block */ SELECT 1",
    "SELECT /* a */ 1 /* b */ FROM t",
    "/*/ still open */ SELECT 1",
    "/* unclosed -- and a dash comment\nSELECT 1",
    "-- only a comment",
    "/* first */ /* second",
    "SELECT '--not a comment?' FROM t",
    "a /*/ b */ c",
    "--\n/**/",
    "/*a*/-- x\n/*b",
  ];
  for (const sql of cases) assert.equal(strip(sql), regex(sql), JSON.stringify(sql));

  const pathological = "/*a".repeat(100_000);
  const started = Date.now();
  assert.equal(strip(pathological), pathological);
  assert.ok(Date.now() - started < 1000, "stripping an unclosed /* run is linear");
});

// An INSERT OR IGNORE that ignored its row, or an UPDATE that matched none, changes
// nothing the stored snapshot lacks, so it is not saved. DDL is always saved: its
// change is invisible to total_changes(), and a migration must survive a reload.
test("a row write that changes no row is not saved, but a schema change is", async () => {
  const { indexedDB, run } = loadWorker();
  run(
    "db = { changes: 0, exec: (sql) => { if (!/NO-OP/.test(sql) && /^(INSERT|UPDATE|DELETE)/.test(sql)) db.changes += 1; return /total_changes/.test(sql) ? [{ values: [[db.changes]] }] : []; }," +
      " export: () => `snapshot ${++__version.n}` };" +
      "postMessage = () => {};",
  );
  run('onModuleReady.call({ data: { action: "exec", sql: "INSERT OR IGNORE INTO t VALUES (1) NO-OP", id: 1 } })');
  await run("flush()");
  assert.deepEqual(indexedDB.puts, [], "a write that changed no row is not saved");

  run('onModuleReady.call({ data: { action: "exec", sql: "CREATE TABLE u (x)", id: 2 } })');
  await run("flush()");
  assert.deepEqual(indexedDB.puts, ["snapshot 1"], "a schema change is saved even with no row changed");
});

// A stand-in whose transactions hold their writes until COMMIT and whose ROLLBACK
// discards them, as SQLite's do. total_changes() counts every row a statement changed,
// including one a later ROLLBACK undid, as SQLite's does too.
function transactionalSqlite() {
  const sqlite = {
    open: false,
    changes: 0,
    pending: [],
    committed: [],
    exec(sql) {
      const verb = sql.trim().split(/\s+/)[0].toUpperCase();
      if (verb === "BEGIN") {
        sqlite.open = true;
        return [];
      }
      if (verb === "END" || verb === "COMMIT") {
        sqlite.committed.push(...sqlite.pending);
        sqlite.pending = [];
        sqlite.open = false;
        return [];
      }
      if (verb === "ROLLBACK") {
        sqlite.pending = [];
        sqlite.open = false;
        return [];
      }
      if (/total_changes/i.test(sql)) return [{ values: [[sqlite.changes]] }];
      if (/^(INSERT|UPDATE|DELETE)/i.test(sql)) {
        sqlite.changes += 1;
        (sqlite.open ? sqlite.pending : sqlite.committed).push(sql);
      }
      return [];
    },
    export() {
      if (sqlite.open) throw new Error("cannot export during a transaction");
      return sqlite.committed.join(";");
    },
    close() {},
  };
  return sqlite;
}

// No-op saves must not reach the store: each would advance the generation for a
// tab that is waiting with changes of its own. Each case first saves one real change
// as a baseline, then checks that the no-op adds no write.
test("an empty transaction saves nothing", async () => {
  const { indexedDB, run } = loadWorker(transactionalSqlite());
  run('onModuleReady.call({ data: { action: "exec", sql: "INSERT A", id: 1 } })');
  await run("flush()");
  assert.equal(indexedDB.puts.length, 1, "the baseline is saved");
  run('onModuleReady.call({ data: { action: "begin_transaction", id: 2 } })');
  run('onModuleReady.call({ data: { action: "end_transaction", id: 3 } })');
  await run("flush()");
  assert.equal(indexedDB.puts.length, 1, "an empty transaction is not a save");
});

test("a rollback that undoes its transaction's changes saves nothing", async () => {
  const { indexedDB, run } = loadWorker(transactionalSqlite());
  run('onModuleReady.call({ data: { action: "exec", sql: "INSERT A", id: 1 } })');
  await run("flush()");
  run('onModuleReady.call({ data: { action: "begin_transaction", id: 2 } })');
  run('onModuleReady.call({ data: { action: "exec", sql: "INSERT X", id: 3 } })');
  run('onModuleReady.call({ data: { action: "rollback_transaction", id: 4 } })');
  await run("flush()");
  assert.equal(indexedDB.puts.length, 1, "the rolled-back change is not saved as a new snapshot");
});

test("a batch of only whitespace or comments saves nothing", async () => {
  const { indexedDB, run } = loadWorker(transactionalSqlite());
  run('onModuleReady.call({ data: { action: "exec", sql: "INSERT A", id: 1 } })');
  await run("flush()");
  run('onModuleReady.call({ data: { action: "exec", sql: "  -- nothing to run\\n /* at all */ ", id: 2 } })');
  await run("flush()");
  assert.equal(indexedDB.puts.length, 1, "a batch with nothing to run is not a save");
});

test("a transaction that commits a change is still saved", async () => {
  const { indexedDB, run } = loadWorker(transactionalSqlite());
  run('onModuleReady.call({ data: { action: "begin_transaction", id: 1 } })');
  run('onModuleReady.call({ data: { action: "exec", sql: "INSERT Y", id: 2 } })');
  run('onModuleReady.call({ data: { action: "end_transaction", id: 3 } })');
  await run("flush()");
  assert.equal(indexedDB.puts.length, 1, "a committed change is saved");
});

// The web driver reads a write's row count from the first cell of the first result
// row, and a statement with no result set answers empty values (#1404). The worker
// answers a single row write with its own count in that shape, and nothing else.
function execReplies(sqlite, sql) {
  const { run } = loadWorker(sqlite);
  run("globalThis.__replies = []; postMessage = (m) => __replies.push(m);");
  run(`onModuleReady.call({ data: { action: "exec", sql: ${JSON.stringify(sql)}, id: 7 } })`);
  // Copied on this side: an object made in the worker's realm has that realm's prototypes (see loadWorker).
  return JSON.parse(JSON.stringify(run("__replies")[0]));
}

test("an UPDATE that changed rows answers the count the web driver reads (#1404)", () => {
  const sqlite = fakeSqlite();
  sqlite.exec("INSERT seed");
  sqlite.exec("INSERT seed");
  const reply = execReplies(sqlite, "UPDATE collectionEntry SET deleted = 1");
  assert.deepEqual(reply, { id: 7, results: { values: [[1]], columns: ["changes"] } });
});

test("an INSERT OR IGNORE that changed nothing answers 0", () => {
  const sqlite = fakeSqlite();
  const realExec = sqlite.exec;
  // SQLite changes no row for an ignored insert, so total_changes() does not move.
  sqlite.exec = (sql) => (/^INSERT/.test(sql) ? [] : realExec(sql));
  assert.deepEqual(execReplies(sqlite, "INSERT OR IGNORE INTO appSettings VALUES (1)"), { id: 7, results: { values: [[0]], columns: ["changes"] } });
});

test("a read with no rows is not given a phantom count row", () => {
  const sqlite = fakeSqlite();
  const realExec = sqlite.exec;
  sqlite.exec = (sql) => (/^SELECT/i.test(sql) && !/total_changes/.test(sql) ? [] : realExec(sql));
  assert.deepEqual(execReplies(sqlite, "SELECT * FROM collectionEntry WHERE mediaId = 'x'"), { id: 7, results: { values: [] } });
});

test("a WITH that only reads is not given a count row", () => {
  const sqlite = fakeSqlite();
  const realExec = sqlite.exec;
  sqlite.exec = (sql) => (/^WITH/i.test(sql) ? [] : realExec(sql));
  assert.deepEqual(execReplies(sqlite, "WITH c AS (SELECT 1 AS n) SELECT n FROM c"), { id: 7, results: { values: [] } });
});

test("a write that returns rows keeps the rows it returns", () => {
  const sqlite = fakeSqlite();
  const realExec = sqlite.exec;
  sqlite.exec = (sql) => (/RETURNING/i.test(sql) ? [{ columns: ["mediaId"], values: [["show-1"]] }] : realExec(sql));
  assert.deepEqual(
    execReplies(sqlite, "UPDATE collectionEntry SET deleted = 1 RETURNING mediaId"),
    { id: 7, results: { columns: ["mediaId"], values: [["show-1"]] } },
  );
});

test("a single write with a semicolon inside a string literal keeps the empty answer, never a guessed count", () => {
  // isSingleRowWrite treats any `;` followed by text as a second statement, so a literal that holds one is
  // refused the count. That is the fail-safe direction: the driver reads 0 rows, but no wrong count is reported
  // and the write is still saved, because it is a write that changed a row.
  const sqlite = fakeSqlite();
  assert.deepEqual(execReplies(sqlite, "INSERT INTO collectionEntry VALUES ('a;b')"), { id: 7, results: { values: [] } });
  assert.equal(sqlite.changes, 1, "the row was still written");
});

test("a batch of several statements keeps its empty answer, as its count is not one statement's", () => {
  const sqlite = fakeSqlite();
  assert.deepEqual(execReplies(sqlite, "UPDATE a SET b = 1; UPDATE a SET b = 2"), { id: 7, results: { values: [] } });
});
