// Run: node tests/ai-logic.test.js   (no dependencies)
const fs = require('fs'), path = require('path'), vm = require('vm'), assert = require('assert');
const html = fs.readFileSync(path.join(__dirname, '../app/src/main/assets/www/index.html'), 'utf8');
const script = html.slice(html.indexOf('<script>') + 8, html.lastIndexOf('</script>'));

// 1) the whole page script must at least parse
new vm.Script(script);

// 2) no key-looking strings anywhere in the page
assert(!/gsk_[A-Za-z0-9]{20,}|AIza[A-Za-z0-9_-]{20,}|AQ\.[A-Za-z0-9_-]{20,}/.test(html), 'key found in HTML!');

// 3) AI routing logic against a mock native bridge
const block = script.slice(script.indexOf('/* AI: keys live'), script.indexOf('/* ---------- Settings'));
const b64 = s => Buffer.from(s, 'utf8').toString('base64');

function run(handler, opts = {}) {
  const calls = [];
  const ctx = {
    atob: s => Buffer.from(s, 'base64').toString('binary'),
    escape: global.escape, decodeURIComponent, JSON, Error, Promise, console,
  };
  ctx.window = ctx;   // like a browser: window === global object
  if (opts.brain) ctx.localStorage = { getItem: () => opts.brain };
  ctx.window.NovaNative = {
    connectorList: () => JSON.stringify(opts.connected || []),
    call(id, provider, model, body) {
      const b = JSON.parse(body); calls.push({ provider, model, b });
      const [status, payload] = handler(provider, b);
      setImmediate(() => ctx.window.__novaDone(id, status, b64(JSON.stringify(payload))));
    }
  };
  vm.createContext(ctx);
  vm.runInContext(block + '\nloadConnected();this.ask=ask;', ctx);
  return { ask: ctx.ask, calls };
}
const groqOK = t => [200, { choices: [{ message: { content: t } }] }];
const gemOK = t => [200, { candidates: [{ content: { parts: [{ text: t }] } }] }];

(async () => {
  // text -> Groq first, with system prompt + roles
  let t = run(p => p === 'groq' ? groqOK('[happy] হ্যালো 😊') : [500, {}]);
  let out = await t.ask([{ role: 'user', text: 'hi' }]);
  assert.strictEqual(out, '[happy] হ্যালো 😊');            // Unicode survives the base64 trip
  assert.strictEqual(t.calls.length, 1);
  assert.strictEqual(t.calls[0].provider, 'groq');
  assert.strictEqual(t.calls[0].b.messages[0].role, 'system');
  assert.strictEqual(t.calls[0].b.messages[1].content, 'hi');

  // Groq fails -> Gemini answers
  t = run(p => p === 'groq' ? [429, {}] : gemOK('[cool] backup'));
  out = await t.ask([{ role: 'user', text: 'hi' }]);
  assert.strictEqual(out, '[cool] backup');
  assert.deepStrictEqual(t.calls.map(c => c.provider), ['groq', 'gemini']);
  assert.strictEqual(t.calls[1].b.contents[0].role, 'user');

  // image -> Gemini first with inlineData; history roles mapped to model
  const img = 'data:image/jpeg;base64,QUJD';
  t = run(p => p === 'gemini' ? gemOK('[curious] a picture') : [500, {}]);
  out = await t.ask([{ role: 'user', text: 'a' }, { role: 'assistant', text: 'b' }, { role: 'user', text: 'what is this' }], img);
  assert.strictEqual(out, '[curious] a picture');
  assert.strictEqual(t.calls[0].provider, 'gemini');
  const last = t.calls[0].b.contents.at(-1);
  assert.strictEqual(last.parts[0].inlineData.mimeType, 'image/jpeg');
  assert.strictEqual(last.parts[0].inlineData.data, 'QUJD');
  assert.strictEqual(t.calls[0].b.contents[1].role, 'model');

  // image, Gemini fails -> Groq vision with image_url
  t = run(p => p === 'gemini' ? [503, {}] : groqOK('[wink] ok'));
  out = await t.ask([{ role: 'user', text: 'x' }], img);
  assert.strictEqual(out, '[wink] ok');
  assert.strictEqual(t.calls[1].b.messages.at(-1).content[1].image_url.url, img);

  // both fail -> throws
  t = run(() => [500, {}]);
  await assert.rejects(t.ask([{ role: 'user', text: 'x' }]));

  // history that starts with an assistant turn is trimmed
  t = run(p => groqOK('[happy] k'));
  await t.ask([{ role: 'assistant', text: 'old' }, { role: 'user', text: 'q' }]);
  assert.strictEqual(t.calls[0].b.messages[1].role, 'user');

  // plain browser (no native bridge) -> clear error, no retry loop
  const ctx2 = { atob, escape, decodeURIComponent, JSON, Error, Promise }; ctx2.window = ctx2;
  vm.createContext(ctx2); vm.runInContext(block + '\nthis.ask=ask;', ctx2);
  await assert.rejects(ctx2.ask([{ role: 'user', text: 'x' }]), /no-native/);

  // connected ChatGPT chosen as brain -> goes first (OpenAI style)
  t = run(p => p === 'openai' ? groqOK('[happy] from gpt') : [500, {}], { brain: 'openai', connected: ['openai'] });
  out = await t.ask([{ role: 'user', text: 'hi' }]);
  assert.strictEqual(out, '[happy] from gpt');
  assert.deepStrictEqual(t.calls.map(c => c.provider), ['openai']);
  assert.strictEqual(t.calls[0].model, 'gpt-4o-mini');

  // Claude connector: Anthropic body shape + image block, response parsing
  t = run(p => p === 'anthropic' ? [200, { content: [{ type: 'text', text: '[wink] from claude' }] }] : [500, {}], { brain: 'anthropic', connected: ['anthropic'] });
  out = await t.ask([{ role: 'user', text: 'look' }], img);
  assert.strictEqual(out, '[wink] from claude');
  assert.strictEqual(t.calls[0].b.system.startsWith('You are Nova'), true);
  assert.strictEqual(t.calls[0].b.messages[0].content[0].type, 'image');

  // connector fails -> falls back to built-in Groq
  t = run(p => p === 'openai' ? [401, {}] : groqOK('[cool] fallback'), { brain: 'openai', connected: ['openai'] });
  out = await t.ask([{ role: 'user', text: 'hi' }]);
  assert.strictEqual(out, '[cool] fallback');
  assert.deepStrictEqual(t.calls.map(c => c.provider), ['openai', 'groq']);

  // brain set to a connector that is NOT connected -> ignored (auto)
  t = run(p => groqOK('[happy] auto'), { brain: 'openai', connected: [] });
  await t.ask([{ role: 'user', text: 'hi' }]);
  assert.deepStrictEqual(t.calls.map(c => c.provider), ['groq']);

  // errors carry provider + reason
  t = run(p => p === 'groq' ? [401, { error: { message: 'Invalid API Key' } }] : [400, { error: { message: 'API key not valid' } }]);
  try { await t.ask([{ role: 'user', text: 'x' }]); assert.fail('should throw'); } catch (e) {
    assert.strictEqual(JSON.stringify(e.fails.map(f => [f.provider, f.status, f.detail])), JSON.stringify([['groq', 401, 'Invalid API Key'], ['gemini', 400, 'API key not valid']]));
  }
  t = run(() => [401, {}]);
  try { await t.ask([{ role: 'user', text: 'x' }]); } catch (e) { assert(e.fails.every(f => f.status === 401 && !f.detail)); }

  console.log('ALL AI LOGIC TESTS PASSED');
})().catch(e => { console.error('FAIL', e); process.exit(1); });
