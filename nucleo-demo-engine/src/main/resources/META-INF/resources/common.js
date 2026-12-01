// What every page of the demos shares: element lookup, escaping and the number formats.
const $ = id => document.getElementById(id);
const esc = v => v === null || v === undefined ? '' : String(v).replace(/[&<>"']/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
const int = n => n === null || n === undefined ? '–' : Math.round(n).toLocaleString('en-US');
const dec = n => n === null || n === undefined ? '–' : (Number.isInteger(n) ? n.toLocaleString('en-US') : n.toLocaleString('en-US', {maximumFractionDigits: 1}));
/** A call can cost a millionth of a dollar: amounts too small for the requested digits get six. */
function money(amount, currency, digits) {
  if (amount === null || amount === undefined) return '–';
  let d = digits ?? 4;
  if (amount !== 0 && Math.abs(amount) < Math.pow(10, -d)) d = 6;
  if (!currency) return amount.toLocaleString('en-US', {maximumFractionDigits: d});
  // a currency a document states comes as the model read it, and "EUROS" is no ISO code
  if (!/^[A-Z]{3}$/.test(currency)) return amount.toLocaleString('en-US', {minimumFractionDigits: d, maximumFractionDigits: d}) + ' ' + currency;
  return new Intl.NumberFormat('en-US', {style: 'currency', currency, minimumFractionDigits: d, maximumFractionDigits: d}).format(amount);
}
function spent(map, digits) {
  const parts = Object.entries(map || {}).map(([c, a]) => money(a, c, digits));
  return parts.length ? parts.join(' + ') : money(0, 'USD', digits);
}
/** Reads a newline-delimited JSON response as it arrives, one parsed line at a time. */
async function readLines(response, onLine) {
  const reader = response.body.getReader();
  const decoder = new TextDecoder();
  let buffer = '';
  for (;;) {
    const {value, done} = await reader.read();
    if (done) break;
    buffer += decoder.decode(value, {stream: true});
    let newline;
    while ((newline = buffer.indexOf('\n')) >= 0) {
      const line = buffer.slice(0, newline).trim();
      buffer = buffer.slice(newline + 1);
      if (line) onLine(JSON.parse(line));
    }
  }
}
/** Green at 0, red at 1. */
function heat(badness) {
  const b = Math.max(0, Math.min(1, badness));
  return `hsl(${Math.round(130 * (1 - b))}, 70%, 42%)`;
}
