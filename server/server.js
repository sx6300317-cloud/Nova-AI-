// Nova AI optional backend. No dependencies (Node 18+).
//   BRAVE_API_KEY=...  node server/server.js        (key stays on the server, never in the app)
// Endpoints: GET /health, POST /image/search, POST /web/search, POST /web/content
// Photos are never accepted or stored. Reverse-image search is NOT provided (see README).
const http = require('http');
const dns = require('dns').promises;
const net = require('net');

const PORT = +process.env.PORT || 8787;
const KEY = process.env.BRAVE_API_KEY || '';
const LIMIT = +process.env.RATE_LIMIT || 30;           // requests per minute per IP
const ALLOW_PRIVATE = process.env.ALLOW_PRIVATE === '1'; // tests only
const hits = new Map();

function limited(ip) {
  const now = Date.now(), a = (hits.get(ip) || []).filter(t => now - t < 60000);
  a.push(now); hits.set(ip, a);
  return a.length > LIMIT;
}
setInterval(() => { const now = Date.now(); for (const [k, v] of hits) if (!v.some(t => now - t < 60000)) hits.delete(k); }, 60000).unref();

const send = (res, code, obj) => { res.writeHead(code, { 'content-type': 'application/json', 'cache-control': 'no-store' }); res.end(JSON.stringify(obj)); };
const readJson = (req) => new Promise((ok, bad) => {
  let n = 0; const parts = [];
  req.on('data', c => { n += c.length; if (n > 20000) { bad(Object.assign(new Error('too big'), { code: 413 })); req.destroy(); } else parts.push(c); });
  req.on('end', () => { try { ok(JSON.parse(Buffer.concat(parts).toString() || '{}')); } catch (e) { bad(Object.assign(new Error('bad json'), { code: 400 })); } });
});
const cleanQ = (q) => (typeof q === 'string' && q.trim().length >= 2 && q.length <= 300) ? q.trim() : null;

async function brave(path, q, extra) {
  if (!KEY) throw Object.assign(new Error('Search provider key is not configured on the server'), { code: 503 });
  const r = await fetch('https://api.search.brave.com/res/v1/' + path + '?q=' + encodeURIComponent(q) + (extra || ''), { headers: { 'X-Subscription-Token': KEY, accept: 'application/json' } });
  if (!r.ok) throw Object.assign(new Error('Search provider error ' + r.status), { code: 502 });
  return r.json();
}

async function safeUrl(u) {
  let url; try { url = new URL(u); } catch (e) { throw Object.assign(new Error('bad url'), { code: 400 }); }
  if (url.protocol !== 'https:' && !(ALLOW_PRIVATE && url.protocol === 'http:')) throw Object.assign(new Error('only https links are allowed'), { code: 400 });
  if (!ALLOW_PRIVATE) {
    const addrs = net.isIP(url.hostname) ? [{ address: url.hostname }] : await dns.lookup(url.hostname, { all: true });
    for (const { address } of addrs) if (/^(127\.|10\.|192\.168\.|169\.254\.|172\.(1[6-9]|2\d|3[01])\.|0\.|::1|fc|fd|fe80)/i.test(address)) throw Object.assign(new Error('that address is not allowed'), { code: 400 });
  }
  return url;
}
async function robotsAllow(url) {
  try {
    const r = await fetch(url.origin + '/robots.txt', { signal: AbortSignal.timeout(4000) });
    if (!r.ok) return true;
    let on = false, deny = [];
    for (const line of (await r.text()).split('\n')) {
      const [k, ...v] = line.split('#')[0].split(':'); const key = (k || '').trim().toLowerCase(), val = v.join(':').trim();
      if (key === 'user-agent') on = val === '*';
      else if (on && key === 'disallow' && val) deny.push(val);
    }
    return !deny.some(d => url.pathname.startsWith(d));
  } catch (e) { return true; }
}
const text = (h) => h.replace(/<(script|style|noscript|title|head)[\s\S]*?<\/\1>/gi, ' ').replace(/<[^>]+>/g, ' ').replace(/&nbsp;/g, ' ').replace(/&amp;/g, '&').replace(/\s+/g, ' ').trim();

const routes = {
  'POST /image/search': async (b) => {
    if (b.image || b.imageBase64) throw Object.assign(new Error('Photos are not accepted. Send a text query. Reverse-image search is not available.'), { code: 501 });
    const q = cleanQ(b.q); if (!q) throw Object.assign(new Error('q must be 2-300 characters'), { code: 400 });
    const d = await brave('images/search', q, '&count=12&safesearch=moderate');
    return { results: (d.results || []).slice(0, 12).map(x => ({ t: x.title || '', s: x.source || '', u: x.url, img: x.thumbnail && x.thumbnail.src })) };
  },
  'POST /web/search': async (b) => {
    const q = cleanQ(b.q); if (!q) throw Object.assign(new Error('q must be 2-300 characters'), { code: 400 });
    const d = await brave('web/search', q, '&count=8');
    return { results: ((d.web && d.web.results) || []).slice(0, 8).map(x => ({ t: x.title, s: x.description, u: x.url })) };
  },
  'POST /web/content': async (b) => {
    const url = await safeUrl(b.url);
    if (!(await robotsAllow(url))) throw Object.assign(new Error('The site asks robots not to read this page'), { code: 403 });
    const r = await fetch(url, { redirect: 'manual', headers: { 'user-agent': 'NovaAI-Reader/1.0' }, signal: AbortSignal.timeout(8000) });
    if (r.status >= 300 && r.status < 400) throw Object.assign(new Error('redirects are not followed'), { code: 400 });
    if (!r.ok) throw Object.assign(new Error('page returned ' + r.status), { code: 502 });
    if (!/text\/html|text\/plain/.test(r.headers.get('content-type') || '')) throw Object.assign(new Error('not a text page'), { code: 415 });
    const raw = (await r.text()).slice(0, 600000);
    const title = (raw.match(/<title[^>]*>([\s\S]*?)<\/title>/i) || [, ''])[1];
    return { url: url.href, title: text(title), text: text(raw).slice(0, 8000) };
  },
};

const server = http.createServer(async (req, res) => {
  const ip = (req.headers['x-forwarded-for'] || req.socket.remoteAddress || '').split(',')[0].trim();
  try {
    const path = req.url.split('?')[0];
    if (req.method === 'GET' && path === '/health') return send(res, 200, { ok: true, search: !!KEY });
    if (limited(ip)) return send(res, 429, { error: 'Too many requests. Try again in a minute.' });
    const h = routes[req.method + ' ' + path];
    if (!h) return send(res, 404, { error: 'not found' });
    send(res, 200, await h(await readJson(req)));
  } catch (e) { send(res, e.code >= 400 && e.code < 600 ? e.code : 500, { error: e.code ? e.message : 'server error' }); }
});
if (require.main === module) server.listen(PORT, () => console.log('Nova backend on :' + PORT));
module.exports = server;
