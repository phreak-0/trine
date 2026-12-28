// Checks the interface against a stand-in for the Android bridge (MainActivity.Bridge).
import http from 'node:http'; import fs from 'node:fs'; import assert from 'node:assert/strict'; import { createRequire } from 'node:module';
const { chromium, devices } = createRequire(import.meta.url)(process.env.PLAYWRIGHT || 'playwright'); const ui = new URL('../ui/', import.meta.url);
const srv = http.createServer((q, r) => { const n = q.url === '/' ? 'index.html' : q.url.slice(1); r.setHeader('content-type', { html: 'text/html', css: 'text/css', js: 'text/javascript', svg: 'image/svg+xml', woff: 'font/woff' }[n.split('.').pop()]); r.end(fs.readFileSync(new URL(n, ui))); }).listen(0); await new Promise(r => srv.on('listening', r));
const b = await chromium.launch(), c = await b.newContext({ ...devices['Pixel 7'], colorScheme: 'dark' }), p = await c.newPage(); const errs = []; p.on('pageerror', e => errs.push(e.message));
await p.addInitScript(() => {
  const m = new Map([['settings', '{"met":true,"name":"Alex","look":{"theme":"lagoon"}}'], ['secrets', '{"google":"k"}']]); window.opened = [];
  const b64 = s => btoa(String.fromCharCode(...new TextEncoder().encode(s)));
  window.TrineAndroid = { load: n => m.get(n) ?? null, store: (n, t) => (m.set(n, t), true), remove: n => m.delete(n), open: u => opened.push(u), save() {}, bars() {}, cancel() {}, request(id, method, url, h, body) {
    window.lastReq = { method, url, h: JSON.parse(h), body: JSON.parse(body) }; trineNet(id, 'status', '200');
    ['Salut! ', 'Cu ce te ajut', ' astăzi?'].forEach((t, i) => setTimeout(() => trineNet(id, 'data', b64('data: ' + JSON.stringify({ candidates: [{ content: { parts: [{ text: t }] } }], usageMetadata: { promptTokenCount: 9, candidatesTokenCount: 5 } }) + '\r\n\r\n')), 30 * i)); setTimeout(() => trineNet(id, 'end', ''), 150);
  } };
});
await p.goto(`http://127.0.0.1:${srv.address().port}/`); if (process.argv[2]) { await p.waitForTimeout(300); await p.screenshot({ path: process.argv[2] + '/a1-home.png' }); }
await p.fill('#input', 'salut'); await p.click('#send'); await p.waitForSelector('.msg:last-child .meta:not([hidden]) .who'); assert.equal((await p.textContent('.msg:last-child .body')).trim(), 'Salut! Cu ce te ajut astăzi?');
const r = await p.evaluate(() => lastReq); assert.match(r.url, /^https:\/\/generativelanguage\.googleapis\.com\/v1beta\/models\/gemini-3\.5-flash-lite:stream/); assert.equal(r.h['x-goog-api-key'], 'k');
await p.click('#model'); await p.waitForTimeout(350); if (process.argv[2]) await p.screenshot({ path: process.argv[2] + '/a2-switch.png' }); assert.equal(await p.evaluate(() => trineBack()), true); assert.equal(await p.evaluate(() => trineBack()), true); assert.equal(await p.evaluate(() => trineBack()), false);
await p.click('#openSide'); await p.waitForTimeout(400); await p.click('#me'); await p.click('.sheet nav [data-k=data]'); await p.click('.cards.sub [data-k=history]'); await p.click('.btn:has-text("Get my chats") >> nth=2'); assert.deepEqual(await p.evaluate(() => opened), ['https://takeout.google.com/settings/takeout/custom/my_activity']);
assert.deepEqual(errs, []); console.log('ok  Android interface: chat, stream, Back button, account links'); await b.close(); srv.close();
