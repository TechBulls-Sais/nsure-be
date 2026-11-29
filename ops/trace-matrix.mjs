#!/usr/bin/env node
// NS-QA-001 / NS-QA-002: generates the requirements trace matrix (docs/TRACE_MATRIX.md and docs/trace-matrix.json).
//
// Each NS-* requirement and AT-* acceptance example in docs/requirements-baseline.json, plus any other ID the code
// cites, is listed with the backend code, the backend tests and the frontend files that name it, and then:
//   Result    — the outcome of the test classes that cite the ID, read from the JUnit reports of the test run
//               (target/surefire-reports/TEST-*.xml): PASS (tests, classes), FAIL (failing test), NOT RUN (cited by a
//               test class with no report in this run) or NO TEST;
//   Defects   — open defects against the ID from docs/defects.json;
//   Sign-off  — the approvals recorded for the ID in docs/signoffs.json (product owner, actuarial, finance,
//               compliance …), the definition of done's acceptance record (NS-QA-001);
//   RFP       — the RFP (FR-*) requirement(s) the ID answers, from docs/rfp-map.json.
// CI runs it after the tests (ci-cd.yml) and keeps the matrix as a build artifact.
//
//   node ops/trace-matrix.mjs [path/to/Nsure-fe] [--results target/surefire-reports] [--check]
//
// --check exits 1 when a cited test failed or a requirement marked DONE in the baseline has a failing result.
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const argv = process.argv.slice(2);
const flag = (name) => {
  const i = argv.indexOf('--' + name);
  return i >= 0 ? argv[i + 1] : undefined;
};
const positional = [];
for (let i = 0; i < argv.length; i++) {
  if (argv[i] === '--results') i++;
  else if (!argv[i].startsWith('--')) positional.push(argv[i]);
}
const fe = path.resolve(root, positional[0] || '../Nsure-fe');
const resultsDir = path.resolve(root, flag('results') || 'target/surefire-reports');
const ID = /\b(NS-[A-Z]+[0-9]*[A-Z]?-[0-9]{3}|AT-[A-Z]+[0-9]*[A-Z]?-[0-9]{2}|FR-[A-Z0-9]+(?:-[0-9]+)?)\b/g;

function walk(dir, exts, out = []) {
  if (!fs.existsSync(dir)) return out;
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    if (entry.name === 'node_modules' || entry.name.startsWith('.')) continue;
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) walk(full, exts, out);
    else if (exts.some((e) => entry.name.endsWith(e))) out.push(full);
  }
  return out;
}

function cite(files, base, into, kind) {
  for (const file of files) {
    const text = fs.readFileSync(file, 'utf8');
    const rel = path.relative(base, file).split(path.sep).join('/');
    const seen = new Set(text.match(ID) || []);
    for (const id of seen) {
      if (!into.has(id)) into.set(id, { main: new Set(), test: new Set(), fe: new Set() });
      into.get(id)[kind].add(rel);
    }
  }
}

const readJson = (file, fallback) => {
  const p = path.join(root, file);
  return fs.existsSync(p) ? JSON.parse(fs.readFileSync(p, 'utf8')) : fallback;
};

const citations = new Map();
cite(walk(path.join(root, 'src/main'), ['.java', '.yaml', '.yml']), root, citations, 'main');
cite(walk(path.join(root, 'src/test'), ['.java']), root, citations, 'test');
cite(walk(path.join(fe, 'src'), ['.js', '.jsx']), fe, citations, 'fe');

// ── test results (JUnit XML from surefire) ──────────────────────────────────────────────────────────
const classResults = new Map(); // fully qualified class -> {tests, failed: [names], skipped}
for (const file of walk(resultsDir, ['.xml']).filter((f) => path.basename(f).startsWith('TEST-'))) {
  const xml = fs.readFileSync(file, 'utf8');
  for (const m of xml.matchAll(/<testcase\b([^>]*?)(\/>|>([\s\S]*?)<\/testcase>)/g)) {
    const attrs = m[1];
    const cls = (attrs.match(/classname="([^"]+)"/) || [])[1];
    const name = (attrs.match(/\bname="([^"]+)"/) || [])[1];
    if (!cls) continue;
    const r = classResults.get(cls) || { tests: 0, failed: [], skipped: 0 };
    r.tests++;
    const body = m[3] || '';
    if (/<(failure|error)\b/.test(body)) r.failed.push(`${cls.split('.').pop()}#${name}`);
    else if (/<skipped\b/.test(body)) r.skipped++;
    classResults.set(cls, r);
  }
}
const ran = classResults.size > 0;
const classOf = (testFile) => testFile.replace(/^src\/test\/java\//, '').replace(/\.java$/, '').split('/').join('.');

function result(tests) {
  if (!tests.size) return { verdict: 'NO TEST', text: 'no test' };
  if (!ran) return { verdict: 'NOT RUN', text: 'not run' };
  let count = 0;
  let classes = 0;
  const failed = [];
  const missing = [];
  for (const t of tests) {
    const r = classResults.get(classOf(t));
    if (!r) {
      missing.push(t);
      continue;
    }
    classes++;
    count += r.tests - r.skipped;
    failed.push(...r.failed);
  }
  if (failed.length) return { verdict: 'FAIL', text: `**FAIL** ${failed.slice(0, 3).join(', ')}${failed.length > 3 ? ` +${failed.length - 3}` : ''}` };
  if (!classes) return { verdict: 'NOT RUN', text: 'not run' };
  return { verdict: 'PASS', text: `PASS (${count} tests, ${classes} classes${missing.length ? `; ${missing.length} not run` : ''})` };
}

// ── defects, sign-offs, RFP map ─────────────────────────────────────────────────────────────────────
const defects = readJson('docs/defects.json', { defects: [] }).defects || [];
const signoffs = readJson('docs/signoffs.json', { signoffs: [] }).signoffs || [];
const rfp = readJson('docs/rfp-map.json', { map: {} });
const rfpFor = new Map();
for (const [fr, ids] of Object.entries(rfp.map || {})) for (const id of ids) rfpFor.set(id, [...(rfpFor.get(id) || []), fr]);

const baseline = JSON.parse(fs.readFileSync(path.join(root, 'docs/requirements-baseline.json'), 'utf8'));
const rows = new Map(baseline.requirements.map((r) => [r.id, r]));
for (const id of citations.keys()) if (!rows.has(id) && !id.startsWith('FR-')) rows.set(id, { id, requirement: '', auditStatus: '' });

const order = (a, b) => a.localeCompare(b, 'en', { numeric: true });
const list = (set, max = 4) => {
  const items = [...set].sort(order);
  if (items.length === 0) return '—';
  const shown = items.slice(0, max).map((f) => '`' + f.replace(/^src\/(main|test)\/java\/com\/nsure\//, '') + '`');
  return shown.join(', ') + (items.length > max ? ` +${items.length - max}` : '');
};

const counts = { traced: 0, tested: 0, PASS: 0, FAIL: 0, 'NOT RUN': 0, 'NO TEST': 0, defects: 0, signed: 0 };
const body = [];
const records = [];
const problems = [];
for (const r of [...rows.values()].sort((a, b) => order(a.id, b.id))) {
  const c = citations.get(r.id) || { main: new Set(), test: new Set(), fe: new Set() };
  if (c.main.size) counts.traced++;
  if (c.test.size) counts.tested++;
  const res = result(c.test);
  counts[res.verdict]++;
  const open = defects.filter((d) => d.requirement === r.id && d.status !== 'CLOSED');
  if (open.length) counts.defects++;
  const signs = signoffs.filter((s) => s.requirement === r.id);
  if (signs.length) counts.signed++;
  if (res.verdict === 'FAIL') problems.push(`${r.id}: ${res.text}`);
  const defectText = open.length ? open.map((d) => `${d.id} ${d.severity || ''}`.trim()).join(', ') : '—';
  const signText = signs.length ? signs.map((s) => `${s.role}: ${s.approver} ${s.date}`).join('; ') : 'pending';
  body.push(`| ${r.id} | ${(r.requirement || '').replace(/\|/g, '/')} | ${r.auditStatus || '—'} | ${(rfpFor.get(r.id) || []).join(', ') || '—'} | ${list(c.main)} | ${list(c.test)} | ${list(c.fe, 3)} | ${res.text} | ${defectText} | ${signText} |`);
  records.push({ id: r.id, requirement: r.requirement, auditStatus: r.auditStatus, rfp: rfpFor.get(r.id) || [], code: [...c.main], tests: [...c.test], frontend: [...c.fe], result: res.verdict, resultDetail: res.text, openDefects: open, signoffs: signs });
}

const total = rows.size;
const runNote = ran
  ? `Results from ${classResults.size} test classes in \`${path.relative(root, resultsDir) || resultsDir}\`${process.env.GITHUB_RUN_ID ? ` (CI run ${process.env.GITHUB_SERVER_URL}/${process.env.GITHUB_REPOSITORY}/actions/runs/${process.env.GITHUB_RUN_ID})` : ''}.`
  : 'No test reports found: run the tests first (`mvn verify`) for the Result column.';
const md = `# Nsure Life — Requirements Trace Matrix (NS-QA-001 / NS-QA-002)

Generated by \`node ops/trace-matrix.mjs\` (CI runs it after the tests and keeps it as an artifact); do not edit by
hand. Requirement list and audit status from \`docs/requirements-baseline.json\` (${baseline.source}). Code, test and
frontend columns list the files that cite the ID. ${runNote}

- **Result** is the outcome of the test classes that cite the ID in this run (a class-level result: a passing class
  is evidence for the ID only as far as its tests exercise it).
- **Defects** are the open entries for the ID in \`docs/defects.json\`; **Sign-off** the approvals in
  \`docs/signoffs.json\` (role, approver, date) — the acceptance record of the definition of done. "pending" means no
  approval is recorded yet.
- **RFP** maps the ID to the RFP's FR-* requirements via \`docs/rfp-map.json\`. ${Object.keys(rfp.map || {}).length ? '' : '**The RFP text was not available when this matrix was built, so no FR-* IDs are mapped yet** (' + (rfp.note || 'add them to docs/rfp-map.json') + ').'}

| Measure | Count |
|---|---|
| Requirement and acceptance IDs | ${total} |
| Cited by backend code | ${counts.traced} |
| Cited by a backend test | ${counts.tested} |
| Result PASS | ${counts.PASS} |
| Result FAIL | ${counts.FAIL} |
| Cited by tests not run in this run | ${counts['NOT RUN']} |
| No test | ${counts['NO TEST']} |
| With open defects | ${counts.defects} |
| With at least one sign-off | ${counts.signed} |

| ID | Requirement | Audit 28 Nov | RFP | Backend code | Backend tests | Frontend | Result | Defects | Sign-off |
|---|---|---|---|---|---|---|---|---|---|
${body.join('\n')}
`;
fs.mkdirSync(path.join(root, 'docs'), { recursive: true });
fs.writeFileSync(path.join(root, 'docs/TRACE_MATRIX.md'), md);
fs.writeFileSync(path.join(root, 'docs/trace-matrix.json'), JSON.stringify({ generatedAt: new Date().toISOString(), testClasses: classResults.size, counts, requirements: records }, null, 1));
console.log(`TRACE_MATRIX.md: ${total} IDs, ${counts.traced} cited in code, ${counts.tested} cited in tests; results PASS ${counts.PASS}, FAIL ${counts.FAIL}, not run ${counts['NOT RUN']}, no test ${counts['NO TEST']}; ${counts.signed} signed off`);
if (argv.includes('--check') && problems.length) {
  console.error('Failing requirements:\n  ' + problems.join('\n  '));
  process.exit(1);
}
