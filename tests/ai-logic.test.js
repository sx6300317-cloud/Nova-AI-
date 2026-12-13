// Run: node tests/ai-logic.test.js   (no dependencies)
const fs = require('fs'), path = require('path'), vm = require('vm'), assert = require('assert');
const html = fs.readFileSync(path.join(__dirname, '../app/src/main/assets/www/index.html'), 'utf8');
const script = html.slice(html.indexOf('<script>') + 8, html.lastIndexOf('</script>'));

// 1) the whole page script must at least parse
new vm.Script(script);

// 2) no key-looking strings anywhere in the page
assert(!/gsk_[A-Za-z0-9]{20,}|AIza[A-Za-z0-9_-]{20,}|AQ\.[A-Za-z0-9_-]{20,}/.test(html), 'key found in HTML!');

// 3) AI routing logic against a mock native bridge
const block = script.slice(script.indexOf('/* AI: keys live'), script.indexOf('let lit=0;'));
const b64 = s => Buffer.from(s, 'utf8').toString('base64');

function run(handler) {
  const calls = [];
  const ctx = {
    atob: s => Buffer.from(s, 'base64').toString('binary'),
    escape: global.escape, decodeURIComponent, JSON, Error, Promise, console,
  };
  ctx.window = ctx;   // like a browser: window === global object
  ctx.window.NovaNative = {
    call(id, provider, model, body) {
      const b = JSON.parse(body); calls.push({ provider, model, b });
      const [status, payload] = handler(provider, b);
      setImmediate(() => ctx.window.__novaDone(id, status, b64(JSON.stringify(payload))));
    }
  };
  vm.createContext(ctx);
  vm.runInContext(block + '\nthis.ask=ask;', ctx);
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

  console.log('ALL AI LOGIC TESTS PASSED');
})().catch(e => { console.error('FAIL', e); process.exit(1); });
