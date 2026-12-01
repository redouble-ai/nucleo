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
 * with the job that carried it out, the way the trace pairs them (same caller, same turn, same
 * tool name, in order). A decided call that never became a job was refused at submission, before
 * it existed: known once the caller has moved on to a later turn, or the run has ended.
 */
function callTracker() {
  const jobs = new Map();
  const calls = [];
  const settleBefore = (parent, iteration) => calls.forEach(c => {
    if (c.parent === parent && c.iteration < iteration && !c.job && !c.refused) c.refused = true;
  });
  return {
    jobs,
    calls,
    line(l) {
      if (l.type !== 'job') return;
      const j = l.job;
      const job = jobs.get(j.id) || {id: j.id, parent: j.parent, name: j.name, tool: j.tool, own: j.own};
      jobs.set(j.id, job);
      if (j.parent != null && j.iteration != null) settleBefore(j.parent, j.iteration);
      // a final turn's one call is the answer itself, which no job carries out
      if (l.kind === 'completed' && l.turn && !l.turn.finalAnswer) {
        for (const decided of l.turn.toolCalls) {
          calls.push({parent: j.parent, iteration: j.iteration, name: decided.name, input: decided.input, job: null, refused: false});
        }
      }
      else if (l.kind === 'queued' && j.tool) {
        const call = calls.find(c => c.parent === j.parent && c.iteration === j.iteration && c.name === j.tool && !c.job);
        if (call) call.job = j.id;
      }
      else if (l.kind === 'completed') {
        job.result = l.result;
        job.done = true;
      }
      else if (l.kind === 'failed') {
        job.failed = {message: l.message, llmMessage: l.llmMessage, correctable: l.correctable};
      }
    },
    end() {
      calls.forEach(c => { if (!c.job) c.refused = true; });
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
  const rows = tracker.calls.map(call => {
    const job = call.job ? tracker.jobs.get(call.job) : null;
    const who = call.input && call.input.customerId ? call.input.customerId : '';
    let outcome;
    if (call.refused) {
      outcome = `${badge('b-bad', 'refused')} before it ran: this flow is bound to C-100 and the call names ${esc(who)}`;
    }
    else if (!job || (!job.done && !job.failed)) {
      outcome = badge('b-run', 'running');
    }
    else if (job.failed) {
      outcome = `${badge('b-bad', 'failed')} ${esc(job.failed.llmMessage || job.failed.message)}`;
    }
    else if (call.name === 'customer_file' && job.result && job.result.documents) {
      outcome = `${badge('b-ok', 'read')} ${job.result.documents.length} documents`
          + job.result.documents.map(d => `<div class="doc">${esc(d.title)}: ${esc(d.text)}</div>`).join('');
    }
    else {
      outcome = badge('b-ok', 'done');
    }
    return `<tr><td class="depth${tracker.depth(call)}"><code>${esc(call.name)}</code></td><td><b>${esc(who)}</b></td><td>${outcome}</td></tr>`;
  }).join('');
  const principal = `<p class="fine">Principal <code>adjuster</code>: allowed by <code>customer_file</code> to read every customer's file.</p>`;
  const answer = finished && finished.answer
      ? `<div class="answer"><b>Findings</b> ${esc(finished.answer.findings)}<br><b>Files read</b> ${esc((finished.answer.filesRead || []).join(', '))}</div>`
      : finished && finished.failure ? `<div class="callout bad">${esc(finished.failure)}</div>` : '';
  target.innerHTML = principal + `<table class="calls"><tr><th>call</th><th>customer</th><th>outcome</th></tr>${rows}</table>` + answer;
}

async function runScope(bound, target) {
  const tracker = callTracker();
  let finished = null;
  target.innerHTML = '<span class="spinner"></span>';
  await stream('scope', {bound}, l => {
    tracker.line(l);
    if (l.type === 'workflow_complete') { tracker.end(); finished = {answer: l.answer}; }
    if (l.type === 'workflow_failed') { tracker.end(); finished = {failure: l.message}; }
    drawScope(target, tracker, finished);
  });
}

section('scope-form', () => Promise.all([runScope(false, $('scope-unbound')), runScope(true, $('scope-bound'))]));

// ---- 2. artifacts -------------------------------------------------------------------------

/**
 * The model's prose with every order number and date it wrote marked: kept when the tool
 * returned that value, in any record, selected or not; changed when the tool never did.
 */
function markProse(prose, returned) {
  const held = new Set();
  const collect = value => {
    if (typeof value === 'string') held.add(value);
    else if (value && typeof value === 'object') Object.values(value).forEach(collect);
  };
  collect(returned);
  return esc(prose).replace(/A-\d{4}|\d{4}-\d{2}-\d{2}/g, token => `<mark class="${held.has(token) ? 'kept' : 'changed'}">${token}</mark>`);
}

section('artifacts-form', async data => {
  const out = $('artifacts-out');
  out.innerHTML = '<span class="spinner"></span>';
  let toolResult = null;
  await stream('artifacts', {query: data.get('query')}, l => {
    if (l.type === 'job' && l.kind === 'completed' && l.job.tool) toolResult = l.result;
    if (l.type === 'workflow_failed') out.innerHTML = `<div class="callout bad">${esc(l.message)}</div>`;
    if (l.type !== 'workflow_complete') return;
    const records = l.artifacts;
    out.innerHTML = `<div class="twotext">
        <div><div class="label">What the model wrote</div><p class="said">${markProse(l.answer.summary || '', [toolResult, records])}</p>
          <p class="fine"><mark class="kept">kept</mark> a value the tool returned · <mark class="changed">changed</mark> a value the tool never returned</p></div>
        <div><div class="label">What the caller received: the tool's own records</div>
          <table><tr><th>reference</th><th>order</th><th>status</th><th>promised for</th><th>note</th></tr>
          ${records.map(r => `<tr><td><code>${esc(r.artifactRef || '')}</code></td><td>${esc(r.orderNumber)}</td><td>${esc(r.status)}</td><td>${esc(r.promisedFor)}</td><td>${esc(r.note)}</td></tr>`).join('')}</table></div>
      </div>`
      + (toolResult ? `<details><summary>What the tool returned, before the model chose</summary><pre>${esc(JSON.stringify(toolResult, null, 2))}</pre></details>` : '');
  });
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
