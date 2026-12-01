// The race table, shared by every page that races a benchmark. Loaded after common.js.
// The server streams one JSON line per event of every run, judge and model call as it happens
// (the same events a chat UI renders over its socket). One row per run carries its status and
// what it is doing right now, gains its spend and the judge's verdict as they land, and the rows
// re-sort by the judge's score - price only breaks ties - so the best answers rise to the top
// while the race is still on. When the last line lands, the report's ledger figures replace the
// running ones and the answer heads the table.

// Filled by the page from the catalog, so the table can say which Grade a model id belongs to
// without each endpoint repeating the catalog.
let gradeOf = {};

const RACE_BADGE = {queued: 'b-muted', running: 'b-run', retrying: 'b-warn', correcting: 'b-warn', answered: 'b-ok', judging: 'b-run', judged: 'b-ok',
  reference: 'b-ok', 'judge failed': 'b-warn', unjudged: 'b-warn', failed: 'b-bad', 'timed out': 'b-bad', cancelled: 'b-bad'};
const RACE_BUSY = status => status === 'running' || status === 'retrying' || status === 'correcting';
// An upstream retry is the provider failing or throttling; a correction is the model's own answer
// being re-asked because it did not parse or validate. The table counts them apart.
function raceRetry(r, f) {
  if (f.retry === 'correction' || f.retry === 'truncation') { r.status = 'correcting'; r.corrections++; }
  else { r.status = 'retrying'; r.retries++; }
  r.note = f.message;
}
const raceCounts = r => [r.retries ? `${r.retries} upstream retr${r.retries === 1 ? 'y' : 'ies'}` : '', r.corrections ? `${r.corrections} correction${r.corrections === 1 ? '' : 's'}` : ''].filter(Boolean).join(', ');
const scored = r => r.judgeScore !== null && r.judgeScore !== undefined;

/** The rows in table order: the reference first, then scored ones by the judge's score, price breaking ties; the rest in race order. */
function raceOrder(race) {
  const rows = [...race.rows.values()];
  const rank = r => !r.model ? 0 : scored(r) ? 1 : 2;
  return rows.map((r, i) => [r, i]).sort(([a, i], [b, j]) =>
    (rank(a) - rank(b)) || (scored(a) ? ((b.judgeScore - a.judgeScore) || ((a.cost ?? Infinity) - (b.cost ?? Infinity))) : 0) || (i - j)).map(([r]) => r);
}

function raceHeader(race, now) {
  const rows = [...race.rows.values()];
  const count = status => rows.filter(r => r.status === status).length;
  const running = rows.filter(r => RACE_BUSY(r.status) || r.status === 'judging').length;
  const o = race.outcome;
  return (o ? `<div class="answer">${esc(race.answerText(o.answer))}</div>
    <div class="facts"><div>Reference Grade<b>${esc(o.report.grade)}</b></div><div>Runs per model<b>${int(o.report.runs)}</b></div>
      <div>Judged by<b>${esc(o.report.judgeModel || '–')}</b></div><div>Took<b>${int(o.report.elapsedMs)} ms</b></div></div>
    ${o.report.judgeFailure ? `<div class="callout warn">The judge could not run, so no answer is scored: ${esc(o.report.judgeFailure)}</div>` : ''}` : '') +
    `<div class="facts"><div>${esc(race.overall)}</div><div><b>${running}</b> running</div><div><b>${rows.filter(scored).length}</b> scored</div>
      <div><b>${count('failed') + count('timed out') + count('cancelled')}</b> failed</div><div><b>${((o ? race.ended : now) - race.started) / 1000 | 0} s</b> elapsed</div></div>`;
}

function raceTable(race, now) {
  const rows = raceOrder(race);
  const elapsed = r => r.wallMs !== null && r.wallMs !== undefined ? `${int(r.wallMs)} ms` : r.startedAt ? `${((r.doneAt || now) - r.startedAt) / 1000 | 0} s` : '';
  const costs = rows.map(r => r.cost).filter(c => c !== null && c !== undefined);
  const cheapest = Math.min(...costs), dearest = Math.max(...costs);
  const costHeat = c => c === null || c === undefined ? '' : `style="color:${heat(dearest > cheapest ? (c - cheapest) / (dearest - cheapest) : 0)}"`;
  const scoreHeat = v => v === null || v === undefined ? '' : `style="color:${heat(1 - v / 10)}"`;
  // the judge's reason and a failure's message are long: folded under the row's short note,
  // opened per row, and the open ones stay open across the live repaints
  // the verdict's two parts and the tool fault lead, the judge's reason follows, one bullet each
  const verdict = r => `<ul class="items">${[scored(r) ? `accuracy: ${dec(r.judgeAccuracy)} of 7` : '', scored(r) ? `shown work: ${dec(r.judgeReasoning)} of 3` : '',
    r.judgeToolFault ? `tool fault: ${r.judgeToolFault}` : '', r.judgeReason ? `reason: ${r.judgeReason}` : ''].filter(Boolean).map(x => `<li>${esc(x)}</li>`).join('')}</ul>`;
  const why = r => r.failure ? ['why', esc(r.failure)] : r.judgeReason ? ['reason', verdict(r)] : null;
  const noteCell = r => why(r)
    ? `<span class="why-toggle" data-row="${esc(r.key)}">${race.open.has(r.key) ? '▾' : '▸'} ${esc(why(r)[0])}</span>`
    : `<div class="note" title="${esc(r.note)}">${esc(r.note)}</div>`;
  const whyRow = r => why(r) && race.open.has(r.key) ? `<tr class="why-row"><td colspan="10">${why(r)[1]}</td></tr>` : '';
  return `<div class="scroll"><table><tr><th>Model</th><th>Grade</th><th class="num">Run</th><th>Status</th><th>Right now</th><th class="num">Time</th><th class="num">Calls</th><th class="num">Tokens in/out</th><th class="num">Cost</th><th class="num" title="accuracy of 7 plus shown work of 3">Judge</th></tr>
    ${rows.map(r => `<tr><td class="nowrap" title="${r.servedModel ? `served as ${esc(r.servedModel)}` : ''}">${r.model ? esc(r.model) : '<span class="badge b-muted">reference</span>'}</td>
      <td>${esc(r.model ? gradeOf[r.model] || '' : '')}</td><td class="num">${r.model ? r.run : ''}</td>
      <td><span class="badge ${RACE_BADGE[r.status] || 'b-muted'}">${esc(r.status)}</span>${raceCounts(r) ? ` <span class="muted">${esc(raceCounts(r))}</span>` : ''}</td>
      <td>${noteCell(r)}</td><td class="num">${elapsed(r)}</td>
      <td class="num">${r.calls ? int(r.calls) : ''}</td><td class="num">${r.calls ? `${int(r.inputTokens)} / ${int(r.outputTokens)}` : ''}</td>
      <td class="num heat" ${costHeat(r.cost)}>${r.cost === null || r.cost === undefined ? '' : money(r.cost, r.currency)}</td>
      <td class="num heat" ${scoreHeat(r.judgeScore)}>${scored(r) ? r.judgeScore : ''}</td></tr>${whyRow(r)}`).join('')}
    </table></div>
    <ul class="fine">
      <li>The reference is the strongest model this deployment serves, the same one that judges.</li>
      <li>Rows sort by the judge's score as verdicts land, best answers on top.</li>
      <li>Price only breaks ties.</li>
      <li>Unscored rows wait below in race order.</li>
      <li>Cost goes from green for the cheapest run to red for the dearest.</li>
      <li>The judge's score goes from green at 10 to red at 0.</li>
    </ul>`;
}

const raceBoard = (race, now) => raceHeader(race, now) + raceTable(race, now);

function raceEvent(race, f) {
  if (f.type === 'status' && f.status === 'plan') {
    for (const row of f.rows) race.rows.set(row.key, {...row, status: 'queued', note: '', retries: 0, corrections: 0, startedAt: null, doneAt: null,
      calls: 0, inputTokens: 0, outputTokens: 0, cost: null, currency: null, servedModel: null, wallMs: null,
      judgeScore: null, judgeAccuracy: null, judgeReasoning: null, judgeToolFault: null, judgeReason: '', failure: ''});
    return;
  }
  if (f.type === 'status' && f.status === 'overall') { race.overall = f.message; return; }
  if (f.type !== 'progress') return;
  const r = race.rows.get(f.row);
  if (!r) return;
  const attempt = f.attempt > 1 ? ` (attempt ${f.attempt})` : '';
  if (f.measured) {
    // the row's spend so far, summed server-side from the responses its finished jobs carried
    Object.assign(r, f.measured);
  }
  if (f.role === 'judge') {
    // the judge of this row's answer: its own events, and its one call's
    if (f.kind === 'started' && !f.child) { r.status = 'judging'; r.note = 'the judge reads the answer' + attempt; }
    else if (f.kind === 'retry') { r.status = 'judging'; r.note = f.message; }
    else if (f.kind === 'completed' && !f.child) {
      r.status = 'judged'; r.note = 'judged';
      if (f.score !== undefined) { r.judgeScore = f.score; r.judgeAccuracy = f.accuracy; r.judgeReasoning = f.reasoning; r.judgeToolFault = f.toolFault || null; r.judgeReason = f.reason || ''; }
    }
    else if ((f.kind === 'failed' || f.kind === 'timed_out') && !f.child) { r.status = 'judge failed'; r.note = 'the judge failed'; r.judgeReason = 'the judge failed: ' + (f.message || ''); }
    return;
  }
  if (f.child) {
    // a call the run made: it says what the run is waiting on, never changes the run's outcome
    if (f.kind === 'started') { if (RACE_BUSY(r.status)) { r.status = 'running'; r.note = `calling the model${attempt}`; } }
    else if (f.kind === 'retry') { if (RACE_BUSY(r.status)) raceRetry(r, f); }
    else if (f.kind === 'completed') { if (RACE_BUSY(r.status)) { r.status = 'running'; r.note = 'the model answered; the agent reasons on'; } }
    else if (f.kind === 'failed') { if (RACE_BUSY(r.status)) r.note = 'a call failed: ' + (f.message || ''); }
    else if (f.kind === 'progress' && f.message) r.note = f.message;
    return;
  }
  switch (f.kind) {
    case 'queued': r.status = 'queued'; r.note = 'waiting for admission'; break;
    case 'started': r.status = 'running'; r.startedAt = r.startedAt || f.at; r.note = 'running' + attempt; break;
    case 'progress': if (f.message) r.note = f.message; break;
    case 'retry': raceRetry(r, f); break;
    case 'completed': r.doneAt = f.at; if (r.model) { r.status = 'answered'; r.note = 'answered; waiting for the judge'; } else { r.status = 'reference'; r.note = 'the ground truth the others are judged against'; } break;
    case 'failed': r.status = 'failed'; r.doneAt = f.at; r.note = 'failed'; r.failure = f.message || 'failed'; break;
    case 'timed_out': r.status = 'timed out'; r.doneAt = f.at; r.note = 'timed out'; r.failure = f.message || 'timed out'; break;
    case 'cancelled': r.status = 'cancelled'; r.doneAt = f.at; r.note = 'cancelled'; r.failure = f.message || 'cancelled'; break;
  }
}

/**
 * A new race drawn live into {@code out}: the board repaints every second and on every
 * {@link raceEvent}, and a row's toggle opens or closes its reason row, the open set surviving
 * the repaints. {@code answerText} reads the text the head of the table shows from the raced
 * agent's answer, whose shape is the page's. Returns the race with its {@code paint} and {@code stop}.
 */
function mountRace(out, answerText) {
  const race = {rows: new Map(), overall: 'Submitting the race…', started: Date.now(), open: new Set(), answerText};
  const board = document.createElement('div');
  out.innerHTML = '';
  out.appendChild(board);
  board.addEventListener('click', e => {
    const toggle = e.target.closest('.why-toggle');
    if (!toggle) return;
    if (race.open.has(toggle.dataset.row)) race.open.delete(toggle.dataset.row); else race.open.add(toggle.dataset.row);
    race.paint();
  });
  race.paint = () => { board.innerHTML = raceBoard(race, Date.now()); };
  race.paint();
  const timer = setInterval(race.paint, 1000);
  race.stop = () => clearInterval(timer);
  return race;
}

/**
 * Ends a race on its {@code workflow_complete} line: the report's ledger figures are the record,
 * so they replace the running sums, and the judge's verdicts and each run's outcome come from it too.
 */
function finishRace(race, outcome) {
  for (const w of outcome.report.rows) {
    const r = race.rows.get(w.reference ? 'reference' : `${w.modelId}#${w.run}`);
    if (!r) continue;
    Object.assign(r, {calls: w.calls, inputTokens: w.inputTokens, outputTokens: w.outputTokens, cost: w.cost, currency: w.currency,
      servedModel: w.servedModelId, wallMs: w.wallMs, judgeScore: w.judgeScore, judgeAccuracy: w.judgeAccuracy, judgeReasoning: w.judgeReasoning,
      judgeToolFault: w.judgeToolFault || null, judgeReason: w.judgeReason || ''});
    if (!w.succeeded) { r.status = 'failed'; r.note = 'failed'; r.failure = w.failure || r.failure; }
    else if (!r.model) { r.status = 'reference'; r.note = 'the ground truth the others are judged against'; }
    else if (scored(r)) { r.status = 'judged'; r.note = 'judged'; }
    else { r.status = 'unjudged'; r.note = 'no verdict'; }
  }
  race.outcome = outcome;
  race.ended = Date.now();
  race.overall = 'The race is over';
  race.paint();
}
