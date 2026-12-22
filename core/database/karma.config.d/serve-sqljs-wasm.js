// The worker fetches `/sql-wasm.wasm` from the page's root, where the web app's webpack
// config puts it. Karma serves it there for the tests that start the real worker
// (WebTransactionTest).
const sqlWasm = require.resolve("sql.js/dist/sql-wasm.wasm");
config.files.push({ pattern: sqlWasm, included: false, served: true, watched: false });
config.proxies = { ...config.proxies, "/sql-wasm.wasm": `/absolute${sqlWasm}` };
