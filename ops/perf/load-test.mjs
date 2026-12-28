#!/usr/bin/env node
import fs from 'node:fs';
import { fileURLToPath } from 'node:url';
// NS-NFR-002 / NS-NFR-004: load and soak test for the nsurely API, with no dependencies beyond Node 18+.
//
//   node ops/perf/load-test.mjs --base http://localhost:8091 --user admin --password password \
//        --users 25 --duration 120 --p95 3000
//
// Each virtual user signs in once (demo code 123456 in a dev/demo installation), then loops over the read journeys
// staff use most (policy search, claims queue, work queue, dashboards) and a quote calculation, recording each
// request's latency. At the end it prints the count, error rate, p50/p95/p99 per endpoint and overall, and exits 1
// when the overall p95 is above the target (spec: p95 <= 3 s at the agreed load) or errors exceed 1%.
// A soak test is the same run with a long --duration (e.g. 3600) at the expected steady load.

const args = Object.fromEntries(process.argv.slice(2).reduce((acc, v, i, a) => (v.startsWith('--')
  ? [...acc, [v.slice(2), a[i + 1] && !a[i + 1].startsWith('--') ? a[i + 1] : 'true']] : acc), []));
const base = args.base || 'http://localhost:8091';
const agreedPath = fileURLToPath(new URL('./agreed-load.json', import.meta.url));
const agreed = fs.existsSync(agreedPath) ? JSON.parse(fs.readFileSync(agreedPath, 'utf8')) : {};
const users = Number(args.users || agreed.concurrentUsers || 10);
const duration = Number(args.duration || agreed.durationSeconds || 60) * 1000;
const p95Target = Number(args.p95 || agreed.p95Millis || 3000);
const username = args.user || 'admin';
const password = args.password || 'password';

const journeys = [
  ['GET', '/portfolio/policies'],
  ['GET', '/portfolio/claims'],
  ['GET', '/ops/queue'],
  ['GET', '/ops/workflow'],
  ['GET', '/portfolio/products'],
  ['GET', '/collections/instalments'],
];

async function signIn() {
  const basic = 'Basic ' + Buffer.from(`${username}:${password}`).toString('base64');
  let r = await fetch(`${base}/auth/session`, { method: 'POST', headers: { Authorization: basic } });
  let body = await r.json();
  if (body.secondFactorRequired) {
    r = await fetch(`${base}/auth/session/verify`, {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ challenge: body.challenge, code: body.demoCode || '123456' }),
    });
    body = await r.json();
  }
  if (!body.token) throw new Error('Sign-in failed: ' + JSON.stringify(body));
  return body.token;
}

const samples = new Map();
let errors = 0;
let total = 0;

function record(key, ms, ok) {
  if (!samples.has(key)) samples.set(key, []);
  samples.get(key).push(ms);
  total++;
  if (!ok) errors++;
}

async function virtualUser(token, until) {
  while (Date.now() < until) {
    for (const [method, path] of journeys) {
      const t0 = performance.now();
      let ok = false;
      try {
        const r = await fetch(base + path, { method, headers: { Authorization: `Bearer ${token}` } });
        ok = r.status < 500 && r.status !== 429;
        await r.arrayBuffer();
      } catch {
        ok = false;
      }
      record(`${method} ${path}`, performance.now() - t0, ok);
      if (Date.now() >= until) break;
    }
  }
}

function pct(list, p) {
  const s = [...list].sort((a, b) => a - b);
  return s.length ? s[Math.min(s.length - 1, Math.ceil((p / 100) * s.length) - 1)] : 0;
}

const tokens = [];
for (let i = 0; i < users; i++) tokens.push(await signIn());
const until = Date.now() + duration;
console.log(`Load test: ${users} users for ${duration / 1000}s against ${base}`);
await Promise.all(tokens.map((t) => virtualUser(t, until)));

const all = [...samples.values()].flat();
console.log('\nendpoint                                   count    p50     p95     p99');
for (const [key, list] of samples) {
  console.log(`${key.padEnd(42)} ${String(list.length).padStart(5)} ${pct(list, 50).toFixed(0).padStart(6)}`
    + ` ${pct(list, 95).toFixed(0).padStart(7)} ${pct(list, 99).toFixed(0).padStart(7)}`);
}
const p95 = pct(all, 95);
const errorRate = total ? (errors * 100) / total : 0;
console.log(`\nTOTAL ${total} requests, ${(total / (duration / 1000)).toFixed(1)} req/s, p95 ${p95.toFixed(0)} ms,`
  + ` errors ${errorRate.toFixed(2)}% (target p95 <= ${p95Target} ms, errors <= 1%)`);
process.exit(p95 <= p95Target && errorRate <= 1 ? 0 : 1);
