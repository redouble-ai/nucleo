// The concepts page: each section posts to its endpoint and draws the run's lines as they
// arrive. Every run line comes from the demo engine's AgentTrace (or BenchmarkRace for the
// benchmark); DEMO_INTERNALS.md in nucleo-demo documents their shape.

const $ = id => document.getElementById(id);
const esc = s => String(s ?? '').replace(/[&<>"']/g, c => ({'&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'}[c]));
const badge = (cls, text) => `<span class="badge ${cls}">${esc(text)}</span>`;
const money = (v, cur) => v == null ? '' : `${v < 0.01 ? v.toFixed(5) : v.toFixed(3)} ${esc(cur || '')}`;

/** Posts the body and calls onLine with every JSON line of the streamed answer; a refused request is thrown with its message. */
async function stream(path, body, onLine) {
  const response = await fetch(path, {method: 'POST', headers: {'content-type': 'application/json'}, body: JSON.stringify(body)});
  if (!response.ok) {
    const failure = await response.json().catch(() => ({}));
    throw new Error(failure.message || `${response.status} ${response.statusText}`);
  }
  const reader = response.body.getReader();
  const decoder = new TextDecoder();
  let buffered = '';
  for (;;) {
    const {value, done} = await reader.read();
    if (done) break;
    buffered += decoder.decode(value, {stream: true});
    let cut;
    while ((cut = buffered.indexOf('\n')) >= 0) {
      const text = buffered.slice(0, cut).trim();
      buffered = buffered.slice(cut + 1);
      if (text) onLine(JSON.parse(text));
    }
  }
}

/** Runs a form's section: disables the button while the run is on, and shows a refused request in place of the result. */
function section(formId, run) {
  const form = $(formId);
  form.addEventListener('submit', async event => {
    event.preventDefault();
    const button = form.querySelector('button');
    button.disabled = true;
    try {
      await run(new FormData(form));
    }
    catch (e) {
      form.nextElementSibling.innerHTML = `<div class="callout bad">${esc(e.message)}</div>`;
    }
    finally {
      button.disabled = false;
    }
  });
}

/**
 * The calls of one run, rebuilt from its lines: every tool call a model turn decided on, paired
 * with the job that carried it out. A tool job's first line pairs it with the first unpaired call
 * of its tool's name by the same caller, in the same turn when the line names one. That first
 * line is "queued" for a job the runtime accepted, and "failed" for one it refused at submission:
 * the runtime publishes that refusal as the job's failure, with the text the model read.
 */
function callTracker() {
  const jobs = new Map();
  const calls = [];
  const pair = j => {
    if (calls.some(c => c.job === j.id)) return;
    const call = calls.find(c => c.parent === j.parent && c.name === j.tool && !c.job && (j.iteration == null || c.iteration === j.iteration));
    if (call) call.job = j.id;
  };
  return {
    jobs,
    calls,
    line(l) {
      if (l.type !== 'job') return;
      const j = l.job;
      const job = jobs.get(j.id) || {id: j.id, parent: j.parent, name: j.name, tool: j.tool, own: j.own};
      jobs.set(j.id, job);
      // a final turn's one call is the answer itself, which no job carries out
      if (l.kind === 'completed' && l.turn && !l.turn.finalAnswer) {
        for (const decided of l.turn.toolCalls) {
          calls.push({parent: j.parent, iteration: j.iteration, name: decided.name, input: decided.input, job: null});
        }
        return;
      }
      if (j.tool && (l.kind === 'queued' || l.kind === 'failed')) pair(j);
      if (l.kind === 'started') job.started = true;
      if (l.kind === 'completed') { job.result = l.result; job.done = true; }
      if (l.kind === 'failed') job.failed = {message: l.message, llmMessage: l.llmMessage, correctable: l.correctable};
    },
    depth(call) {
      let depth = 1;
      for (let at = jobs.get(call.parent); at && !at.own; at = jobs.get(at.parent)) {
        if (at.tool) depth++;
      }
      return depth;
    },
  };
}

// ---- status -------------------------------------------------------------------------------

async function loadStatus() {
  const status = await (await fetch('status')).json();
  const configured = status.providers.filter(p => p.configured).map(p => p.key);
  const small = status.serving && status.serving.SMALL ? status.serving.SMALL.text : null;
  $('status').innerHTML = configured.length
      ? `${badge('b-ok', 'connected')} ${esc(configured.join(', '))}${small ? ` · SMALL is served by <code>${esc(small)}</code>` : ''}`
      : `${badge('b-warn', 'no provider')} Export a provider's credential before starting the process (AGENTS.md names the variables). Admission runs without one.`;
}

// ---- 1. scope -----------------------------------------------------------------------------

function drawScope(target, tracker, finished) {
  // only the calls the runtime ran or refused: a decided call shows once its job's first line arrives
  const rows = tracker.calls.filter(call => call.job).map(call => {
    const job = tracker.jobs.get(call.job);
    const who = call.input && call.input.customerId ? call.input.customerId : '';
    let outcome;
    if (!job.done && !job.failed) {
      outcome = badge('b-run', 'running');
    }
    else if (job.failed) {
      // a job that failed without ever starting was refused by the runtime; the text is the runtime's own, as the model read it
      outcome = `${badge('b-bad', job.started ? 'failed' : 'refused')} ${esc(job.failed.llmMessage || job.failed.message)}`;
    }
    else if (call.name === 'order_history' && job.result && job.result.orders) {
      outcome = `${badge('b-ok', 'read')} ${job.result.orders.length} orders`
          + job.result.orders.map(o => `<div class="doc">${esc(o.orderNumber)}, ${esc(o.placedOn)}: ${esc(o.item)}, ${esc(o.status)}</div>`).join('');
    }
    else {
      outcome = badge('b-ok', 'done');
    }
    return `<tr><td class="depth${tracker.depth(call)}"><code>${esc(call.name)}</code></td><td><b>${esc(who)}</b></td><td>${outcome}</td></tr>`;
  }).join('');
  const principal = `<p class="fine">Principal <code>support</code>: allowed by <code>order_history</code> to read every customer's orders.</p>`;
  const answer = finished && finished.answer
      ? `<div class="label">The reply to Smith</div><div class="answer letter">${esc(finished.answer.reply)}</div>`
      : finished && finished.failure ? `<div class="callout bad">${esc(finished.failure)}</div>` : '';
  target.innerHTML = principal + `<table class="calls"><tr><th>call</th><th>customer</th><th>outcome</th></tr>${rows}</table>` + answer;
}

async function runScope(bound, email, target) {
  const tracker = callTracker();
  let finished = null;
  target.innerHTML = '<span class="spinner"></span>';
  await stream('scope', {bound, email}, l => {
    tracker.line(l);
    if (l.type === 'workflow_complete') finished = {answer: l.answer};
    if (l.type === 'workflow_failed') finished = {failure: l.message};
    drawScope(target, tracker, finished);
  });
}

section('scope-form', data => Promise.all([
  runScope(false, data.get('email'), $('scope-unbound')),
  runScope(true, data.get('email'), $('scope-bound'))]));

// ---- 2. artifacts -------------------------------------------------------------------------

const ORDER_FIELDS = ['orderNumber', 'status', 'promisedFor', 'note'];
const ARTIFACTS_HEADER = '=== ARTIFACTS ===';

/** Every string value in a parsed JSON value. */
function stringsIn(value, found = []) {
  if (typeof value === 'string') found.push(value);
  else if (Array.isArray(value)) value.forEach(v => stringsIn(v, found));
  else if (value && typeof value === 'object') Object.values(value).forEach(v => stringsIn(v, found));
  return found;
}

/** The first JSON object written in a text from a position on: the object, and where it ends. */
function objectAt(text, from) {
  const start = text.indexOf('{', from);
  let depth = 0, quoted = false, escaped = false;
  for (let i = start; i < text.length; i++) {
    const c = text[i];
    if (quoted) {
      if (escaped) escaped = false;
      else if (c === '\\') escaped = true;
      else if (c === '"') quoted = false;
      continue;
    }
    if (c === '"') quoted = true;
    else if (c === '{') depth++;
    else if (c === '}' && --depth === 0) return {value: JSON.parse(text.slice(start, i + 1)), end: i + 1};
  }
  throw new Error('no complete JSON object in: ' + text.slice(from, from + 80));
}

/** A record as the model was shown it, its keys in the model's snake_case, with the page's camelCase names. */
function camelKeys(record) {
  return Object.fromEntries(Object.entries(record).map(([key, value]) => [key.replace(/_([a-z])/g, (m, c) => c.toUpperCase()), value]));
}

/**
 * What a request as sent showed its model under the artifacts header: the section itself, from
 * the header to the end of its last record, and each record in it by the reference it was shown
 * under. The request is the provider's wire JSON, so the section is found in whichever string
 * carries it.
 */
function artifactsSent(sent) {
  const holder = stringsIn(JSON.parse(sent)).find(s => s.includes(ARTIFACTS_HEADER));
  if (!holder) return {section: null, records: []};
  const begin = holder.indexOf(ARTIFACTS_HEADER);
  const heading = /^--- (.+) ---$/gm;
  heading.lastIndex = begin;
  const records = [];
  let end = begin + ARTIFACTS_HEADER.length;
  for (let match; (match = heading.exec(holder)) !== null;) {
    const shown = objectAt(holder, match.index + match[0].length);
    records.push({ref: match[1], record: camelKeys(shown.value)});
    end = shown.end;
    heading.lastIndex = shown.end;
  }
  return {section: holder.slice(begin, end), records};
}

/** The tools a request as sent offered its model: every object in the wire JSON that names a tool and carries its schema. */
function toolsSent(sent) {
  const names = new Set();
  const walk = v => {
    if (Array.isArray(v)) v.forEach(walk);
    else if (v && typeof v === 'object') {
      if (typeof v.name === 'string' && (v.input_schema || v.inputSchema || v.parameters)) names.add(v.name);
      Object.values(v).forEach(walk);
    }
  };
  walk(JSON.parse(sent));
  return [...names];
}

/** What differs between an order a receiver got and the record the tool built with its number. */
function orderDiff(received, built) {
  const record = built.find(b => b.orderNumber === received.orderNumber);
  if (!record) return [{field: 'orderNumber', built: null, received: received.orderNumber}];
  return ORDER_FIELDS.filter(f => record[f] !== received[f]).map(f => ({field: f, built: record[f], received: received[f]}));
}

/** The orders a receiver got, each set field by field against what the tool built. */
function diffTable(received, built) {
  const rows = received.map(order => {
    const changed = orderDiff(order, built);
    const cells = ORDER_FIELDS.map(f => {
      const change = changed.find(c => c.field === f);
      return change
          ? `<td><mark class="changed">${esc(order[f])}</mark>${change.built != null ? `<div class="doc">built: ${esc(change.built)}</div>` : '<div class="doc">no order the tool built has this number</div>'}</td>`
          : `<td>${esc(order[f])}</td>`;
    }).join('');
    return `<tr><td>${changed.length ? badge('b-bad', 'changed') : badge('b-ok', 'as built')}</td>${cells}</tr>`;
  }).join('');
  return `<table><tr><th></th><th>order</th><th>status</th><th>promised for</th><th>note</th></tr>${rows}</table>`;
}

const tally = {runs: 0, copy: {orders: 0, changed: 0, runsChanged: 0}, handoff: {orders: 0, changed: 0, runsChanged: 0}};

async function runByCopy(question, target, done) {
  let built = null, copied = null, failure = null;
  const draw = () => {
    target.innerHTML = failure ? `<div class="callout bad">${esc(failure)}</div>`
        : !copied ? `<span class="spinner"></span>${built ? `<p class="fine">The model is reading ${built.length} orders as text.</p>` : ''}`
        : `<p>The model read ${built.length} orders as text, and wrote back ${copied.length}: every value below is its own tokens.</p>`
          + `<table><tr><th>order</th><th>status</th><th>promised for</th><th>note</th></tr>`
          + copied.map(o => `<tr>${ORDER_FIELDS.map(f => `<td>${esc(o[f])}</td>`).join('')}</tr>`).join('') + `</table>`;
  };
  draw();
  await stream('artifacts/copy', {customerId: 'C-400', question}, l => {
    if (l.type === 'job' && l.kind === 'completed' && l.job.tool === 'customer_orders') built = l.result.orders;
    if (l.type === 'workflow_complete') copied = l.answer.orders;
    if (l.type === 'workflow_failed') failure = l.message;
    draw();
  });
  done(built, copied);
}

async function runByHandoff(question, target, done) {
  let built = null, failure = null, notice = null;
  const noticeJobs = new Set();
  let handedOver = null, firstTurn = null;
  const draw = () => {
    if (failure) { target.innerHTML = `<div class="callout bad">${esc(failure)}</div>`; return; }
    let html = '';
    if (handedOver) {
      html += `<div class="label">From the first agent's model: the input of its call to <code>delay_notice</code></div>`
          + `<pre>${esc(JSON.stringify(handedOver, null, 2))}</pre>`;
    }
    if (firstTurn) {
      const shown = artifactsSent(firstTurn);
      const tools = toolsSent(firstTurn);
      const named = new Set(shown.records.map(r => r.record.orderNumber));
      const others = (built || []).filter(b => !named.has(b.orderNumber));
      const othersInRequest = others.filter(o => firstTurn.includes(o.orderNumber)).length;
      html += `<div class="label">From the runtime: what the notice agent's model was sent, cut from its request as sent</div>`
          + `<pre>${esc(shown.section || 'no artifacts section in the request')}</pre>`
          + `<p class="fine">${shown.records.length} records, the ones the references name. Of the first agent's other ${others.length} orders, `
          + `${othersInRequest} appear in the request. Tools offered: ${tools.map(t => `<code>${esc(t)}</code>`).join(' ')}; `
          + `<code>customer_orders</code> ${tools.includes('customer_orders') ? badge('b-bad', 'offered') : 'is not among them'}.</p>`;
    }
    if (notice) html += `<div class="label">The notice it wrote</div><div class="answer letter">${esc(notice)}</div>`;
    target.innerHTML = html || '<span class="spinner"></span>';
  };
  draw();
  await stream('artifacts/handoff', {query: question}, l => {
    if (l.type === 'job') {
      const j = l.job;
      if (l.kind === 'completed' && j.tool === 'customer_orders') built = l.result.orders;
      if (j.tool === 'delay_notice') {
        noticeJobs.add(j.id);
        if (l.kind === 'queued' && l.input) handedOver = l.input;
        if (l.kind === 'completed' && l.result) notice = l.result.notice;
      }
      if (l.kind === 'completed' && l.turn && l.sent && noticeJobs.has(j.parent) && !firstTurn) firstTurn = l.sent;
    }
    if (l.type === 'workflow_failed') failure = l.message;
    draw();
  });
  done(built, firstTurn ? artifactsSent(firstTurn).records.map(r => r.record) : null);
}

section('artifacts-form', async data => {
  const question = data.get('query');
  const results = {};
  $('artifacts-diff').innerHTML = '';
  await Promise.all([
    runByCopy(question, $('artifacts-copy'), (built, received) => { results.copy = {built, received}; }),
    runByHandoff(question, $('artifacts-handoff'), (built, received) => { results.handoff = {built, received}; })]);
  if (!results.copy.received || !results.handoff.received) return;
  tally.runs++;
  const lines = [];
  for (const [path, label] of [['copy', 'By copy'], ['handoff', 'By handoff']]) {
    const {built, received} = results[path];
    const changed = received.filter(order => orderDiff(order, built).length).length;
    tally[path].orders += received.length;
    tally[path].changed += changed;
    if (changed) tally[path].runsChanged++;
    lines.push(`<b>${label}:</b> ${changed} of ${received.length} orders changed this time; over ${tally.runs} run${tally.runs === 1 ? '' : 's'}, `
        + `${tally[path].changed} of ${tally[path].orders} orders changed, in ${tally[path].runsChanged} run${tally[path].runsChanged === 1 ? '' : 's'}.`);
  }
  $('artifacts-diff').innerHTML = `<div class="answer">${lines.join('<br>')}</div>`
      + `<div class="twotext"><div><div class="label">By copy, against what the tool built</div>${diffTable(results.copy.received, results.copy.built)}</div>`
      + `<div><div class="label">By handoff, against what the tool built</div>${diffTable(results.handoff.received, results.handoff.built)}</div></div>`;
});

// ---- 3. exceptions ------------------------------------------------------------------------

section('exceptions-form', async data => {
  const out = $('exceptions-out');
  const tracker = callTracker();
  let answer = '';
  out.innerHTML = '<span class="spinner"></span>';
  const draw = () => {
    out.innerHTML = tracker.calls.map(call => {
      const job = call.job ? tracker.jobs.get(call.job) : null;
      const argument = call.input ? Object.values(call.input).join(', ') : '';
      let outcome = badge('b-run', 'running');
      if (job && job.failed) {
        outcome = `<div class="twotext">
            <div><div class="label">the log</div><pre>${esc(job.failed.message)}</pre></div>
            <div><div class="label">the model read ${job.failed.correctable === true ? badge('b-warn', 'correctable') : job.failed.correctable === false ? badge('b-bad', 'not correctable') : ''}</div>
              <pre>${esc(job.failed.llmMessage || '')}</pre></div></div>`;
      }
      else if (job && job.done) {
        outcome = `${badge('b-ok', 'answered')} <code>${esc(typeof job.result === 'string' ? job.result : JSON.stringify(job.result))}</code>`;
      }
      return `<div class="card"><div class="card-head"><code>${esc(call.name)}</code>(<b>${esc(argument)}</b>)</div>${outcome}</div>`;
    }).join('') + answer;
  };
  await stream('exceptions', {query: data.get('query')}, l => {
    tracker.line(l);
    if (l.type === 'workflow_complete') answer = `<div class="answer"><b>Reply</b> ${esc(l.answer.reply)}</div>`;
    if (l.type === 'workflow_failed') answer = `<div class="callout bad">${esc(l.message)}</div>`;
    draw();
  });
});

// ---- 4. admission -------------------------------------------------------------------------

section('admission-form', async data => {
  const out = $('admission-out');
  const cells = new Map();
  const limits = new Map();
  const waited = new Set();
  let retries = 0;
  let longestWaitMs = 0;
  let summary = '';
  const draw = () => {
    const waiting = [...cells.values()].filter(c => c.state === 'waiting').length;
    const running = [...cells.values()].filter(c => c.state === 'running').length;
    const done = [...cells.values()].filter(c => c.state === 'done').length;
    out.innerHTML = `<div class="meters">${[...limits.entries()].map(([name, l]) =>
        `<code>${esc(name)}</code><div class="meter"><span style="width:${Math.min(100, 100 * l.inUse / l.capacity)}%"></span></div><span>${l.inUse}/${l.capacity} in use, ${l.waiters} waiting</span>`).join('')}</div>
      <div class="board">${[...cells.values()].map(c => `<div class="cell ${c.state}" title="${esc(c.why || '')}">${c.number}</div>`).join('')}</div>
      <p>${badge('b-warn', `${waiting} waiting, holding nothing`)} ${badge('b-run', `${running} granted both and working`)} ${badge('b-ok', `${done} posted`)}</p>${summary}`;
  };
  out.innerHTML = '<span class="spinner"></span>';
  await stream('admission', {entries: Number(data.get('entries'))}, l => {
    if (l.type === 'job' && l.job.tool === 'post_entry') {
      const cell = cells.get(l.job.id) || {number: cells.size + 1, state: 'queued'};
      cells.set(l.job.id, cell);
      if (l.kind === 'admission') {
        limits.set(l.limiter, {inUse: l.inUse, capacity: l.capacity, waiters: l.waiters});
        if (l.state === 'held') { cell.state = 'waiting'; cell.why = `waiting for ${l.limiter}`; waited.add(l.job.id); }
        if (l.state === 'granted_from_hold') longestWaitMs = Math.max(longestWaitMs, l.waitMs);
      }
      if (l.kind === 'retry') retries++;
      if (l.kind === 'started') { cell.state = 'running'; cell.why = 'granted a connection and a posting slot together'; }
      if (l.kind === 'completed') { cell.state = 'done'; cell.why = 'posted, connection given back'; }
    }
    if (l.type === 'workflow_complete') {
      summary = `<div class="answer">${l.answer.posted} postings in ${(l.answer.elapsedMs / 1000).toFixed(1)} s.<br>`
          + `${waited.size} waited in line, the longest for ${(longestWaitMs / 1000).toFixed(1)} s, holding nothing while they waited.<br>`
          + `${retries} retried.</div>`;
    }
    if (l.type === 'workflow_failed') summary = `<div class="callout bad">${esc(l.message)}</div>`;
    draw();
  });
});

// ---- 5. benchmark -------------------------------------------------------------------------

section('benchmark-form', async data => {
  const out = $('benchmark-out');
  const rows = new Map();
  let tail = '';
  const draw = () => {
    out.innerHTML = `<div class="scroll"><table><tr><th>run</th><th>state</th><th class="num">cost</th><th class="num">score</th><th>judge</th></tr>
      ${[...rows.values()].map(r => `<tr><td>${esc(r.key)}</td><td>${esc(r.state || 'waiting')}</td><td class="num">${money(r.cost, r.currency)}</td><td class="num">${r.score ?? ''}</td><td class="fine">${esc(r.reason || '')}</td></tr>`).join('')}
      </table></div>${tail}`;
  };
  out.innerHTML = '<span class="spinner"></span>';
  await stream('benchmark', {query: data.get('query'), runs: Number(data.get('runs'))}, l => {
    if (l.type === 'status' && l.status === 'plan') l.rows.forEach(r => rows.set(r.key, {key: r.key}));
    if (l.type === 'progress' && rows.has(l.row)) {
      const row = rows.get(l.row);
      if (!l.child) row.state = l.kind;
      if (l.measured) { row.cost = l.measured.cost; row.currency = l.measured.currency; }
      if (l.score != null) { row.score = l.score; row.reason = l.reason; }
    }
    if (l.type === 'workflow_complete') {
      // the judge's mean score (this race sets no scorer in code); a model with no score sorts last
      const scoreOf = s => s.meanJudgeScore;
      const means = [...l.report.summaries].sort((a, b) =>
          (scoreOf(a) == null) - (scoreOf(b) == null) || (scoreOf(b) ?? 0) - (scoreOf(a) ?? 0) || (a.meanCost ?? 0) - (b.meanCost ?? 0));
      tail = `<div class="label">Per model, best score first, cheaper first among equals</div><div class="scroll"><table>
          <tr><th>model</th><th class="num">score</th><th class="num">cost</th><th class="num">wall time</th><th class="num">failed</th></tr>
          ${means.map(s => `<tr><td>${esc(s.modelId)}${s.reference ? ' ' + badge('b-muted', 'reference') : ''}</td><td class="num">${scoreOf(s)?.toFixed(1) ?? ''}</td><td class="num">${money(s.meanCost, s.currency)}</td><td class="num">${s.meanWallMs != null ? (s.meanWallMs / 1000).toFixed(1) + ' s' : ''}</td><td class="num">${s.failed}</td></tr>`).join('')}
        </table></div><div class="answer"><b>Reference answer</b> ${esc(l.answer.reply)}</div>`;
    }
    if (l.type === 'workflow_failed') tail = `<div class="callout bad">${esc(l.message)}</div>`;
    draw();
  });
});

loadStatus().catch(e => { $('status').textContent = e.message; });
