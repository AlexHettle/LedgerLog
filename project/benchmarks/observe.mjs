import { createReadStream, readFileSync } from 'node:fs';
import { createInterface } from 'node:readline';
import { sql, save } from './fixtures.mjs';

const [action, label] = process.argv.slice(2);
const rows = (query) => JSON.parse(sql("select coalesce(json_agg(t),'[]') from (" + query + ') t'));
if (action === 'reset') sql('select pg_stat_statements_reset()');
if (action === 'storage') {
  const [usage] = rows(`select count(*) records, pg_database_size(current_database()) database_bytes,
      pg_table_size('log_records') table_bytes, pg_indexes_size('log_records') index_bytes
      from log_records`);
  save('storage', usage);
}
if (action === 'snapshot') {
  const statements = rows(`select left(regexp_replace(query, '\\s+', ' ', 'g'),180) as statement, calls, rows,
      round(total_exec_time::numeric,2) as total_ms, shared_blks_hit,shared_blks_read
      from pg_stat_statements where dbid=(select oid from pg_database where datname=current_database())
      and (query like 'insert into log_records%' or query ilike '%for share%' or query ilike '%for update%' or query ilike '%from log_records%')
      order by total_exec_time desc limit 40`);
  const occupancy =
    rows(`select s.stream_id, h.sequence_no from stream_heads h join log_streams s on s.id=h.stream_pk
      join applications a on a.id=s.application_pk where a.application_id='load-${label}' order by s.stream_id`);
  const sustained = JSON.parse(readFileSync('/reports/' + label + '-sustained.json', 'utf8')).metrics;
  const persisted =
    rows(`select split_part(s.stream_id,'-',1) as kind,count(*) as records,count(distinct s.id) as streams
      from log_records r join log_streams s on s.id=r.stream_pk join applications a on a.id=s.application_pk
      where a.application_id='load-${label}' group by 1`);
  if (persisted.length !== 3) throw Error('Missing ingestion scenario');
  for (const { kind, records, streams } of persisted) {
    const expected = kind === 'burst' ? 800 : sustained[kind + '_records'].count;
    const heads = occupancy
      .filter((s) => s.stream_id.startsWith(kind + '-'))
      .reduce((sum, s) => sum + Number(s.sequence_no), 0);
    if (
      Number(records) !== expected ||
      heads !== expected ||
      Number(streams) !== (kind === 'burst' ? 100 : 2)
    )
      throw Error('Receipt and storage totals differ for ' + kind);
  }
  save('sql-' + label, { statements, occupancy, persisted });
}
if (action === 'connections') {
  console.log(
    sql(`select json_build_object('connections',count(*),'active',count(*) filter(where state='active'),
      'lockWaiters',count(*) filter(where wait_event_type='Lock'),'idleTransaction',count(*) filter(where state like 'idle in transaction%'))
      from pg_stat_activity where application_name='ledgerlog-bench-api'`)
  );
}
if (action === 'plans') {
  // Project the same summary, lateral observation and predicates as the HTTP search.
  const source = readFileSync('/bench-source/LogExplorer.java', 'utf8');
  function block(name) {
    const match = source.match(new RegExp('String ' + name + '\\s*=\\s*"""([\\s\\S]*?)"""'));
    if (!match) throw Error('Missing explorer SQL ' + name);
    return match[1];
  }
  const base =
    'select ' +
    block('SUMMARY') +
    block('STATUS') +
    ' as integrity ' +
    block('SOURCE') +
    block('SCAN') +
    " where r.organization_id='local' and ";
  const applicationFilter = block('APPLICATION_FILTER').replace('?', "'local'").replace('?', "'corpus'");
  const filters = {
    browse: '',
    text: "and to_tsvector('simple',r.event || ' ' || r.payload::text) @@ plainto_tsquery('simple','SETTLED')",
    payload: 'and r.payload @> \'{"group":996}\'::jsonb'
  };
  const plans = {};
  const matches = {};
  const originalFilter = "a.application_id='corpus'";
  const page = (predicate, filter = '') =>
    base + predicate + ' ' + filter + ' order by r.source_time desc,r.id desc limit 26';
  const explain = (query) => JSON.parse(sql('explain (analyze,buffers,format json) ' + query));
  for (const [name, filter] of Object.entries(filters)) {
    const revised = page(applicationFilter, filter);
    plans[name] = explain(revised);
    const values = (query) => '(select jsonb_agg(to_jsonb(p) order by source_time desc,id desc) from (' + query + ') p)';
    const matched = sql('select ' + values(page(originalFilter, filter)) + ' = ' + values(revised));
    if (matched !== 't') throw Error('Original and revised pages differ for ' + name);
    matches[name] = true;
  }
  save('plans-' + label, plans);
  save('browse-comparison-' + label, {
    joinedName: explain(page(originalFilter)),
    indexedApplication: plans.browse,
    matchingOrderedPages: matches
  });
}
if (action === 'jfr') {
  const categories = {
    canonicalization: /CanonicalJsonSerializer|SignedDocuments|jackson\./,
    signature: /Ed25519|EdDSA|edec\./,
    jdbcBatch: /executeBatch|batchUpdate|executeLargeBatch/,
    pool: /HikariPool.getConnection|ConcurrentBag.borrow/,
    socket: /SocketDispatcher|NioSocketImpl|PGStream/,
    applicationLock: /lockForIngestion|StreamKeyLedger.lock/
  };
  const events = {},
    top = {};
  let type,
    stack = [];
  const lines = createInterface({
    input: createReadStream('/profile/load-' + label + '.txt'),
    crlfDelay: Infinity
  });
  for await (const line of lines) {
    const start = /^(jdk\.\w+) \{/.exec(line);
    if (start) {
      type = start[1];
      stack = [];
      continue;
    }
    if (!type) continue;
    if (line.startsWith('    ') && line.includes('(')) stack.push(line.trim());
    if (line !== '}') continue;
    const data = (events[type] ??= { count: 0, categories: {} });
    data.count++;
    const trace = stack.join('\n');
    for (const [name, pattern] of Object.entries(categories)) {
      if (pattern.test(trace)) data.categories[name] = (data.categories[name] || 0) + 1;
    }
    if (type === 'jdk.ExecutionSample' && stack.length) top[stack[0]] = (top[stack[0]] || 0) + 1;
    type = null;
  }
  if (!events['jdk.ExecutionSample']?.count) throw Error('No JVM execution samples');
  save('jfr-' + label, {
    events,
    topLeafFrames: Object.fromEntries(
      Object.entries(top)
        .sort((a, b) => b[1] - a[1])
        .slice(0, 15)
    )
  });
}
