import { existsSync, readFileSync, writeFileSync } from 'node:fs';
const root = '/reports/';
const load = (name) => JSON.parse(readFileSync(root + name + '.json', 'utf8').replace(/^\uFEFF/, ''));
const samples = (file) => readFileSync(root + file, 'utf8').trim().split(/\r?\n/).filter(Boolean)
  .map((s) => JSON.parse(s.replace(/^\uFEFF/, '')));
const resumed = existsSync(root + 'resumed-recovery-resources.ndjson');
const inputs = samples('resources.ndjson').filter((s) =>
  s.phase === 'b-recovery' ? !resumed : s.containers.some((c) => c.Name.includes('-k6-run-'))
);
if (resumed) inputs.push(...samples('resumed-recovery-resources.ndjson'));
const machine = load('machine'),
  corpus = load('datasets'),
  audit = load('corpus-audit');
const f = (n) => Number(n).toFixed(1);
function mib(value) {
  const match = /^([\d.]+)([KMGT]?i?B)/i.exec(value);
  if (!match) throw Error('Unrecognized Docker memory unit ' + value);
  const powers = { B: 1, KiB: 1024, MiB: 1024 ** 2, GiB: 1024 ** 3, kB: 1000, MB: 1000 ** 2, GB: 1000 ** 3 };
  return (Number(match[1]) * powers[match[2]]) / 1024 ** 2;
}
const report = [
  '# Local benchmark measurements',
  '',
  machine.processor || machine.os,
  machine.docker,
  '',
  'Four sustained clients ran for ten minutes per pass. Two sent singles and two sent batches of 32. Rates use wall-clock duration including signing and receipt checks. HTTP latency includes failed attempts and excludes fixture generation.',
  '',
  '| Pass | Workload | Records or queries | Per second | P50 ms | P95 ms | P99 ms | HTTP errors |',
  '| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |'
];
const rows = [];
for (const label of ['a', 'b']) {
  for (const mode of ['sustained', 'burst', 'search', 'verify']) {
    const { durationMs, metrics } = load(label + '-' + mode);
    for (const kind of {
      sustained: ['single', 'batch'],
      burst: ['burst'],
      search: ['browse', 'text', 'payload'],
      verify: ['verify']
    }[mode]) {
      const t = metrics[kind + '_ms'];
      if (!t?.count) throw Error('Missing measured workload ' + label + ' ' + kind);
      const count = metrics[kind + '_records']?.count || t.count;
      const seconds = mode === 'verify' ? t.med / 1000 : durationMs / 1000;
      const row = {
        label,
        kind,
        count,
        rate: count / seconds,
        p50: t.med,
        p95: t['p(95)'],
        p99: t['p(99)'],
        errors: metrics[kind + '_http_errors']?.count || 0
      };
      rows.push(row);
      report.push(
        '| ' +
          [label, kind, count, f(row.rate), f(row.p50), f(row.p95), f(row.p99), row.errors].join(' | ') +
          ' |'
      );
    }
  }
}
report.push(
  '',
  'Search rates use the entire mixed search run. Burst rates include the six-second synchronization period. Each verifier percentile is one full 100k scan.',
  '',
  '## Sampled container resources',
  '',
  'CPU uses 100% per logical CPU. Memory uses Docker working-set readings.',
  '',
  '| Pass and scenario | Service | Samples | Mean CPU % | Peak CPU % | Peak MiB |',
  '| --- | --- | ---: | ---: | ---: | ---: |'
);
const aggregate = {};
for (const sample of inputs) {
  if (!/^[ab]-(sustained|burst|search|verify|recovery)$/.test(sample.phase)) continue;
  for (const c of sample.containers) {
    const name = c.Name.replace(machine.project + '-', '')
      .replace(/-run-.*/, '')
      .replace(/-1$/, '');
    const key = sample.phase + ' ' + name;
    const a = (aggregate[key] ??= { count: 0, sum: 0, max: 0, memory: 0 });
    const cpu = parseFloat(c.CPUPerc);
    a.count++;
    a.sum += cpu;
    a.max = Math.max(a.max, cpu);
    a.memory = Math.max(a.memory, mib(c.MemUsage.split(' / ')[0]));
  }
}
for (const key of Object.keys(aggregate).sort()) {
  const a = aggregate[key];
  report.push(
    '| ' + [...key.split(' '), a.count, f(a.sum / a.count), f(a.max), f(a.memory)].join(' | ') + ' |'
  );
}
report.push(
  '',
  '## Stored evidence',
  '',
  '| Signed records | Streams | Mean wire bytes | Table and indexes, bytes/record |',
  '| ---: | ---: | ---: | ---: |'
);
for (const c of corpus)
  report.push(
    '| ' + [c.records, c.streams, f(c.meanWireBytes), f(c.relationBytes / c.records)].join(' | ') + ' |'
  );
const recovery = load('recovery-b');
report.push(
  '',
  'Verified ' +
    audit.verifiedRecords +
    ' stored Ed25519 signatures and hash links across ' +
    audit.streams +
    ' streams. All three prefix digests matched.',
  '',
  'After interruption at sequence ' +
    recovery.interruptedAtSequence +
    ', attempt ' +
    recovery.attempts +
    ' verified ' +
    recovery.checked +
    ' records in ' +
    f(recovery.secondsAfterInterrupt) +
    ' seconds from interruption (' +
    f(recovery.checked / recovery.secondsAfterInterrupt) +
    ' records/s).',
  ''
);
report.push('## Profiling comparison', '', '| Measure | A | B |', '| --- | ---: | ---: |');
const profiles = ['a', 'b'].map((label) => {
  const { events } = load('jfr-' + label);
  const cpu = events['jdk.ExecutionSample'],
    parked = events['jdk.ThreadPark'];
  const inserts = load('sql-' + label).statements.filter((s) =>
    s.statement.trimStart().startsWith('insert into log_records')
  );
  const connections = inputs.filter((s) => s.phase === label + '-sustained' && s.pool).map((s) => s.pool);
  if (!inserts.length || !connections.length)
    throw Error('Missing batch or connection profile, pass ' + label);
  const calls = inserts.reduce((sum, s) => sum + Number(s.calls), 0),
    n = inserts.reduce((sum, s) => sum + Number(s.rows), 0);
  return {
    'Profiled API execution samples': cpu.count,
    'Execution samples with canonicalization or Jackson frames': cpu.categories.canonicalization || 0,
    'Execution samples with signature or EdDSA frames': cpu.categories.signature || 0,
    'Recorded parks with pool-acquisition frames': parked?.categories.pool || 0,
    'Peak sampled API pool connections': Math.max(...connections.map((s) => s.connections)),
    'Samples with a PostgreSQL lock waiter / pool samples':
      connections.filter((s) => s.lockWaiters > 0).length + ' / ' + connections.length,
    'Inserted rows per SQL execution': f(n / calls),
    'Worker time for 100k records (seconds)': f(load(label + '-verify').metrics.worker_ms.med / 1000),
    'Burst completion P95 including retries (ms)': f(
      load(label + '-burst').metrics.burst_completion_ms['p(95)']
    )
  };
});
for (const key of Object.keys(profiles[0]))
  report.push('| ' + [key, profiles[0][key], profiles[1][key]].join(' | ') + ' |');
report.push(
  '',
  'The SQL totals include the sustained and burst workloads. JVM samples and pool observations cover sustained ingestion.',
  ''
);
if (existsSync(root + 'original-measured-search.json') && existsSync(root + 'revised-measured-search.json')) {
  report.push('## Application search comparison', '',
    'Both API versions ran the same authenticated workload against the preserved database with the worker stopped. Each had a separate warm-up before the measured run.',
    '', '| Search | Original P50 / P95 / P99 (ms) | Revised P50 / P95 / P99 (ms) | Requests per version |',
    '| --- | ---: | ---: | ---: |');
  const original = load('original-measured-search').metrics;
  const revised = load('revised-measured-search').metrics;
  const quantiles = (m) => [m.med, m['p(95)'], m['p(99)']].map(f).join(' / ');
  for (const kind of ['browse', 'text', 'payload']) {
    const a = original[kind + '_ms'], b = revised[kind + '_ms'];
    if (a.count !== 40 || b.count !== 40 || original.invalid_results.count || revised.invalid_results.count)
      throw Error('Incomplete search comparison for ' + kind);
    report.push('| ' + [kind, quantiles(a), quantiles(b), a.count].join(' | ') + ' |');
  }
  report.push('', 'The original cold warm-up had ' + load('original-warmup-search').metrics.invalid_results.count +
    ' invalid responses. The revised warm-up had ' + load('revised-warmup-search').metrics.invalid_results.count +
    '. PostgreSQL retained its cache across the API rebuild.', '');
}
writeFileSync(root + 'measurements.md', report.join('\n'));
writeFileSync(root + 'metrics.json', JSON.stringify({ rows, aggregate }, null, 2) + '\n');
