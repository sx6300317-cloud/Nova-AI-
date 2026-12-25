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
    escape: global.escape, decodeURIComponent, JSON, Error, Promise, console, setTimeout, clearTimeout, Date,
  };
  ctx.window = ctx;   // like a browser: window === global object
  ctx.localStorage = { getItem: k => k === 'brain' ? (opts.brain || null) : ((opts.prefs || {})[k] || null), setItem() {} };
  ctx.window.NovaNative = {
    connectorList: () => JSON.stringify(opts.connected || []),
    compatInfo: () => JSON.stringify(opts.compat || {}),
    builtinList: () => JSON.stringify(opts.builtin || (opts.connected ? [] : ['gemini', 'groq'])),
    call(id, provider, model, body) {
      const b = JSON.parse(body); calls.push({ provider, model, b });
      const [status, payload] = handler(provider, b, model);
      setImmediate(() => ctx.window.__novaDone(id, status, b64(JSON.stringify(payload))));
    }
  };
  vm.createContext(ctx);
  if (opts.shot) ctx.window.__shot = true;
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
  t = run(p => p === 'gemini' ? gemOK('[curious] a picture') : [500, {}], { builtin: ['gemini', 'groq'] });
  out = await t.ask([{ role: 'user', text: 'a' }, { role: 'assistant', text: 'b' }, { role: 'user', text: 'what is this' }], img);
  assert.strictEqual(out, '[curious] a picture');
  assert.strictEqual(t.calls[0].provider, 'gemini');
  const last = t.calls[0].b.contents.at(-1);
  assert.strictEqual(last.parts[0].inlineData.mimeType, 'image/jpeg');
  assert.strictEqual(last.parts[0].inlineData.data, 'QUJD');
  assert.strictEqual(t.calls[0].b.contents[1].role, 'model');

  // picture with no key and no offline vision model: no API-key error, no network call, a clear 'no-vision' signal
  t = run(() => [401, {}], { builtin: [], connected: [] });
  let nv = null; try { await t.ask([{ role: 'user', text: 'solve 5' }], img); } catch (e) { nv = e; }
  assert.ok(nv && nv.noVision && t.calls.every(c => c.provider === 'free'));   // only the keyless free AI was tried, never a keyed one

  // picture, online, no key: the free public AI looks at it, no model download needed
  t = run(p => p === 'free' ? groqOK('[curious] a red cube') : [500, {}], { builtin: [], connected: [] });
  out = await t.ask([{ role: 'user', text: 'what is this' }], img);
  assert.strictEqual(out, '[curious] a red cube');
  assert.strictEqual(t.calls[0].provider, 'free');
  assert.strictEqual(t.calls[0].b.messages.at(-1).content[1].image_url.url, img);

  // image, Gemini fails -> Groq vision with image_url
  t = run(p => p === 'gemini' ? [503, {}] : groqOK('[wink] ok'), { builtin: ['gemini', 'groq'] });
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
  const ctx2 = { atob, escape, decodeURIComponent, JSON, Error, Promise, setTimeout, clearTimeout, Date }; ctx2.window = ctx2;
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
  assert.deepStrictEqual(t.calls.map(c => c.provider), ['free']);   // nothing connected: the keyless free AI

  // errors carry provider + reason
  t = run(p => p === 'groq' ? [401, { error: { message: 'Invalid API Key' } }] : [400, { error: { message: 'API key not valid' } }]);
  try { await t.ask([{ role: 'user', text: 'x' }]); assert.fail('should throw'); } catch (e) {
    assert.strictEqual(JSON.stringify(e.fails.map(f => [f.provider, f.status, f.detail])), JSON.stringify([['groq', 401, 'Invalid API Key'], ['gemini', 400, 'API key not valid']]));
  }
  t = run(() => [401, {}]);
  try { await t.ask([{ role: 'user', text: 'x' }]); } catch (e) { assert(e.fails.every(f => f.status === 401 && !f.detail)); }


  // ---- key detection / cleaning: a key pasted in the wrong box is routed to the right service
  const dctx = { JSON, Error, Promise, console }; dctx.window = dctx; vm.createContext(dctx);
  vm.runInContext(block + '\nthis.detectProvider=detectProvider;this.cleanKey=cleanKey;this.parseModels=parseModels;', dctx);
  const fake = n => 'X'.repeat(n);
  assert.strictEqual(dctx.detectProvider('gsk_' + fake(40)), 'groq');
  assert.strictEqual(dctx.detectProvider('sk-ant-api03-' + fake(40)), 'anthropic');
  assert.strictEqual(dctx.detectProvider('sk-or-v1-' + fake(40)), 'openrouter');
  assert.strictEqual(dctx.detectProvider('AIza' + fake(35)), 'gemini');
  assert.strictEqual(dctx.detectProvider('AQ.' + fake(35)), 'gemini');
  assert.strictEqual(dctx.detectProvider('sk-proj-' + fake(40)), 'openai');
  assert.strictEqual(dctx.detectProvider('sk-' + fake(40)), 'openai');
  assert.strictEqual(dctx.detectProvider('something-else-123456'), '');
  assert.strictEqual(dctx.cleanKey('  GROQ_API_KEY="gsk_abc def\n123"  '), 'gsk_abcdef123');
  assert.strictEqual(dctx.cleanKey('Bearer gsk_abc'), 'gsk_abc');

  // Custom AI connector goes first when chosen and uses the saved model
  t = run(p => p === 'custom' ? groqOK('[happy] from custom') : [500, {}], { brain: 'custom', connected: ['custom'], compat: { custom: { url: 'https://api.example.com/v1', model: 'my-model' } } });
  out = await t.ask([{ role: 'user', text: 'hi' }]);
  assert.strictEqual(out, '[happy] from custom');
  assert.strictEqual(t.calls[0].provider, 'custom');
  assert.strictEqual(t.calls[0].b.model, 'my-model');


  // ---- Gemini retires models: a 404 moves on to the next model and the one that works is used
  t = run((p, b, model) => p === 'gemini' ? (model === 'gemini-3.5-flash-lite' ? [404, { error: { message: 'model not found' } }] : gemOK('[happy] second model')) : [500, {}], { builtin: ['gemini'] });
  out = await t.ask([{ role: 'user', text: 'x' }], 'data:image/jpeg;base64,QUJD');
  assert.strictEqual(out, '[happy] second model');
  assert.deepStrictEqual(t.calls.filter(c => c.provider === 'gemini').map(c => c.model), ['gemini-3.5-flash-lite', 'gemini-3.1-flash-lite']);

  // every built-in name 404s -> ask Google for the model list and use what it offers
  t = run((p, b, model) => {
    if (p === 'geminilist') return [200, { models: [
      { name: 'models/gemini-9.9-flash', supportedGenerationMethods: ['generateContent'] },
      { name: 'models/gemini-9.9-flash-preview-tts', supportedGenerationMethods: ['generateContent'] },
      { name: 'models/gemini-9.9-flash-lite', supportedGenerationMethods: ['generateContent'] }] }];
    if (p === 'gemini') return model === 'gemini-9.9-flash-lite' ? gemOK('[cool] found it') : [404, {}];
    return [500, {}];
  });
  out = await t.ask([{ role: 'user', text: 'x' }], 'data:image/jpeg;base64,QUJD');
  assert.strictEqual(out, '[cool] found it');

  // a 401 (bad key) does not try every model
  t = run(p => p === 'gemini' ? [401, { error: { message: 'bad key' } }] : [500, {}]);
  await assert.rejects(t.ask([{ role: 'user', text: 'x' }], 'data:image/jpeg;base64,QUJD'));
  assert.strictEqual(t.calls.filter(c => c.provider === 'gemini').length, 1);

  // an empty reply is reported, not silently swallowed
  t = run(p => p === 'groq' ? groqOK('') : gemOK(''));
  try { await t.ask([{ role: 'user', text: 'x' }]); assert.fail('should throw'); } catch (e) {
    assert.strictEqual(JSON.stringify(e.fails.map(f => [f.provider, f.status])), JSON.stringify([['groq', 200], ['gemini', 200]]));
  }

  // other connected AIs are used as a last backup (free providers)
  t = run(p => p === 'mistral' ? groqOK('[happy] from mistral') : [500, {}], { connected: ['mistral'], compat: { mistral: { url: 'https://api.mistral.ai/v1', model: 'mistral-small-latest' } } });
  out = await t.ask([{ role: 'user', text: 'x' }]);
  assert.strictEqual(out, '[happy] from mistral');
  assert.strictEqual(t.calls.at(-1).b.model, 'mistral-small-latest');
  assert.strictEqual(dctx.detectProvider('csk-' + fake(40)), 'cerebras');
  assert.strictEqual(dctx.detectProvider('nvapi-' + fake(40)), 'nvidia');
  assert.strictEqual(dctx.detectProvider('hf_' + fake(34)), 'huggingface');
  assert.strictEqual(dctx.detectProvider('github_pat_' + fake(40)), 'github');


  // ---- "any model": the model picked in Settings wins, and model lists from any service are understood
  t = run(p => p === 'openai' ? groqOK('[happy] custom model') : [500, {}], { brain: 'openai', connected: ['openai'], prefs: { 'model:openai': 'gpt-5-mini' } });
  out = await t.ask([{ role: 'user', text: 'hi' }]);
  assert.strictEqual(out, '[happy] custom model');
  assert.strictEqual(t.calls[0].b.model, 'gpt-5-mini');
  const pm = x => JSON.stringify(dctx.parseModels(JSON.stringify(x)));
  assert.strictEqual(pm({ data: [{ id: 'b-model' }, { id: 'a-model' }, { id: 'text-embedding-3' }] }), '["a-model","b-model"]');
  assert.strictEqual(pm([{ id: 'z' }, { id: 'y' }]), '["y","z"]');
  assert.strictEqual(pm({ models: [{ name: 'models/gemini-x-flash', supportedGenerationMethods: ['generateContent'] }, { name: 'models/embed-1', supportedGenerationMethods: ['embedContent'] }] }), '["gemini-x-flash"]');
  assert.strictEqual(pm('garbage'), '[]');

  // a built-in brain picked in Settings goes first
  t = run(p => p === 'gemini' ? gemOK('[happy] gemini first') : groqOK('[happy] groq'), { brain: 'gemini', builtin: ['gemini'] });
  out = await t.ask([{ role: 'user', text: 'hi' }]);
  assert.strictEqual(out, '[happy] gemini first');


  // free OpenRouter model is busy (429) -> another free model answers and is remembered
  const setPrefs = [];
  t = run((p, b, model) => {
    if (p === 'models') return [200, { data: [{ id: 'a/busy:free', pricing: { prompt: '0', completion: '0' } }, { id: 'meta-llama/ok:free', pricing: { prompt: '0', completion: '0' } }, { id: 'paid/x', pricing: { prompt: '1', completion: '1' } }] }];
    if (p === 'openrouter') return model === 'meta-llama/ok:free' ? groqOK('[happy] free one') : [429, { error: { message: 'Provider returned error' } }];
    return [401, {}];
  }, { brain: 'openrouter', connected: ['openrouter'], prefs: { 'model:openrouter': 'a/busy:free' } });
  out = await t.ask([{ role: 'user', text: 'hi' }]);
  assert.strictEqual(out, '[happy] free one');
  assert.strictEqual(t.calls.filter(c => c.provider === 'openrouter').at(-1).b.model, 'meta-llama/ok:free');


  // picture + OpenRouter: only picture-capable free models are tried
  t = run((p, b, model) => {
    if (p === 'models') return [200, { data: [
      { id: 'text/only:free', pricing: { prompt: '0', completion: '0' }, architecture: { input_modalities: ['text'] } },
      { id: 'vis/eyes:free', pricing: { prompt: '0', completion: '0' }, architecture: { input_modalities: ['text', 'image'] } }] }];
    if (p === 'openrouter') return model === 'vis/eyes:free' ? groqOK('[happy] I see it') : [404, { error: { message: 'no endpoints support image input' } }];
    return [401, {}];
  }, { brain: 'openrouter', connected: ['openrouter'], prefs: { 'model:openrouter': 'text/only:free' } });
  out = await t.ask([{ role: 'user', text: 'what is this' }], 'data:image/jpeg;base64,QUJD');
  assert.strictEqual(out, '[happy] I see it');

  // nobody can see the picture -> the text part is still answered, with a note for the AI
  let seen = '';
  const t2 = run((p, b) => { if (p === 'groq' && !JSON.stringify(b).includes('image_url')) { seen = JSON.stringify(b); return groqOK('[sad] cannot see'); } return [400, {}]; });
  out = await t2.ask([{ role: 'user', text: 'what is this' }], 'data:image/jpeg;base64,QUJD');
  assert.strictEqual(out, '[sad] cannot see');
  assert.ok(seen.includes('cannot see pictures'));


  // video: Gemini gets it as inline data; other AIs are told they cannot watch it
  t = run(p => p === 'gemini' ? gemOK('[happy] nice video') : groqOK('[happy] groq'));
  out = await t.ask([{ role: 'user', text: 'what is in this', media: [{ mime: 'video/mp4', data: 'QUJD' }] }]);
  assert.strictEqual(out, '[happy] nice video');
  assert.strictEqual(t.calls[0].provider, 'gemini');
  assert.strictEqual(t.calls[0].b.contents[0].parts[0].inlineData.mimeType, 'video/mp4');
  t = run(p => p === 'gemini' ? [401, {}] : groqOK('[sad] I cannot watch videos'));
  out = await t.ask([{ role: 'user', text: 'what is in this', media: [{ mime: 'video/mp4', data: 'QUJD' }] }]);
  assert.ok(out.startsWith('[sad] I cannot watch videos') && out.includes('Google AI Studio key'));
  assert.ok(JSON.stringify(t.calls.at(-1).b).includes('cannot watch or hear it'));


  // Groq: the default model is gone -> a model from the key's own list is used and remembered
  t = run((p, b, model) => {
    if (p === 'models') return [200, { data: [{ id: 'whisper-large-v3' }, { id: 'llama-3.1-8b-instant' }] }];
    if (p === 'groq') return model === 'llama-3.1-8b-instant' ? groqOK('[happy] groq works') : [404, { error: { message: 'model does not exist' } }];
    return [401, {}];
  }, { brain: 'groq', connected: ['groq'] });
  out = await t.ask([{ role: 'user', text: 'hi' }]);
  assert.strictEqual(out, '[happy] groq works');

  // Gemini: web search tool attached, sources appended; Gemma gets no tools and the system text in the message
  t = run((p, b) => p === 'gemini' ? [200, { candidates: [{ content: { parts: [{ text: '[happy] It is sunny' }] }, groundingMetadata: { groundingChunks: [{ web: { uri: 'https://x.test/a', title: 'x.test' } }] } }] }] : [401, {}],
    { brain: 'gemini', connected: ['gemini'] });
  out = await t.ask([{ role: 'user', text: 'weather today' }]);
  assert.ok(out.startsWith('[happy] It is sunny') && out.includes('Sources: x.test https://x.test/a'));
  const g0 = t.calls.find(c => c.provider === 'gemini'); assert.ok(g0.b.tools && g0.b.tools[0].google_search);
  assert.ok(t.calls.some(c => c.provider === 'websearch'));
  t = run((p, b) => p === 'gemini' ? gemOK('[happy] hi from gemma') : [401, {}], { brain: 'gemini', connected: ['gemini'], prefs: { 'model:gemini': 'gemma-3-27b-it' } });
  out = await t.ask([{ role: 'user', text: 'hello' }]);
  assert.strictEqual(out, '[happy] hi from gemma');
  assert.ok(!t.calls[0].b.tools && !t.calls[0].b.systemInstruction && JSON.stringify(t.calls[0].b.contents).includes('You are Nova'));


  // screen picture: no web search, thinking budget small, hint text added
  t = run((p, b) => p === 'gemini' ? gemOK('[happy] I see the settings page') : [401, {}], { shot: true, brain: 'gemini', connected: ['gemini'], prefs: { 'model:gemini': 'gemini-2.5-flash' } });
  out = await t.ask([{ role: 'user', text: 'what is on my screen' }], 'data:image/jpeg;base64,QUJD');
  assert.strictEqual(out, '[happy] I see the settings page');
  assert.ok(!t.calls[0].b.tools && t.calls[0].b.generationConfig.thinkingConfig.thinkingBudget === 512);
  assert.ok(JSON.stringify(t.calls[0].b.contents).includes('live screenshot'));


  // an AI that just failed goes to the back of the line on the next question
  t = run((p) => p === 'groq' ? [429, {}] : gemOK('[happy] gem'));
  await t.ask([{ role: 'user', text: 'one' }]);
  const before = t.calls.length;
  await t.ask([{ role: 'user', text: 'two' }]);
  assert.strictEqual(t.calls[before].provider, 'gemini');

  console.log('ALL AI LOGIC TESTS PASSED');
})().catch(e => { console.error('FAIL', e); process.exit(1); });
