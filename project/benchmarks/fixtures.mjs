import { createHash, createPrivateKey, createPublicKey, sign, verify } from 'node:crypto';
import { execFileSync, spawn } from 'node:child_process';
import { once } from 'node:events';
import { createServer } from 'node:http';
import { chmodSync, readFileSync, renameSync, writeFileSync } from 'node:fs';
import { createInterface } from 'node:readline';
import { performance } from 'node:perf_hooks';

const hash = (data) => createHash('sha256').update(data).digest('hex');
// Fixed public test seed keeps the benchmark corpus reproducible.
const seed = Buffer.from('bcb95d5e3a3bd5449f7bbdf81eae22fe6557d8a34e8dc86d393288a7969a4cdd', 'hex');
const key = createPrivateKey({
  key: Buffer.concat([Buffer.from('302e020100300506032b657004220420', 'hex'), seed]),
  format: 'der',
  type: 'pkcs8'
});
const publicKey = createPublicKey(key).export({ format: 'der', type: 'spki' }).toString('base64');
const password = (file) => readFileSync(file, 'utf8').trim();
const pgEnv = {
  ...process.env,
  PGHOST: 'postgres',
  PGDATABASE: 'ledgerlog',
  PGUSER: 'ledgerlog_owner',
  PGPASSWORD: password('/run/db/spring.datasource.password')
};
export function sql(statement) {
  return execFileSync('psql', ['-XAtq', '-v', 'ON_ERROR_STOP=1', '-c', statement], {
    env: pgEnv,
    encoding: 'utf8',
    maxBuffer: 16 * 1024 * 1024
  }).trim();
}
export const save = (name, data) =>
  writeFileSync('/reports/' + name + '.json', JSON.stringify(data, null, 2) + '\n');
const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
const cookies = new Map();
let csrf = {};
async function api(path, method = 'GET', body, form = false) {
  const headers = {
    ...csrf,
    'X-Organization-Id': 'local',
    Cookie: [...cookies].map(([k, v]) => k + '=' + v).join('; ')
  };
  if (body) headers['Content-Type'] = form ? 'application/x-www-form-urlencoded' : 'application/json';
  const res = await fetch('http://frontend:8080/api/v1/' + path, {
    method,
    headers,
    body: body ? (form ? body : JSON.stringify(body)) : undefined,
    redirect: 'manual'
  });
  for (const line of res.headers.getSetCookie()) {
    const item = line.split(';')[0],
      at = item.indexOf('=');
    cookies.set(item.slice(0, at), item.slice(at + 1));
  }
  if (!res.ok) throw Error(method + ' ' + path + ' status ' + res.status);
  return res.status === 204 ? null : res.json();
}
async function login() {
  async function refresh() {
    const t = await api('auth/csrf');
    csrf = { [t.headerName]: t.token };
  }
  await refresh();
  await api(
    'auth/login',
    'POST',
    new URLSearchParams({
      username: 'admin',
      password: password('/run/bootstrap/bootstrap.password')
    }).toString(),
    true
  );
  await refresh();
}

function record(app, stream, n, previousHash) {
  const h = hash(app + '/' + stream + '/' + n);
  const id = [
    h.slice(0, 8),
    h.slice(8, 12),
    '4' + h.slice(13, 16),
    '8' + h.slice(17, 20),
    h.slice(20, 32)
  ].join('-');
  // ASCII keys are in RFC 8785 order at both object levels. Integers are safe and strings are ASCII.
  const body = {
    applicationId: app,
    event: n % 997 === 0 ? 'SETTLED' : 'PAYMENT',
    id,
    keyId: 'fixture',
    level: 'INFO',
    organizationId: 'local',
    payload: { group: n % 997, padding: 'x'.repeat(500) },
    previousHash,
    schemaVersion: 1,
    sequence: n,
    streamId: stream,
    timestamp: new Date(Date.UTC(2026, 0, 1) + n * 1000).toISOString()
  };
  const canonical = Buffer.from(JSON.stringify(body));
  const digest = hash(canonical);
  const signature = sign(null, canonical, key);
  return { body, canonical, digest, signature };
}
function wire(r) {
  return { ...r.body, hash: r.digest, signature: r.signature.toString('base64') };
}
function serve() {
  createServer((req, res) => {
    try {
      const q = new URL(req.url, 'http://fixtures').searchParams;
      const app = q.get('app'),
        stream = q.get('stream'),
        start = Number(q.get('start')),
        count = Number(q.get('count'));
      if (
        !/^load-[ab]$/.test(app) ||
        !/^(single|batch|burst)-\d+$/.test(stream) ||
        !Number.isSafeInteger(start) ||
        start < 1 ||
        !Number.isInteger(count) ||
        count < 1 ||
        count > 100
      )
        throw Error();
      let prev = q.get('previous');
      if (!(prev === 'GENESIS' || /^[0-9a-f]{64}$/.test(prev))) throw Error();
      const rows = [];
      for (let n = start; n < start + count; n++) {
        const r = record(app, stream, n, prev);
        rows.push(wire(r));
        prev = r.digest;
      }
      res.writeHead(200, { 'Content-Type': 'application/json' }).end(JSON.stringify(rows));
    } catch {
      res.writeHead(400).end();
    }
  }).listen(8081);
}
async function register(name, names, issue) {
  const app = await api('applications', 'POST', { applicationId: name });
  const base = 'applications/' + app.id;
  const streams = {};
  for (const streamId of names) {
    streams[streamId] = (await api(base + '/streams', 'POST', { streamId })).id;
    await api(base + '/keys', 'POST', { streamId, keyId: 'fixture', publicKey });
  }
  if (issue) {
    const { token } = await api(base + '/credentials', 'POST', { streamIds: names });
    writeFileSync('/state/' + name + '.token', token, { mode: 0o644 });
  }
  return { id: app.id, streams };
}
async function seedCorpus() {
  if (sql('select count(*) from log_records') !== '0')
    throw Error('Benchmark needs a fresh disposable project');
  sql('create extension if not exists pg_stat_statements');
  await login();
  const names = ['history', ...Array.from({ length: 100 }, (_, i) => 'shard-' + i)];
  const corpus = await register('corpus', names, false);
  writeFileSync('/state/history', corpus.streams.history);
  const manifests = [];
  const dataset = createHash('sha256');
  let total = 0,
    wireBytes = 0;
  for (const stream of names) {
    let prev = 'GENESIS';
    const streamId = corpus.streams[stream];
    const limit = stream === 'history' ? 100000 : 9000;
    for (let start = 1; start <= limit; start += 5000) {
      const end = Math.min(limit, start + 4999);
      const child = spawn('psql', ['-Xq', '-v', 'ON_ERROR_STOP=1'], {
        env: pgEnv,
        stdio: ['pipe', 'ignore', 'inherit']
      });
      const done = once(child, 'exit');
      child.stdin.on('error', () => {});
      child.stdin.write(
        "BEGIN;\nCOPY log_records(id,organization_id,application_pk,stream_pk,sequence_no,canonical_bytes,signature,record_hash,previous_hash,key_id,source_time,level,event,payload) FROM STDIN WITH (FORMAT CSV, DELIMITER E'\\t', QUOTE E'\\x01');\n"
      );
      for (let n = start; n <= end; n++) {
        const r = record('corpus', stream, n, prev);
        const row = [
          r.body.id,
          'local',
          corpus.id,
          streamId,
          n,
          '\\x' + r.canonical.toString('hex'),
          '\\x' + r.signature.toString('hex'),
          r.digest,
          prev,
          'fixture',
          r.body.timestamp,
          'INFO',
          r.body.event,
          JSON.stringify(r.body.payload)
        ];
        if (!child.stdin.write(row.join('\t') + '\n')) await once(child.stdin, 'drain');
        const line = JSON.stringify(wire(r));
        dataset.update(line + '\n');
        wireBytes += Buffer.byteLength(line);
        prev = r.digest;
        total++;
      }
      child.stdin.end(
        '\\.\nUPDATE stream_heads SET sequence_no=' +
          end +
          ",head_hash='" +
          prev +
          "' WHERE stream_pk='" +
          streamId +
          "';\nCOMMIT;\n"
      );
      if ((await done)[0] !== 0) throw Error('Corpus import failed');
      if ([10000, 100000, 1000000].includes(total)) {
        const count = Number(sql('select count(*) from log_records'));
        if (count !== total) throw Error('Dataset count mismatch');
        manifests.push({
          records: count,
          streams: Number(sql('select count(distinct stream_pk) from log_records')),
          sha256: dataset.copy().digest('hex'),
          meanWireBytes: wireBytes / total,
          relationBytes: Number(sql("select pg_total_relation_size('log_records')"))
        });
        save('datasets', manifests);
        console.log('Committed signed corpus ' + total);
      }
    }
  }
  sql('analyze log_records');
  // A corpus prefix can be reproduced as the first N records in the documented stream order.
  const loadStreams = ['single', 'batch', 'burst'].flatMap((kind) =>
    Array.from({ length: kind === 'burst' ? 100 : 2 }, (_, i) => kind + '-' + (i + 1))
  );
  for (const id of ['a', 'b']) await register('load-' + id, loadStreams, true);
}

async function recover(label) {
  await login();
  const streamId = password('/state/history');
  const { id } = await api('verification/jobs', 'POST', { streamId, kind: 'FULL' });
  const began = performance.now(),
    deadline = began + 900000;
  let interrupt, progress;
  while (performance.now() < deadline) {
    const job = await api('verification/jobs/' + id);
    if (!interrupt && job.attempts === 1 && Number(job.progressSeq) > 0 && job.state === 'RUNNING') {
      progress = job.progressSeq;
      const marker = '/run/test-control/bench-request';
      writeFileSync(marker, 'interrupt\n');
      chmodSync(marker, 0o666);
      renameSync(marker, '/run/test-control/interrupt');
      interrupt = performance.now();
    }
    if (job.result) {
      if (
        job.result.outcome !== 'VERIFIED' ||
        Number(job.result.checkedCount) !== 100000 ||
        !job.result.checkpointDigest ||
        job.attempts !== 2 ||
        !interrupt
      )
        throw Error('Recovery verification failed');
      save('recovery-' + label, {
        jobId: id,
        outcome: job.result.outcome,
        checkpointDigest: job.result.checkpointDigest,
        attempts: job.attempts,
        interruptedAtSequence: progress,
        secondsAfterInterrupt: (performance.now() - interrupt) / 1000,
        checked: Number(job.result.checkedCount),
        workerMs: Number(job.result.endMs) - Number(job.result.startMs)
      });
      return;
    }
    if (['FAILED', 'CANCELLED'].includes(job.state)) throw Error('Recovery job ' + job.state);
    await sleep(250);
  }
  throw Error('Recovery job timed out');
}
async function audit() {
  const manifests = JSON.parse(readFileSync('/reports/datasets.json', 'utf8'));
  const reference = new Map([
    [10000, '7696d13b4cd5a35465cff955848ec1bdc251754460783b3418b5f6d3bfd72099'],
    [100000, '335f66c0f694f171023e96490c9e0c04560f832fff2b441e6f5ecc9364b46c79'],
    [1000000, 'e0e1f504e7f0d111ef7d713d008547ccef270519c117a1726e55e2110055e367']
  ]);
  const generated = new Map(manifests.map((m) => [m.records, m.sha256]));
  if (manifests.length !== reference.size || [...reference].some(([count, digest]) => generated.get(count) !== digest))
    throw Error('Generated fixture does not match the version-one corpus digests');
  const publicKeyObject = createPublicKey(key),
    digest = createHash('sha256');
  const streams = Object.fromEntries(
    sql(
      "select s.stream_id,s.id from log_streams s join applications a on a.id=s.application_pk where a.application_id='corpus'"
    )
      .split('\n')
      .map((row) => row.split('|'))
  );
  const started = performance.now();
  let total = 0;
  for (const name of ['history', ...Array.from({ length: 100 }, (_, i) => 'shard-' + i)]) {
    const id = streams[name];
    const statement =
      "copy (select sequence_no,encode(canonical_bytes,'hex'),encode(signature,'hex'),record_hash from log_records where stream_pk='" +
      id +
      "' order by sequence_no) to stdout";
    const child = spawn('psql', ['-Xq', '-v', 'ON_ERROR_STOP=1', '-c', statement], {
      env: pgEnv,
      stdio: ['ignore', 'pipe', 'inherit']
    });
    const done = once(child, 'exit');
    let prev = 'GENESIS',
      sequence = 0;
    for await (const line of createInterface({ input: child.stdout, crlfDelay: Infinity })) {
      const [n, hex, sig, storedHash] = line.split('\t');
      const bytes = Buffer.from(hex, 'hex'),
        signature = Buffer.from(sig, 'hex'),
        body = JSON.parse(bytes);
      sequence++;
      if (
        Number(n) !== sequence ||
        body.sequence !== sequence ||
        body.previousHash !== prev ||
        body.streamId !== name ||
        hash(bytes) !== storedHash ||
        !verify(null, bytes, publicKeyObject, signature)
      )
        throw Error('Invalid stored evidence at ' + name + '/' + n);
      digest.update(JSON.stringify(wire({ body, digest: storedHash, signature })) + '\n');
      prev = storedHash;
      total++;
      const expected = manifests.find((m) => m.records === total);
      if (expected && expected.sha256 !== digest.copy().digest('hex'))
        throw Error('Corpus digest mismatch at ' + total);
    }
    if (
      (await done)[0] !== 0 ||
      sequence !== (name === 'history' ? 100000 : 9000) ||
      sql("select head_hash from stream_heads where stream_pk='" + id + "' and sequence_no=" + sequence) !==
        prev
    )
      throw Error('Stored head mismatch ' + name);
  }
  if (total !== 1000000 || Object.keys(streams).length !== 101) throw Error('Incomplete corpus');
  save('corpus-audit', {
    verifiedRecords: total,
    streams: Object.keys(streams).length,
    sha256: digest.digest('hex'),
    seconds: (performance.now() - started) / 1000
  });
}
const [mode, label] = process.argv.slice(2);
if (mode === 'serve') serve();
else if (mode === 'seed') await seedCorpus();
else if (mode === 'recover') await recover(label);
else if (mode === 'audit') await audit();
