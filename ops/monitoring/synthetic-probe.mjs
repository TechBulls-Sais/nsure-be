#!/usr/bin/env node
// NS-NFR-001: synthetic journey probe. Runs the journeys a user depends on, end to end, against a live installation
// and reports each one's outcome and time, so availability is measured on journeys rather than on a health check.
//
//   node ops/monitoring/synthetic-probe.mjs --base https://<host>/api [--out-dir /var/lib/nsure/probe] [--quiet]
//
// Journeys: public configuration (the apps can start), staff sign-in with the one-time code, staff overview (alerts
// and work queue), customer and policy search, quote calculation, customer sign-in and portal, actuator health. Each
// result line is appended to <out-dir>/probe-YYYY-MM.jsonl ({at, journey, ok, ms, status, detail}); the availability
// per journey over the month is (ok runs / runs), which is the SLO evidence for 99.9 % (about 43 minutes a month).
// Run it every minute or five from a host outside the installation's network (cron or a systemd timer):
//
//   */5 * * * * node /opt/nsure/ops/monitoring/synthetic-probe.mjs --base https://nsure.example/api --quiet
//
// Credentials: NSURE_PROBE_STAFF / NSURE_PROBE_STAFF_PASSWORD (a read-only staff login; on a real installation a
// dedicated probe account with its own one-time code delivery, or NSURE_ONE_TIME_CODE), NSURE_PROBE_CUSTOMER /
// NSURE_PROBE_CUSTOMER_PASSWORD (a probe customer). Defaults are the demo logins. Exit 1 when any journey failed.
//
//   node ops/monitoring/synthetic-probe.mjs --report [--out-dir …]   availability per journey from the month's lines
import fs from "node:fs";
import path from "node:path";
import { client } from "../load/nsure-client.mjs";

const argv = process.argv.slice(2);
const opt = (name, fallback) => {
  const i = argv.indexOf("--" + name);
  return i >= 0 && argv[i + 1] && !argv[i + 1].startsWith("--") ? argv[i + 1] : fallback;
};
const outDir = opt("out-dir", process.env.NSURE_PROBE_DIR || path.join(process.cwd(), "probe-results"));
const month = new Date().toISOString().slice(0, 7);
const file = path.join(outDir, `probe-${month}.jsonl`);

if (argv.includes("--report")) {
  const lines = fs.existsSync(file) ? fs.readFileSync(file, "utf8").trim().split("\n").filter(Boolean).map((l) => JSON.parse(l)) : [];
  const by = {};
  for (const l of lines) (by[l.journey] ||= []).push(l);
  console.log(`availability ${month} (${file})`);
  for (const [j, runs] of Object.entries(by)) {
    const ok = runs.filter((r) => r.ok).length;
    const sorted = runs.map((r) => r.ms).sort((a, b) => a - b);
    console.log(`  ${j.padEnd(26)} ${((ok / runs.length) * 100).toFixed(3)} % of ${runs.length} runs, p95 ${Math.round(sorted[Math.ceil(0.95 * sorted.length) - 1])} ms`);
  }
  process.exit(0);
}

const api = client(opt("base", process.env.NSURE_API_URL || "http://127.0.0.1:8091"), { timeoutMs: 10000 });
const results = [];
async function journey(name, fn) {
  const t0 = performance.now();
  let ok = false;
  let detail = "";
  let status = null;
  try {
    const r = await fn();
    ok = true;
    status = r?.status ?? null;
    detail = r?.detail || "";
  } catch (e) {
    detail = e.message;
    status = e.status ?? null;
  }
  results.push({ at: new Date().toISOString(), journey: name, ok, ms: Math.round(performance.now() - t0), status, detail });
}
const expect200 = (r, what) => {
  if (r.error || r.status !== 200) {
    const e = new Error(`${what}: ${r.error || "HTTP " + r.status}`);
    e.status = r.status;
    throw e;
  }
  return r;
};

let staff = null;
let customer = null;
await journey("public-config", async () => {
  const r = expect200(await api.call("GET", "/public/config"), "public config");
  return { status: r.status, detail: r.data?.insurerCode };
});
await journey("health", async () => {
  const r = await api.call("GET", "/actuator/health");
  if (r.status !== 200 || r.data?.status !== "UP") throw new Error(`health: ${r.status} ${r.data?.status || r.error || ""}`);
  return { status: r.status };
});
await journey("staff-sign-in", async () => {
  staff = await api.signIn(process.env.NSURE_PROBE_STAFF || "compliance", process.env.NSURE_PROBE_STAFF_PASSWORD || "password");
  return { status: 200 };
});
await journey("staff-overview", async () => {
  if (!staff) throw new Error("no staff session");
  expect200(await api.call("GET", "/me", { token: staff.token }), "me");
  expect200(await api.call("GET", "/me/alerts", { token: staff.token }), "alerts");
  return expect200(await api.call("GET", "/ops/queue", { token: staff.token }), "work queue");
});
await journey("customer-policy-search", async () => {
  if (!staff) throw new Error("no staff session");
  expect200(await api.call("GET", "/portfolio/customers", { token: staff.token }), "customers");
  const r = expect200(await api.call("GET", "/portfolio/policies", { token: staff.token }), "policies");
  return { status: r.status, detail: `${Array.isArray(r.data) ? r.data.length : "?"} policies` };
});
await journey("quote", async () => {
  if (!staff) throw new Error("no staff session");
  const r = expect200(await api.call("POST", "/portfolio/calculation-test", { token: staff.token, body: { product: process.env.NSURE_PROBE_PRODUCT || "Term Life", tier: process.env.NSURE_PROBE_TIER || "Bronze", dateOfBirth: "1985-06-15" } }), "calculation");
  return { status: r.status, detail: "premium " + r.data?.result?.premium };
});
await journey("customer-portal", async () => {
  customer = await api.signIn(process.env.NSURE_PROBE_CUSTOMER || "customer", process.env.NSURE_PROBE_CUSTOMER_PASSWORD || "password");
  return expect200(await api.call("GET", "/portfolio/shop", { token: customer.token }), "portal");
});
// Sessions are closed so the probe leaves nothing open.
for (const s of [staff, customer]) if (s?.token) await api.call("DELETE", "/auth/session", { token: s.token });

fs.mkdirSync(outDir, { recursive: true });
fs.appendFileSync(file, results.map((r) => JSON.stringify(r)).join("\n") + "\n");
const failed = results.filter((r) => !r.ok);
if (!argv.includes("--quiet") || failed.length) {
  for (const r of results) console.log(`${r.ok ? "ok  " : "FAIL"} ${r.journey.padEnd(24)} ${String(r.ms).padStart(6)} ms ${r.detail || ""}`);
}
process.exit(failed.length ? 1 : 0);
