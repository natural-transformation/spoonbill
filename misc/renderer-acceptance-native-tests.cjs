// F2: actual Scala service + real HTML5 SSR + assembled client in Chromium and WebKit.
// Each run loads the server-rendered page, checks the parsed nodes and their ids,
// performs one ordinary click, checks the first DOM patch and its effect, and then
// dispatches real events to prove that the current handlers run exactly once.
'use strict';
const assert = require('node:assert/strict');
const {readFile} = require('node:fs/promises');
const {setTimeout: pause} = require('node:timers/promises');
const {scenarios, decodeOps, sortOps} = require('./renderer-acceptance-cases.cjs');
const {checkPagePolicy} = require('./browser-page-policy.cjs');
assert.ok(process.env.PLAYWRIGHT_DRIVER_PATH, 'Use nix develop .#browser');
assert.ok(process.env.SPOONBILL_F2_ORIGIN, 'Start through scripts/test-renderer-acceptance.sh');
const {chromium, webkit} = require(process.env.PLAYWRIGHT_DRIVER_PATH);
const origin = new URL(process.env.SPOONBILL_F2_ORIGIN).origin;
assert.match(origin, /^http:\/\/127\.0\.0\.1:\d+$/);

// Selections default to the full matrix; the runner script narrows them only for its fault probe.
function selection(name, all) {
  const chosen = (process.env[name] || all.join(',')).split(',');
  for (const item of chosen) assert.ok(all.includes(item), `${name}: unknown ${item}`);
  return chosen;
}
const engines = selection('SPOONBILL_F2_ENGINES', ['chromium', 'webkit']);
const idModes = selection('SPOONBILL_F2_ID_MODES', ['plain', 'preset']);
const policies = {
  'csp': 'example', 'csp-polling': 'example', 'csp-report': 'report-only', 'csp-eval': 'eval',
  'csp-live': 'example', 'csp-live-strict': 'strict'
};
const cases = selection('SPOONBILL_F2_SCENARIOS', [
  ...Object.keys(scenarios), 'bootstrap', 'burst', 'queued', 'parasitic', 'downloads', ...Object.keys(policies)
]);
const fault = selection('SPOONBILL_F2_FAULT', ['none', 'truncate-names'])[0];

async function control(context, command, timeout = 10000) {
  const response = await context.request.post(`${origin}/fixture/${command}`, {timeout});
  assert.equal(response.status(), 200, `Control ${command} must finish within its bound`);
  return JSON.parse(await response.text());
}

// Polls the fixture until `condition` holds, within a strict 5 s wall-clock
// budget: each status request gets only the remaining time (never 0, which
// Playwright reads as no timeout), and a result arriving after the deadline is
// not accepted.
async function waitStatus(context, condition, message) {
  const deadline = Date.now() + 5000;
  for (;;) {
    const remaining = deadline - Date.now();
    assert.ok(remaining > 0, message);
    let status;
    try {
      status = await control(context, 'status', remaining);
    } catch (error) {
      assert.fail(`${message} (status request: ${String(error.message).split('\n')[0]})`);
    }
    assert.ok(Date.now() <= deadline, message);
    if (condition(status)) return status;
    await pause(Math.min(25, Math.max(0, deadline - Date.now())));
  }
}

// Lets a delivered frame's message task and one rendering opportunity pass.
async function settle(page) {
  await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => resolve())));
  await pause(150);
}

// Runs in the page: locate a described node and report what the browser parsed.
function inspect({descriptors, remember, compare}) {
  const locate = d => d.select ? document.querySelector(d.select)
    : document.querySelector(d.parent)?.childNodes[d.index] ?? null;
  if (remember) window.__f2Before = {};
  return descriptors.map(d => {
    const node = locate(d);
    if (!node) return {key: d.key, missing: true};
    if (remember) window.__f2Before[d.key] = node;
    // The minified client renames its vId property; its public registry lookup is the id authority.
    const out = {key: d.key, registered: window.Spoonbill.element(d.vId) === node};
    if (compare) out.same = window.__f2Before[d.key] === node;
    if (node.nodeType === Node.ELEMENT_NODE) {
      out.localName = node.localName;
      out.attrs = Object.fromEntries(Array.from(node.attributes, a => [a.name, a.value]));
      out.styles = Object.fromEntries((d.styleNames || []).map(n => [n, node.style.getPropertyValue(n).trim()]));
      // Engines serialize equal CSS differently (WebKit re-quotes 'x' as "x"), so the
      // intended value is serialized by the same engine on a detached probe element.
      out.canonical = Object.fromEntries(Object.entries(d.styles || {}).map(([n, value]) => {
        const probe = document.createElement('div');
        probe.style.setProperty(n, value);
        return [n, probe.style.getPropertyValue(n).trim()];
      }));
      out.text = node.textContent;
      out.children = node.childNodes.length;
    } else out.text = node.data;
    return out;
  });
}

const clip = value => { const text = String(value); return text.length > 120 ? `${text.slice(0, 120)}…(${text.length})` : text; };

function checkNodes(actual, descriptors, ids, label) {
  descriptors.forEach((d, i) => {
    const a = actual[i];
    const where = `${label} ${d.key}`;
    assert.ok(!a.missing, `${where} is missing`);
    assert.ok(a.registered, `${where} must be the client registry entry for server id ${d.vId}`);
    if (d.localName) assert.equal(a.localName, d.localName, `${where} local name ${clip(a.localName)}`);
    if (d.attrs) {
      const expected = {...d.attrs};
      if (d.styleNames) expected.style = a.attrs.style;
      // Preset ids carry the server's last id segment in `k`, emitted after styles.
      if (ids === 'preset') expected.k = d.vId.split('_').pop();
      const names = Object.keys(a.attrs).sort();
      assert.deepEqual(names, Object.keys(expected).sort(), `${where} attribute names: ${names.map(clip)}`);
      for (const [name, value] of Object.entries(expected))
        assert.equal(a.attrs[name], value, `${where} attribute ${clip(name)}`);
    }
    for (const name of Object.keys(d.styles || {})) {
      assert.notEqual(a.canonical[name], '', `${where} intended style ${name} must be valid CSS`);
      assert.equal(a.styles[name], a.canonical[name], `${where} style ${name}`);
    }
    if (d.text !== undefined) assert.equal(a.text, d.text, `${where} text`);
    if (d.children !== undefined) assert.equal(a.children, d.children, `${where} child count`);
  });
}

// `burst`: even an empty patch advances the browser revision. Its last number
// is sent after the final queued render. `queued`: each number has its own
// patch, so the last one shows when all have arrived. A click made then counts.
// In the parasitic handler case, also check every intermediate DOM update.
async function checkBurst(page, last, checkProgress) {
  let loads = 0, sockets = 0;
  page.on('load', () => loads++);
  page.on('websocket', () => sockets++);
  await page.goto(origin);
  await page.waitForFunction(() => window.Spoonbill?.ready === true);
  assert.equal(await page.textContent('#burst-count'), '0');
  const progress = checkProgress && await page.locator('#burst-count').evaluateHandle(counter => {
    const seen = [];
    new MutationObserver(() => seen.push(Number(counter.textContent)))
      .observe(counter, {childList: true, subtree: true, characterData: true});
    return seen;
  });
  await page.click('#burst');
  const shows = count => document.querySelector('#burst-count')?.textContent === String(count);
  await page.waitForFunction(shows, last, {timeout: 30000}).catch(async error => {
    const count = await page.textContent('#burst-count');
    throw new Error(`The burst stopped at ${count}, expected ${last}. ${error.message}`);
  });
  await page.click('#burst-next');
  await page.waitForFunction(shows, last + 1).catch(() => {
    throw new Error(`The click after ${last} transitions had no effect`);
  });
  if (progress) {
    const expected = Array.from({length: last + 1}, (_, i) => i + 1);
    assert.deepEqual(await progress.jsonValue(), expected, 'Every increment must reach the DOM');
  }
  assert.equal(loads, 1, 'No reload during the burst');
  assert.equal(sockets, 1, 'No reconnect during the burst');
}

async function checkDownloads(page) {
  await page.goto(origin);
  await page.waitForFunction(() => window.Spoonbill?.ready === true);
  for (const name of ['sized', 'unsized']) {
    const started = page.waitForEvent('download').catch(error => {
      throw new Error(`${name} download did not start. ${error.message}`);
    });
    const [download] = await Promise.all([started, page.click('#' + name)]);
    assert.equal(download.suggestedFilename(), name + '.bin');
    // The event announces a download before its last bytes arrive.
    const path = await Promise.race([
      download.path(),
      pause(10000, null, {ref: false}).then(() => assert.fail(`${name} download did not finish`))
    ]);
    assert.deepEqual(await readFile(path), Buffer.from([0, 1, 2, 13, 10, 255]));
  }
}

async function checkBootstrap(page, ids) {
  const scripts = [], sockets = [], bridge = [];
  page.on('request', request => {
    const path = new URL(request.url()).pathname;
    if (request.resourceType() === 'script') scripts.push(path);
    if (path.includes('/bridge/')) bridge.push(path);
  });
  page.on('websocket', socket => sockets.push(new URL(socket.url()).pathname));
  const response = await page.goto(origin + '/a&b/');
  assert.equal(response.status(), 200);
  await page.waitForFunction(() => window.Spoonbill?.ready === true);
  assert.equal(await page.evaluate(() => window.kfg.r), '/a&b/');
  await page.click('#submit');
  await page.waitForFunction(() => document.querySelector('#stage').textContent === '2');
  await page.click('#advance');
  await page.waitForFunction(() => document.querySelector('#stage').textContent === '1');
  assert.deepEqual(scripts, ['/a&b/static/spoonbill-client.min.js']);
  assert.equal(sockets.length, 1);
  assert.match(sockets[0], /^\/a&b\/bridge\/web-socket\/[^/]+$/);
  assert.ok(bridge.every(path => path.startsWith('/a&b/bridge/')));

  // Use the client's own decoder and the browser's parser, including raw text.
  await page.evaluate(() => window.Spoonbill.disconnect());
  await page.locator('#notice').waitFor();
  assert.equal(await page.locator('#notice').getAttribute('k'), ids === 'preset' ? '1' : null);
  const data = `<b>It's "A&B"</b>\\path`;
  assert.equal(await page.locator('#message').textContent(), data + '\n&lt; &amp; &#039;\u2028next\u2029line');
  assert.equal(await page.locator('#message').getAttribute('title'), data);
  assert.equal(await page.locator('#raw').textContent(), data);
  assert.equal(await page.locator('#decoded').textContent(), data);
  assert.equal(await page.locator('#decoded').inputValue(), data);
  assert.equal(await page.locator('#plain').textContent(), "Can't reconnect");
  assert.equal(await page.locator('#literal').textContent(), "Can\\'t reconnect");
  const colour = scope => page.locator(`#${scope} > span`).evaluate(span => getComputedStyle(span).color);
  const styled = 'rgb(9, 81, 137)';
  for (const scope of ['normal', 'panel', 'sibling', 'upper', 'svg', 'single'])
    assert.equal(await colour(scope), styled, `CSS selector in ${scope}`);
  assert.notEqual(await colour('double'), styled, 'Remove the extra backslash once used for JavaScript');
  // Known limitation: the widget decoder still interprets literal &lt; in CSS strings.
  assert.equal(await page.locator('#entity > span').getAttribute('data-k'), '&lt;');
  assert.notEqual(await colour('entity'), styled);
}

async function checkApplicationScripts(page, mode, updated) {
  // The parser finishes the initial pair before load. The live inline script
  // is inserted synchronously before the client requests the new file.
  if (updated) await page.waitForFunction(() => window.__f2Runs.includes('live-file'));
  const actual = await page.evaluate(() => {
    const scripts = [...document.querySelectorAll('body script')];
    return {
      scripts: scripts.map(script => script.getAttribute('src') ?? script.textContent),
      hasNonce: scripts.some(script => script.hasAttribute('nonce') || script.nonce),
      runs: window.__f2Runs
    };
  });
  const scripts = ["window.__f2Runs.push('initial-inline')", '/static/f2-initial.js'];
  const runs = mode === 'example' ? ['initial-file'] : [];
  if (updated) {
    scripts.push("window.__f2Runs.push('live-inline')", '/static/f2-live.js');
    if (mode === 'strict') runs.push('live-inline');
    runs.push('live-file');
  }
  assert.deepEqual(actual, {scripts, hasNonce: false, runs});
}

async function checkPolicy(page, scenario) {
  const mode = policies[scenario];
  const polling = scenario === 'csp-polling';
  const live = scenario.startsWith('csp-live');
  let sockets = 0, polls = 0, posts = 0, loads = 0;
  // The first poll can signal ready before a later LISTEN_EVENT frame
  // installs the click handler. Observe the actual registration on each load.
  await page.addInitScript(() => {
    window.__f2Runs = [];
    const add = document.addEventListener;
    document.addEventListener = function (...args) {
      add.apply(this, args);
      if (args[0] === 'click') {
        window.__f2Listening = true;
        delete document.addEventListener;
      }
    };
  });
  page.on('load', () => loads++);
  page.on('websocket', () => sockets++);
  page.on('request', request => {
    const path = new URL(request.url()).pathname;
    if (/^\/bridge\/long-polling\/[^/]+\/subscribe$/.test(path)) polls++;
    if (/^\/bridge\/long-polling\/[^/]+\/publish$/.test(path)) posts++;
  });

  async function checkDocument(response) {
    const {html} = await checkPagePolicy(response, mode, false, live ? 2 : 1);
    await page.waitForFunction(() => window.Spoonbill?.ready === true && window.__f2Listening === true);
    assert.equal(await page.evaluate(() => window.kfg.wsr === true), !polling,
      'CSP pages must advertise WebSocket resume only when WebSockets are enabled');
    if (live) return checkApplicationScripts(page, mode, false);
    assert.ok(/<script\b[^>]*>window\.__f2Marker=true<\/script>/.test(html), 'Missing application marker');
    assert.equal(await page.evaluate(() => window.__f2Marker === true), mode === 'report-only');
  }

  await checkDocument(await page.goto(origin));
  await page.click('#advance');
  await waitStatus(page.context(), status => status.advance === 1, 'The advance handler must run');
  await page.waitForFunction(() => document.querySelector('#stage').textContent === '1');
  assert.equal(sockets, polling ? 0 : 1);
  assert.equal(polls > 0, polling);
  assert.equal(posts > 0, polling);
  if (live) {
    await checkApplicationScripts(page, mode, true);
    assert.equal(loads, 1, 'The same document must receive the live update');
    return;
  }

  await page.click('#eval');
  const status = await waitStatus(page.context(), s => s.evals.length > 0, 'evalJs must return promptly');
  assert.deepEqual(status.evals, [mode === 'example' ? 'failed' : '42']);
  // The shared response check rejects reuse, including on a reload with the same device cookie.
  await checkDocument(await page.reload());
}

async function exercise(browser, engine, scenario, ids) {
  const context = await browser.newContext();
  const errors = [], frames = [], sockets = [];
  let phase = 'start';
  try {
    const bursts = {burst: 10001, queued: 300, parasitic: 300};
    const storage = bursts[scenario] || scenario === 'downloads' ? '?owned=1' : '';
    const run = await control(context, `start/${scenario}/${ids}/${fault}${storage}`);
    assert.equal(run.witnessesCollide, true);
    const page = await context.newPage();
    page.setDefaultTimeout(10000);
    page.setDefaultNavigationTimeout(10000);
    page.on('pageerror', error => errors.push(`pageerror ${clip(error.message)}`));
    if (scenario === 'bootstrap' || scenario === 'downloads' || bursts[scenario] || policies[scenario]) {
      phase = scenario;
      if (scenario === 'bootstrap') await checkBootstrap(page, ids);
      else if (scenario === 'downloads') await checkDownloads(page);
      else if (bursts[scenario]) await checkBurst(page, bursts[scenario], scenario === 'parasitic');
      else await checkPolicy(page, scenario);
      assert.deepEqual(errors, []);
      console.log(JSON.stringify({engine, scenario, ids, result: 'pass'}));
      return;
    }
    const spec = scenarios[scenario](run.names);
    page.on('console', message => { if (message.type() === 'error') errors.push(`console ${clip(message.text())}`); });
    page.on('websocket', socket => {
      sockets.push(socket);
      socket.on('framereceived', event => {
        const text = Buffer.isBuffer(event.payload) ? event.payload.toString('utf8') : event.payload;
        if (/^@\d+$/.test(text)) return; // Resume synchronization, not a UI procedure.
        const numbered = /^\d+:\d+:(\[[\s\S]*)$/.exec(text);
        assert.ok(numbered || text === '[1]', 'UI frames must be numbered, except an initial reload');
        frames.push(JSON.parse(numbered ? numbered[1] : text));
      });
    });

    phase = 'ssr';
    const response = await page.goto(origin);
    assert.equal(response.status(), 200);
    const html = await response.text();
    assert.match(html, /wsr:true/, 'The unguarded page advertises WebSocket resume');
    const doctype = '<!DOCTYPE html>\n';
    assert.ok(html.startsWith(ids === "preset" ? `${doctype}<html k="1">` : `${doctype}<html>`), "Actual HTML5 response");
    assert.ok(!/>\s+</.test(html.slice(doctype.length)), 'SSR is not pretty-printed');
    assert.ok(!/\son[a-z]+\s*=\s*["']/i.test(html), 'No serialized event-handler attribute');
    assert.ok(!html.includes('<img') && !html.includes('<script>window.__f2'), 'Markup-bearing data stays data');
    for (const fragment of spec.rawIncludes || []) assert.ok(html.includes(fragment), `SSR contains ${clip(fragment)}`);
    await page.waitForFunction(() => window.Spoonbill?.ready === true);
    assert.equal(sockets.length, 1);

    phase = 'parsed';
    checkNodes(await page.evaluate(inspect, {descriptors: spec.before, remember: true}), spec.before, ids, 'parsed');
    for (const selector of spec.absentBefore || [])
      assert.equal(await page.locator(selector).count(), 0, `${selector} absent before the patch`);

    phase = 'first-patch';
    const mark = frames.length;
    await page.click('#advance');
    await waitStatus(context, status => status.advance === 1, 'The advance handler must run');
    await page.waitForFunction(spec.sentinel);
    await settle(page);
    const patches = frames.slice(mark).filter(frame => frame[0] === 4);
    assert.equal(patches.length, 1, 'One ordinary event produces exactly one DOM patch frame');

    phase = 'patched-dom';
    const after = await page.evaluate(inspect, {descriptors: spec.after, compare: true});
    checkNodes(after, spec.after, ids, 'patched');
    for (const selector of spec.absentAfter || [])
      assert.equal(await page.locator(selector).count(), 0, `${selector} absent after the patch`);
    after.forEach((a, i) => {
      const key = spec.after[i].key;
      if (spec.retained.includes(key)) assert.equal(a.same, true, `${key} keeps its DOM identity`);
      if (spec.replaced.includes(key)) assert.equal(a.same, false, `${key} is a new node`);
    });

    phase = 'patch-ops';
    // Exact operations, compared as a multiset of decoded operations.
    assert.deepEqual(sortOps(decodeOps(patches[0])), sortOps(spec.ops), 'First patch targets the parsed nodes');

    phase = 'events';
    // An element without a handler must not reach any handler, even through misaddressing.
    await page.click(spec.inert);
    for (const action of spec.actions || []) await action(page);
    await settle(page);
    let status = await control(context, 'status');
    assert.deepEqual([status.advance, status.previous, status.current, status.component], [1, 0, 0, 0]);
    await page.click('#current');
    await waitStatus(context, s => s.current === 1, 'The current handler must run');
    if (scenario === 'first-patch') {
      await page.click('#fp-component-button');
      await waitStatus(context, s => s.component === 1, 'The component handler must run');
    }
    await settle(page);
    status = await control(context, 'status');
    assert.deepEqual([status.advance, status.previous, status.current, status.component],
      [1, 0, 1, scenario === 'first-patch' ? 1 : 0], 'Each current handler runs exactly once; the replaced one never');
    assert.equal(await page.evaluate(() => window.__f2Injected), undefined, 'No injected handler ran');
    const handlerAttributes = await page.evaluate(() => Array.from(document.querySelectorAll('*'))
      .flatMap(element => Array.from(element.attributes, a => a.name)).filter(name => /^on/i.test(name)));
    assert.deepEqual(handlerAttributes, [], 'No event-handler attribute exists');
    assert.equal(sockets.length, 1, 'No reconnect may stand in for the patch');
    assert.deepEqual(errors, []);
    console.log(JSON.stringify({engine, scenario, ids, fault, parsed: spec.before.length,
      patchOps: spec.ops.length, checked: spec.after.length, retained: spec.retained.length, result: 'pass'}));
  } catch (error) {
    error.f2 = {phase, errors};
    throw error;
  } finally {
    await context.close();
  }
}

// Strict expected failures: a defect this suite discovered and has not fixed.
// The run must fail exactly as recorded; a changed or vanished failure fails the
// suite, so a fix has to promote the case to an ordinary passing one.
// Currently none. `first-patch/preset` was one until the client's registerRoot
// kept its preset-id counter numeric (see redesign-client-tests.mjs); it now
// runs as an ordinary case.
const knownDefects = {};

async function attempt(browser, engine, scenario, ids) {
  const known = fault === 'none' ? knownDefects[`${scenario}/${ids}`] : undefined;
  try {
    await exercise(browser, engine, scenario, ids);
  } catch (error) {
    const {phase = 'setup', errors = []} = error.f2 || {};
    if (known && phase === known.phase && error.message === known.failure && errors.length === 0) {
      console.log(JSON.stringify({engine, scenario, ids, fault, phase, result: 'known-defect', failure: known.failure}));
      return;
    }
    // Synthetic data only; messages are clipped and never include cookies.
    console.error(JSON.stringify({engine, scenario, ids, fault, phase, failure: clip(error.message), errors}));
    throw error;
  }
  if (known) throw new Error(`Known defect ${scenario}/${ids} no longer reproduces; make it an ordinary case`);
}

(async () => {
  const types = {chromium, webkit};
  for (const engine of engines) {
    const env = {...process.env};
    if (engine === 'webkit' && process.platform === 'linux') {
      assert.ok(env.SPOONBILL_PLAYWRIGHT_EGL_VENDOR);
      env.__EGL_VENDOR_LIBRARY_FILENAMES = env.SPOONBILL_PLAYWRIGHT_EGL_VENDOR;
      env.LIBGL_ALWAYS_SOFTWARE = 'true';
    }
    let browser;
    try {
      browser = await types[engine].launch({headless: true, env, timeout: 15000});
      console.log(JSON.stringify({engine, version: browser.version()}));
      for (const ids of idModes) for (const scenario of cases) await attempt(browser, engine, scenario, ids);
    } finally { if (browser) await browser.close(); }
  }
  console.log(`PASS: F2 real-service renderer acceptance (${engines.join(', ')}; ${idModes.join(', ')} ids; ${cases.length} cases)`);
})().catch(error => { console.error(clip(error.message)); process.exitCode = 1; });
