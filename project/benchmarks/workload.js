import http from 'k6/http';
import { sleep, fail } from 'k6';
import { Counter, Trend } from 'k6/metrics';

const mode = __ENV.MODE,
  label = __ENV.LABEL;
const base = 'http://frontend:8080/api/v1/';
const app = 'load-' + label;
const token = open('/state/' + app + '.token').trim();
const bootstrap = open('/run/bootstrap/bootstrap.password').trim();
const history = open('/state/history').trim();
const samples = ['med', 'p(95)', 'p(99)', 'max', 'count'];
const byKind = {};
for (const name of ['single', 'batch', 'burst', 'browse', 'text', 'payload', 'verify']) {
  byKind[name] = {
    latency: new Trend(name + '_ms', true),
    accepted: new Counter(name + '_records'),
    errors: new Counter(name + '_http_errors')
  };
}
const fatal = new Counter('invalid_results'),
  workerTime = new Trend('worker_ms', true);
const streamCount = new Counter('completed_burst_streams');
const burstCompletion = new Trend('burst_completion_ms', true);
const scenario = {
  sustained: { executor: 'constant-vus', vus: 4, duration: __ENV.DURATION || '10m' },
  burst: { executor: 'per-vu-iterations', vus: 100, iterations: 1, maxDuration: '5m' },
  search: { executor: 'per-vu-iterations', vus: 4, iterations: 30, maxDuration: '10m' },
  verify: { executor: 'per-vu-iterations', vus: 1, iterations: 1, maxDuration: '15m' }
};
export const options = {
  scenarios: { [mode]: scenario[mode] },
  summaryTrendStats: samples,
  thresholds: {
    invalid_results: ['count==0'],
    ...(mode === 'burst' ? { completed_burst_streams: ['count==100'] } : {})
  }
};
let sequence = 0,
  previous = 'GENESIS';
function invalid(reason) {
  fatal.add(1);
  fail(reason);
}
function json(r, status) {
  if (r.status !== status) invalid('Expected HTTP ' + status + ', received ' + r.status);
  return r.json();
}
export function setup() {
  if (mode === 'burst') return { startAt: Date.now() + 6000 };
  if (!['search', 'verify'].includes(mode)) return {};
  const t = json(http.get(base + 'auth/csrf'), 200);
  const login = http.post(
    base + 'auth/login',
    { username: 'admin', password: bootstrap },
    { headers: { [t.headerName]: t.token } }
  );
  if (login.status !== 204) throw Error('Benchmark login failed ' + login.status);
  const c = json(http.get(base + 'auth/csrf'), 200);
  const cookie = http.cookieJar().cookiesForURL(base).JSESSIONID[0];
  return {
    headers: {
      Cookie: 'JSESSIONID=' + cookie,
      [c.headerName]: c.token,
      'X-Organization-Id': 'local',
      'Content-Type': 'application/json'
    }
  };
}
function ingest(session) {
  const kind = mode === 'burst' ? 'burst' : __VU <= 2 ? 'single' : 'batch';
  const stream = kind + '-' + (mode === 'burst' ? __VU : ((__VU - 1) % 2) + 1);
  const count = kind === 'single' ? 1 : kind === 'burst' ? 8 : 32;
  const url =
    'http://fixtures:8081/?app=' +
    app +
    '&stream=' +
    stream +
    '&start=' +
    (sequence + 1) +
    '&previous=' +
    previous +
    '&count=' +
    count;
  const records = json(http.get(url, { tags: { name: 'fixture-sign' } }), 200);
  const body = JSON.stringify(count === 1 ? records[0] : { records });
  const last = records[records.length - 1];
  const metrics = byKind[kind];
  if (kind === 'burst') sleep(Math.max(0, session.startAt - Date.now()) / 1000);
  const started = Date.now();
  for (let attempt = 0; attempt < 40; attempt++) {
    const r = http.post(base + (count === 1 ? 'logs' : 'logs/batch'), body, {
      headers: { Authorization: 'Bearer ' + token, 'Content-Type': 'application/json' },
      tags: { name: kind }
    });
    metrics.latency.add(r.timings.duration);
    if (r.status !== 201) {
      metrics.errors.add(1);
      if (r.status === 503 || r.status === 429) {
        sleep(0.15 + (__VU % 13) * 0.03);
        continue;
      }
      invalid(kind + ' ingestion HTTP ' + r.status);
    }
    const receipt = r.json();
    if (
      count === 1
        ? receipt.status !== 'ACCEPTED' || receipt.hash !== last.hash || receipt.recordId !== last.id
        : receipt.accepted !== count ||
          receipt.duplicates !== 0 ||
          receipt.headHash !== last.hash ||
          receipt.sequence !== last.sequence
    )
      invalid('Receipt did not match submitted chain');
    sequence = last.sequence;
    previous = last.hash;
    metrics.accepted.add(count);
    if (kind === 'burst') {
      streamCount.add(1);
      burstCompletion.add(Date.now() - started);
    }
    return;
  }
  invalid(kind + ' exhausted retries');
}
function search(session) {
  const cases = [
    ['browse', ''],
    ['text', '&q=SETTLED'],
    ['payload', '&payload=' + encodeURIComponent('{"group":996}')]
  ];
  const [kind, query] = cases[__ITER % cases.length];
  const r = http.get(base + 'logs?limit=25&application=corpus' + query, {
    headers: session.headers,
    tags: { name: kind }
  });
  byKind[kind].latency.add(r.timings.duration);
  if (r.status !== 200) {
    byKind[kind].errors.add(1);
    invalid('Search HTTP ' + r.status);
  }
  if (r.json('items').length !== 25) invalid('Missing search results');
}
function verify(session) {
  const started = Date.now();
  const id = json(
    http.post(base + 'verification/jobs', JSON.stringify({ streamId: history, kind: 'FULL' }), session),
    202
  ).id;
  while (Date.now() - started < 850000) {
    const job = json(
      http.get(base + 'verification/jobs/' + id, { headers: session.headers, tags: { name: 'job-status' } }),
      200
    );
    if (job.result) {
      const r = job.result;
      if (r.outcome !== 'VERIFIED' || r.checkedCount !== 100000 || !r.checkpointDigest)
        invalid('Full historical verification failed');
      byKind.verify.latency.add(Date.now() - started);
      byKind.verify.accepted.add(r.checkedCount);
      workerTime.add(r.endMs - r.startMs);
      return;
    }
    if (job.state === 'FAILED' || job.state === 'CANCELLED') invalid('Job ' + job.state);
    sleep(0.5);
  }
  invalid('Full verification timed out');
}
export default function (session) {
  fatal.add(0);
  if (mode === 'verify') verify(session);
  else if (mode === 'search') search(session);
  else ingest(session);
}
export function handleSummary(data) {
  const metrics = {};
  for (const [name, entry] of Object.entries(data.metrics)) {
    if (!name.startsWith('http_') && !name.startsWith('data_') && !name.startsWith('vus'))
      metrics[name] = entry.values;
  }
  const output =
    JSON.stringify({ label, mode, durationMs: data.state.testRunDurationMs, metrics }, null, 2) + '\n';
  return {
    ['/reports/' + (__ENV.RESULT_PREFIX || label) + '-' + mode + '.json']: output,
    stdout: label + ' ' + mode + ' finished; invalid results ' + metrics.invalid_results.count + '\n'
  };
}
