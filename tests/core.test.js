const t = require('node:test'), a = require('node:assert/strict'), C = require('../ui/core.js');
const S = { balance: .5, memory: { on: true, limit: 200 }, local: { on: true, url: 'http://localhost:11434/v1' }, custom: {}, models: { local: { best: 'llama' } }, preferPlan: true, plans: {}, instructions: '' };
const all = C.engines(S, { anthropic: 'k', openai: 'k', google: 'k' }, []);
const top = (q, o = {}) => { const c = C.classify(q, o); return C.rank(all, c, { S, ...o })[0]; };

t('easy prompts go to fast models, hard ones to the best', () => {
  a.equal(top('what is the capital of Peru?').tier, 'fast');
  a.equal(top('salut, ce mai faci?').tier, 'fast');
  const hard = top('Refactor this complete Rust architecture and debug the borrow checker error in my async function, detailed');
  a.equal(hard.tier, 'best'); a.equal(C.classify('scrie o funcție în python').task, 'code');
  a.equal(C.classify('tradu asta in english').task, 'translate');
  a.equal(C.classify('fix it', { last: { task: 'code', difficulty: .7 } }).task, 'code');
  a.equal(C.classify('mersi', { last: { task: 'code', difficulty: .7 } }).task, 'quick');
});
t('a provider at its limit is skipped', () => {
  const first = top('write python code'); 
  a.notEqual(top('write python code', { resting: { [first.provider]: Date.now() + 1e5 } }).provider, first.provider);
});
t('measured speed changes the choice', () => {
  const speed = {}; for (const e of all) speed[`${e.id}:${e.model}`] = { first: 20, rate: 5 };
  speed['openai/fast:' + all.find(e => e.id === 'openai/fast').model] = { first: .2, rate: 300 };
  a.equal(top('hello there', { speed }).id, 'openai/fast');
});
t('your plan is preferred when switched on', () => {
  const s2 = { ...S, plans: { 'claude-cli': true } }, l = C.engines(s2, { anthropic: 'k' }, ['claude']);
  a.equal(C.rank(l, C.classify('write python code'), { S: s2 })[0].kind, 'cli');
});
const long = n => ({ messages: Array.from({ length: n }, (_, i) => ({ role: i % 2 ? 'assistant' : 'user', text: `m${i} ` + 'word '.repeat(40), by: i % 2 ? 'Claude' : undefined })) });
t('shared memory sends notes plus recent messages only', async () => {
  const chat = long(20); let seen = '';
  chat.memory = await C.compact(chat, 300, async c => { seen += c.messages[0].text; return 'NOTES'; });
  a.ok(chat.memory.upto > 10 && chat.messages[chat.memory.upto].role === 'user');
  for (let i = 0; i < chat.memory.upto; i++) a.ok(seen.includes(`m${i} `), 'message ' + i + ' reached the notes');
  const ctx = C.buildContext(chat, S);
  a.ok(ctx.memory.includes('NOTES')); a.equal(ctx.messages[0].role, 'user');
  a.equal(ctx.messages.length, 20 - chat.memory.upto); a.ok(ctx.sent < ctx.full / 2, `${ctx.sent}/${ctx.full}`);
  a.equal(C.cutPoint(long(2), 1000), 0);
});
t('notes made on the device keep facts and cost nothing', async () => {
  const chat = { messages: [] }; const add = (u, x) => chat.messages.push({ role: 'user', text: u }, { role: 'assistant', text: x, by: 'Claude' });
  add('I want to build a garden robot. My budget is 60 euro.', 'Two wheels are enough. Use an ESP32 board because it has Wi-Fi.');
  for (let i = 0; i < 9; i++) add('ok thanks', 'You are welcome. ' + 'This is ordinary filler text about nothing in particular. '.repeat(20));
  const m = await C.compact(chat, 300); a.ok(m.local && /60 euro/.test(m.text) && /ESP32/.test(m.text), m.text); a.ok(C.est(m.text) < 450);
});
t('earlier chats are recalled only when related', () => {
  const L = new C.Library(); const chat = (id, title, u, x, by) => ({ id, title, messages: [{ role: 'user', text: u }, { role: 'assistant', text: x, by }] });
  L.add(chat('aaaaaa', 'Trip', 'Plan three days in Lisbon', 'Start in Alfama and take tram 28.', 'ChatGPT')); L.add(chat('bbbbbb', 'Bike', 'My chain slips on the bike', 'Check the cassette wear.', 'Claude'));
  for (let i = 0; i < 30; i++) L.add(chat('cccc' + (10 + i), 'Other ' + i, `Topic number${i} question about cooking`, `Boil water for recipe${i}.`, 'Gemini'));
  const f = L.find('how many days did we say for Lisbon?'); a.equal(f[0]?.by, 'ChatGPT'); a.ok(f[0].text.includes('Alfama'));
  a.deepEqual(L.find('write a python function that sorts numbers'), []); a.deepEqual(L.find('hello'), []);
  L.drop('aaaaaa'); a.ok(!L.find('days in Lisbon plan').some(x => x.chat === 'aaaaaa'));
});
t('the phone link cannot be read, changed or guessed', async () => {
  const code = C.newCode(), s = await C.seal(code, { x: 'secret' }, 'q'); a.ok(/^([A-Z2-9]{4}-){3}[A-Z2-9]{4}$/.test(code));
  a.deepEqual(await C.unseal(code.toLowerCase(), s, 'q'), { x: 'secret' }); await a.rejects(C.unseal(C.newCode(), s, 'q')); await a.rejects(C.unseal(code, s, 'r:1:0'));
});
t('context never has two turns of the same role in a row', () => {
  const m = C.usable({ messages: [{ role: 'assistant', text: 'x' }, { role: 'user', text: 'a' }, { role: 'assistant', text: 'e', error: 1 }, { role: 'user', text: 'b' }] });
  a.deepEqual(m.map(x => [x.role, x.text]), [['user', 'a\n\nb']]);
});
t('events from each provider are read', () => {
  a.equal(C.parseEvent('anthropic', { type: 'content_block_delta', delta: { type: 'text_delta', text: 'hi' } }).delta, 'hi');
  a.equal(C.parseEvent('google', { candidates: [{ content: { parts: [{ text: 'th', thought: true }, { text: 'hi' }] } }] }).delta, 'hi');
  a.equal(C.parseEvent('openai', { choices: [{ delta: { content: 'hi' } }] }).delta, 'hi');
  a.equal(C.toError('X', 400, '{"error":{"message":"Your credit balance is too low"}}').kind, 'limit');
  a.equal(C.toError('X', 401, '').kind, 'auth');
});
t('newest models are picked', () => {
  a.deepEqual(C.pickTiers('openai', ['gpt-6-luna', 'gpt-5.6-luna', 'gpt-6-astra', 'gpt-6.2-astra', 'gpt-6.1-terra']), { fast: 'gpt-6-luna', best: 'gpt-6.2-astra' });
  a.deepEqual(C.pickTiers('anthropic', ['claude-haiku-4-5-20251001', 'claude-haiku-5-5', 'claude-opus-5-6', 'claude-opus-4-20250514']), { fast: 'claude-haiku-5-5', best: 'claude-opus-5-6' });
  a.deepEqual(C.pickTiers('google', ['gemini-3.5-flash-lite', 'gemini-3.8-flash', 'gemini-4-argon']), { fast: 'gemini-3.5-flash-lite', best: 'gemini-3.8-flash' });
});
t('exports are recognised', () => {
  const g = C.importJson([{ id: '1', title: 'T', current_node: 'c', mapping: { a: { parent: null }, b: { parent: 'a', message: { author: { role: 'user' }, content: { content_type: 'text', parts: ['q'] } } }, x: { parent: 'b', message: { author: { role: 'assistant' }, content: { content_type: 'text', parts: ['old'] } } }, c: { parent: 'b', message: { author: { role: 'assistant' }, content: { content_type: 'text', parts: ['new'] } } } } }]);
  a.deepEqual(g.chats[0].messages.map(m => m.text), ['q', 'new']);
  const c = C.importJson([{ uuid: 'u', name: 'N', updated_at: '2026-01-01', chat_messages: [{ sender: 'human', text: 'q' }, { sender: 'assistant', content: [{ type: 'text', text: 'r' }] }] }]);
  a.deepEqual(c.chats[0].messages.map(m => m.text), ['q', 'r']);
});
t('markdown is safe and correct', () => {
  const h = C.markdown('<img src=x onerror=alert(1)> [x](javascript:alert(1)) **b** `a<b`');
  a.ok(!/<img|href="javascript/.test(h)); a.ok(h.includes('<strong>b</strong>') && h.includes('<code>a&lt;b</code>'));
  a.ok(C.markdown('| a | b |\n|---|---|\n| 1 | 2 |').includes('<td>2</td>'));
  a.equal((C.markdown('1. a\n   - b\n   - c\n2. d').match(/<li>/g) || []).length, 4);
  a.ok(C.markdown('```js\nconst x = "<b>"\n```').includes('&lt;b&gt;'));
  a.ok(!C.inline('[a](https://x.com/"onclick="y)').includes('"onclick'));
  C.markdown('```\nunclosed'); C.markdown('- \n-'); 
});

t('all code gets a box', () => {
  const { markdown } = C;
  const list = markdown('1. Do this:\n\n   ```bash\n   npm i\n   ```\n2. Then');
  a.match(list, /^<ol><li>Do this:<figure class="code">[\s\S]*npm i<\/code><\/pre><\/figure><\/li><li>Then<\/li><\/ol>$/);
  a.match(markdown('Run:\n\n    npm start\n\n    npm test\n\nDone'), /<figure class="code">[\s\S]*npm start\n\nnpm test<\/code>[\s\S]*<p>Done/);
  a.match(markdown('```\n<b>\n```'), /<span>Code<\/span>[\s\S]*&lt;b&gt;/);
  a.doesNotMatch(markdown('- one\n    - two\n\nplain'), /figure/);
});

t('skills: every usual way to write an install command', () => {
  const f = (s, repo, more = {}) => { const r = C.skillCommand(s); a.ok(r, s); a.deepEqual(r, { repo, ref: 'HEAD', path: '', names: [], ...more }, s); };
  f('npx skills add anthropics/skills --skill frontend-design', 'anthropics/skills', { names: ['frontend-design'] }); f('$ npx -y skills@latest add obra/superpowers -s brainstorming writing-plans', 'obra/superpowers', { names: ['brainstorming', 'writing-plans'] });
  f('npx skills add https://github.com/heydamir/unslop', 'heydamir/unslop'); f('git clone https://github.com/morluto/rea.git ~/.claude/skills/rea', 'morluto/rea'); f('/plugin marketplace add obra/superpowers', 'obra/superpowers'); f('vercel-labs/agent-skills@web-design-guidelines', 'vercel-labs/agent-skills', { names: ['web-design-guidelines'] });
  f('https://github.com/anthropics/skills/tree/main/skills/mcp-builder', 'anthropics/skills', { ref: 'main', path: 'skills/mcp-builder' }); f('https://github.com/a/b/blob/main/x/SKILL.md', 'a/b', { ref: 'main', path: 'x' });
  for (const bad of ['', 'hello', 'rm -rf /', 'npx skills add']) a.equal(C.skillCommand(bad), null, bad);
  a.deepEqual(C.skillHead('---\nname: my-skill\ndescription: >\n  Does one\n  thing\nother: x\n---\nText'), { name: 'my-skill', about: 'Does one thing' }); a.match(C.skillHead(require('../ui/skills.js').BUILTIN[0].text).about, /^Reverse engineer/);
});
t('skills: found, pinned, copies left out', async () => {
  const sha = 'a'.repeat(40), get = async u => /commits/.test(u) ? sha : JSON.stringify({ tree: ['.cursor/skills/one/SKILL.md', 'skills/one/SKILL.md', 'skills/two/SKILL.md', 'readme.md'].map(path => ({ type: 'blob', path })) });
  const l = await C.findSkills({ repo: 'a/b', ref: 'HEAD', path: '', names: [] }, get); a.deepEqual(l.map(x => x.dir), ['skills/one', 'skills/two']); a.equal(l[0].base, `https://raw.githubusercontent.com/a/b/${sha}/skills/one/`);
  await a.rejects(C.findSkills({ repo: 'a/b', ref: 'HEAD', path: '', names: ['three'] }, get), /no skill called three/);
});
t('computer: the plan is checked', () => {
  const p = C.pcPlan('Sure!\n```json\n{"say":"Open","do":[["click",640,360],["type","Hi\\n"],["key","Ctrl + S"],["scroll",0,720,3]]}\n```', 1280, 720);
  a.deepEqual(p.steps.map(s => s.act), ['click SCREEN 0.50000 0.50000 left 1', 'type SCREEN\nHi\n', 'key SCREEN ctrl+s', 'scroll SCREEN 0.00000 1.00000 3']);
  a.ok(C.pcPlan('{"do":[["click",5000,1],["type","x"]]}', 1280, 720).steps[0].bad); a.equal(C.pcPlan('{"do":[["click",5000,1],["type","x"]]}', 1280, 720).steps.length, 1);
  a.ok(C.pcPlan('{"do":[["run","rm -rf ~"]]}', 10, 10).steps[0].bad); a.ok(C.pcPlan('{"do":[["open","file:///etc/passwd"]]}', 10, 10).steps[0].bad); a.equal(C.pcPlan('no idea', 10, 10), null);
});
t('computer: a task from start to end', async () => {
  const did = [], said = [], answers = ['{"say":"Look","do":[["files","Downloads"]]}', 'hm', '{"say":"Send","do":[["ask","Send a.pdf?"],["send","Downloads/a.pdf"]]}', '{"say":"Now","do":[["send","Downloads/a.pdf"],["key","enter"]]}', '{"say":"","do":[["done","Sent."]]}'], texts = [];
  const pc = { look: async () => ({ img: 'x', w: 100, h: 100 }), think: async (t, i, d) => { texts.push([t, d]); return answers.shift(); }, act: async s => did.push(s), open: async () => {}, files: async () => 'a.pdf', send: async f => did.push('send ' + f), ask: async q => (did.push('ask ' + q), true), say: s => said.push(s) };
  a.equal(await C.pcTask('Send me the pdf', pc, { sleep: async () => {} }), 'Sent.'); a.deepEqual(did, ['ask Send a.pdf?', 'send Downloads/a.pdf', 'key SCREEN enter']); a.match(texts[1][0], /a\.pdf/); a.match(texts[2][1], /not one JSON/); a.match(texts[3][1], /answered YES/); a.deepEqual(said, ['Look', 'Send', 'Now']);
  { // the desktop says that the focus went to another screen
    const seen = [], dots = [new Uint8Array(576), new Uint8Array(576)], say = ['{"say":"a","do":[["click",1,1]]}', '{"say":"","do":[["done","x"]]}']; let k = 0;
    await C.pcTask('x', { look: async () => ({ w: 10, h: 10, img: '', n: k++ ? 1 : 0, all: dots }), peek: async () => dots, act: async () => {}, say() {}, screen: async () => {}, think: async t => (seen.push(t), say.shift()) }, { sleep: async () => {} }); a.match(seen[1], /You are on screen 2 now, because a window opened there/);
  }
  const stop = new AbortController(); answers.push('{"do":[["click",1,1]]}'); pc.act = async () => stop.abort(); await a.rejects(C.pcTask('x', pc, { signal: stop.signal, sleep: async () => {} }), { name: 'AbortError' });
});


t('knows when the user means a device', () => {
  const at = x => { const r = C.deviceIntent(x); return r && r.at + (r.bare ? ' bare' : ''); };
  for (const [x, y] of [['open Spotify on my PC', 'pc'], ['Can you turn the volume down on my computer?', 'pc'], ['control my PC', 'pc bare'], ['on the phone, control my pc', 'pc bare'], ['Control my PC and open the browser', 'pc'], ['On my computer, open the newest download', 'pc'], ['open YouTube on the phone and play lo-fi', 'phone'], ['show me my phone', 'phone bare'], ['show my pc screen', 'pc bare'], ['use my phone to text Ana hi', 'phone'],
    ['deschide YouTube pe telefon', 'phone'], ['Poți să deschizi Chrome pe calculatorul meu?', 'pc'], ['controlează pc-ul', 'pc bare'], ['pe telefon, dă drumul la muzică', 'phone'], ['arată-mi telefonul', 'phone bare'],
    ['how do I open a port on my pc?', null], ['write a story about my phone', null], ['why is my computer slow', null], ['what is the best phone', null], ['find out why Chrome is slow on my pc', null], ['use my phone as a hotspot', null], ['open the discussion with a joke', null], ['fix this code', null], ['the phone rang', null]]) a.equal(at(x), y, x);
  a.ok(C.deviceNamed('is there space left on my laptop')); a.ok(!C.deviceNamed('explain microphones and pcb layouts'));
});
t('reads the block that starts a task', () => {
  a.deepEqual(C.controlBlock('```control\nphone\nOpen YouTube\nand play lo-fi\n```'), { at: 'phone', task: 'Open YouTube\nand play lo-fi' }); a.equal(C.controlBlock('Use ```js\nphone\n```'), null); a.equal(C.controlBlock('```control\nfridge\nopen\n```'), null);
  a.equal(C.withoutBlock('Sure.\n```control\npc\nx'), 'Sure.'); a.equal(C.withoutBlock('Sure.\n```con'), 'Sure.'); a.equal(C.withoutBlock('Code:\n```js'), 'Code:\n```js'); a.equal(C.withoutBlock('```js\nx\n```', true), '```js\nx\n```'); a.match(C.controlRule(['pc', 'phone'], true), /pc or phone/);
});
