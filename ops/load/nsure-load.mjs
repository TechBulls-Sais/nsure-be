#!/usr/bin/env node
// NS-NFR-002 / NS-NFR-004: load and soak harness for one Nsure installation. No dependencies (Node 18+).
//
//   node ops/load/nsure-load.mjs --base http://127.0.0.1:8091 --profile smoke [--workload ops/load/workload.json]
//        [--vus N] [--duration S] [--out report.json]
//
// Virtual users (VUs) start over the ramp and then loop: pick a journey by weight, run its steps with the role's
// session, think for a random time in the profile's range. Sessions are opened once per demo user and shared (the
// per-user budget is nsure.rate-limit.requests-per-minute, default 600: a large run uses more users or a raised
// budget on the test installation). A background job (the asynchronous billing run) is started on a timer to show
// that large jobs do not hold up interactive calls.
//
// The report gives, per step and overall, count, errors, p50/p95/p99/max; per minute, the p95 and throughput (drift
// over a soak); and JVM heap from /actuator/metrics when the signed-in user may read it. Exit 1 when the overall p95 or
// error rate breaks the workload's thresholds.
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { client, summarise } from "./nsure-client.mjs";

const here = path.dirname(fileURLToPath(import.meta.url));
const args = Object.fromEntries(
  process.argv.slice(2).reduce((acc, a, i, all) => (a.startsWith("--") ? [...acc, [a.slice(2), all[i + 1]?.startsWith("--") ? "true" : all[i + 1]]] : acc), []),
);
const workload = JSON.parse(fs.readFileSync(args.workload || path.join(here, "workload.json"), "utf8"));
const profileName = args.profile || "smoke";
const profile = { ...workload.profiles[profileName] };
if (!profile.vus) throw new Error(`No profile ${profileName} in the workload`);
if (args.vus) profile.vus = Number(args.vus);
if (args.duration) profile.durationSeconds = Number(args.duration);
const password = process.env.NSURE_PASSWORD || "password";
const api = client(args.base || process.env.NSURE_API_URL || "http://127.0.0.1:8091");

const samples = [];
const heap = [];
const startedAt = Date.now();
const endAt = startedAt + profile.durationSeconds * 1000;
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const think = () => profile.thinkMs[0] + Math.random() * (profile.thinkMs[1] - profile.thinkMs[0]);

// One session per user, shared by the VUs of its role.
const sessions = {};
for (const [role, users] of Object.entries(workload.users)) {
  sessions[role] = [];
  for (const u of users) {
    try {
      const s = await api.signIn(u, password);
      sessions[role].push({ user: u, token: s.token });
      samples.push({ step: "sign-in", journey: "sign-in", ms: s.ms, ok: true, at: Date.now() });
    } catch (e) {
      console.warn(`skipping ${u}: ${e.message}`);
    }
  }
  if (!sessions[role].length) throw new Error(`No ${role} user could sign in`);
}

const totalWeight = workload.journeys.reduce((n, j) => n + j.weight, 0);
function pickJourney() {
  let r = Math.random() * totalWeight;
  for (const j of workload.journeys) {
    if ((r -= j.weight) <= 0) return j;
  }
  return workload.journeys[0];
}

async function vu(index) {
  await sleep((profile.rampSeconds * 1000 * index) / Math.max(1, profile.vus));
  let n = 0;
  while (Date.now() < endAt) {
    const journey = pickJourney();
    const pool = journey.users ? sessions[journey.role].filter((s) => journey.users.includes(s.user)) : sessions[journey.role];
    const session = pool[(index + n++) % pool.length];
    for (const step of journey.steps) {
      if (Date.now() >= endAt) break;
      const r = await api.call(step.method, step.path, { token: session.token, body: step.body });
      const ok = !r.error && (step.accept || [200]).includes(r.status);
      samples.push({ step: `${journey.name}/${step.name}`, journey: journey.name, ms: r.ms, ok, status: r.status, at: Date.now() });
    }
    await sleep(think());
  }
}

async function background() {
  const bg = workload.background;
  if (!bg || profile.durationSeconds < bg.everySeconds) return;
  const token = sessions.staff.find((s) => s.user === bg.user)?.token || sessions.staff[0].token;
  while (Date.now() + bg.everySeconds * 1000 < endAt) {
    await sleep(bg.everySeconds * 1000);
    const r = await api.call(bg.method, bg.path, { token });
    samples.push({ step: "background/" + bg.path, journey: "background", ms: r.ms, ok: (bg.accept || [202]).includes(r.status), status: r.status, at: Date.now() });
  }
}

async function heapSampler() {
  const token = sessions.staff[0].token;
  while (Date.now() < endAt) {
    const r = await api.call("GET", "/actuator/metrics/jvm.memory.used?tag=area:heap", { token });
    if (r.status === 200) heap.push({ at: Date.now() - startedAt, bytes: r.data?.measurements?.[0]?.value });
    await sleep(Math.min(30000, Math.max(5000, (profile.durationSeconds * 1000) / 20)));
  }
}

console.log(`profile ${profileName}: ${profile.vus} VUs for ${profile.durationSeconds}s (ramp ${profile.rampSeconds}s) against ${api.base}`);
await Promise.all([...Array.from({ length: profile.vus }, (_, i) => vu(i)), background(), heapSampler()]);

const measured = samples.filter((s) => s.journey !== "sign-in" && s.journey !== "background");
const byStep = {};
for (const s of samples) (byStep[s.step] ||= []).push(s);
const minutes = {};
for (const s of measured) (minutes[Math.floor((s.at - startedAt) / 60000)] ||= []).push(s);
const overall = summarise(measured);
const seconds = (Date.now() - startedAt) / 1000;
const report = {
  profile: profileName,
  settings: profile,
  base: api.base,
  startedAt: new Date(startedAt).toISOString(),
  seconds: Math.round(seconds),
  throughputPerSecond: Math.round((measured.length / seconds) * 10) / 10,
  thresholds: workload.thresholds,
  overall,
  steps: Object.fromEntries(Object.entries(byStep).map(([k, v]) => [k, summarise(v)])),
  perMinute: Object.entries(minutes).map(([m, v]) => ({ minute: Number(m), ...summarise(v), perSecond: Math.round((v.length / 60) * 10) / 10 })),
  heap: heap.length ? { samples: heap.length, firstMb: Math.round(heap[0].bytes / 1048576), lastMb: Math.round(heap.at(-1).bytes / 1048576), maxMb: Math.round(Math.max(...heap.map((h) => h.bytes)) / 1048576) } : "not readable by this user",
  statuses: measured.reduce((acc, s) => ((acc[s.status || "error"] = (acc[s.status || "error"] || 0) + 1), acc), {}),
};
const breaches = [];
if (overall.p95 > workload.thresholds.p95Ms) breaches.push(`p95 ${overall.p95} ms > ${workload.thresholds.p95Ms} ms`);
if (overall.errorRate > workload.thresholds.errorRate) breaches.push(`error rate ${(overall.errorRate * 100).toFixed(2)} % > ${workload.thresholds.errorRate * 100} %`);
report.passed = breaches.length === 0;
report.breaches = breaches;

const out = args.out || path.join(process.cwd(), `nsure-load-${profileName}-${new Date(startedAt).toISOString().replace(/[:.]/g, "")}.json`);
fs.writeFileSync(out, JSON.stringify(report, null, 2));
console.log(`requests ${overall.count}, ${report.throughputPerSecond}/s, errors ${overall.errors} (${(overall.errorRate * 100).toFixed(2)} %), p50 ${overall.p50} ms, p95 ${overall.p95} ms, p99 ${overall.p99} ms, max ${overall.max} ms`);
for (const [k, v] of Object.entries(report.steps)) console.log(`  ${k.padEnd(42)} n=${String(v.count).padStart(5)} err=${v.errors} p95=${v.p95} ms`);
console.log(report.passed ? `PASSED (report ${out})` : `FAILED: ${breaches.join("; ")} (report ${out})`);
process.exit(report.passed ? 0 : 1);
