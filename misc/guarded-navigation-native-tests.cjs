// Back must block events from the previous route until the new handlers are published.
// Real guarded Scala service, assembled client and native clicks; synthetic counters only.
const assert = require('node:assert/strict');
const {setTimeout: pause} = require('node:timers/promises');
assert.ok(process.env.PLAYWRIGHT_DRIVER_PATH, 'Use the repository Nix browser shell');
const {chromium, webkit} = require(process.env.PLAYWRIGHT_DRIVER_PATH);
const origin = new URL(process.env.SPOONBILL_GUARDED_NAVIGATION_ORIGIN).origin;
assert.match(origin, /^http:\/\/127\.0\.0\.1:\d+$/);
const engines = (process.env.SPOONBILL_GUARDED_NAVIGATION_ENGINES ?? 'chromium,webkit').split(',');
assert.ok(engines.length && new Set(engines).size === engines.length && engines.every(name => ['chromium', 'webkit'].includes(name)));
const rounds = Number(process.env.SPOONBILL_GUARDED_NAVIGATION_ROUNDS ?? '1');
assert.ok(Number.isInteger(rounds) && rounds >= 1 && rounds <= 5);

async function control(context, command) {
  const response = await context.request.post(`${origin}/fixture/${command}`, {timeout: 10000});
  assert.equal(response.status(), 200, command);
  const body = await response.text();
  return body === 'ready' ? null : JSON.parse(body);
}
async function until(test, message) {
  const deadline = Date.now() + 10000;
  while (!(await test())) {
    assert.ok(Date.now() < deadline, message);
    await pause(20);
  }
}

// A refused attach leaves its fresh render in the store. A tab that keeps reloading
// would exhaust all four fresh places before another visitor could load a page.
async function exerciseCapacity(browser, engine, storage) {
  const context = await browser.newContext();
  context.setDefaultTimeout(10000);
  const url = `${origin}/stage/0`;
  const errors = [];
  let loads = 0;
  try {
    await control(context, 'start?owned=capacity');
    const owner = await context.newPage();
    await owner.goto(url);
    await owner.waitForFunction(() => window.Spoonbill?.ready === true);

    const tab = await context.newPage();
    tab.on('pageerror', error => errors.push(error.message));
    tab.on('request', request => {
      if (request.isNavigationRequest() && request.frame() === tab.mainFrame()) loads++;
    });
    await tab.addInitScript(mode => {
      if (mode === 'blocked') Object.defineProperty(window, 'sessionStorage', {
        get() { throw new DOMException('Storage blocked', 'SecurityError'); },
      });
      if (mode === 'full') Storage.prototype.setItem = () => {
        throw new DOMException('Storage full', 'QuotaExceededError');
      };
      // Hold only the reload wait. Real navigation, handshake and reload frames still run.
      const schedule = window.setTimeout.bind(window);
      window.setTimeout = (callback, delay, ...args) => {
        if (!(delay >= 20000 && delay <= 30000)) return schedule(callback, delay, ...args);
        window.fixtureReload = {delay, run: () => callback(...args)};
        return 0;
      };
    }, storage);
    await tab.goto(url, {waitUntil: 'commit'});
    await tab.waitForFunction(() => window.fixtureReload !== undefined);
    const delay = await tab.evaluate(() => window.fixtureReload.delay);
    if (storage !== 'available') assert.equal(delay, 30000);
    await tab.getByText('Connection lost. Waiting to resume.', {exact: true}).waitFor();
    assert.equal(await tab.evaluate(() => window.Spoonbill.ready), false);
    const visitor = await fetch(url, {signal: AbortSignal.timeout(10000)});
    assert.equal(visitor.status, 200);
    assert.match(await visitor.text(), /render:'/);
    const expected = storage === 'available' ? 2 : 1;
    assert.equal(loads, expected, 'The blocked tab must stop requesting fresh renders');

    await owner.evaluate(() => window.Spoonbill.disconnect());
    await until(async () => (await control(context, 'status')).closed, 'The only view did not retire');
    await tab.evaluate(() => setTimeout(window.fixtureReload.run, 0));
    await tab.waitForFunction(() => window.Spoonbill?.ready === true);
    assert.equal(loads, expected + 1);
    // Discard ends the page with its socket. A refused reconnect must
    // reload without waiting on the previous tab timestamp or storage.
    await Promise.all([
      tab.waitForEvent('framenavigated', frame => frame === tab.mainFrame()),
      tab.evaluate(() => window.Spoonbill.disconnect(true)),
    ]);
    await tab.waitForFunction(() => window.Spoonbill?.ready === true);
    assert.equal(loads, expected + 2);
    assert.deepEqual(errors, []);
    console.log(JSON.stringify({engine, scenario: 'guarded-capacity', storage, delay, loads, recovered: true}));
  } finally {
    try { await control(context, 'release'); }
    finally { await context.close(); }
  }
}

async function exercise(browser, engine, scenario, round) {
  const context = await browser.newContext();
  const errors = [], sockets = [];
  let phase = 'start';
  try {
    const owned = {
      'owned-recovery': '1',
      'owned-reconstruction': 'reconstruct',
      'owned-projection': 'projected',
      'rolling-restart': 'rolling',
    }[scenario];
    const projected = owned === 'projected';
    const freshRoute = projected || owned === 'reconstruct';
    await control(context, owned ? 'start?owned=' + owned : 'start');
    const page = await context.newPage();
    page.setDefaultTimeout(10000);
    page.setDefaultNavigationTimeout(10000);
    page.on('pageerror', error => errors.push(error.message));
    page.on('websocket', socket => {
      const url = new URL(socket.url());
      const observed = {received: [], closed: false, epochs: [], path: url.pathname, render: url.searchParams.get('__spoonbill_render')};
      sockets.push(observed);
      socket.on('framereceived', event => {
        const frame = JSON.parse(Buffer.isBuffer(event.payload) ? event.payload.toString('utf8') : event.payload);
        assert.ok(observed.received.length < 100, 'Fixture frame bound exceeded');
        observed.received.push(frame[0]);
        if (frame[0] === 19) observed.epochs.push(frame[1]);
      });
      socket.on('close', () => { observed.closed = true; });
    });
    await page.goto(`${origin}/stage/0`);
    await page.waitForFunction(() => window.Spoonbill?.ready === true);
    await until(() => sockets.length === 1 && sockets[0].received.includes(21), 'The custom guarded view must become ready');
    assert.equal(await page.locator('#stage').textContent(), '0');
    if (projected) assert.equal(await page.locator('#next-clicks').textContent(), '0');
    phase = 'stage-one';
    await page.getByRole('button', {name: 'Next', exact: true}).click();
    await page.waitForFunction(() => document.querySelector('#stage')?.textContent === '1');
    await page.waitForURL(`${origin}/stage/1`);
    if (projected) assert.equal(await page.locator('#next-clicks').textContent(), '1');
    await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => resolve())));
    await control(context, 'arm');
    if (owned === 'rolling') {
      phase = 'restart';
      assert.equal(await page.locator('#next-clicks').textContent(), '1');
      const ref = await page.evaluate(() => {
        window.fixtureDocument = true;
        document.cookie = 'fixture-marker=fresh; Path=/';
        return {render: window.kfg.render, sid: window.kfg.sid, retry: window.kfg.guardRetry};
      });
      assert.equal(ref.retry, 5000, 'Cap the browser wait even with a 20-second store deadline');
      assert.match(ref.render, /^[0-9a-f-]{36}\.[1-9][0-9]*$/);
      await control(context, 'restart');
      await until(() => sockets.length >= 3 && sockets.slice(1, 3).every(s => s.received.includes(1)),
        'The browser must retry the same page while the peer sees the retiring owner');
      assert.equal(await page.evaluate(() => window.Spoonbill.ready), false);
      // This click must never reach the replacement guard, even after its baseline is published.
      await page.getByRole('button', {name: 'Next', exact: true}).click();
      phase = 'peer-recovery';
      await control(context, 'retire');
      await until(() => sockets.length === 4 && sockets[3].received.includes(21), 'The peer never became ready');
      await page.waitForFunction(() => window.Spoonbill?.ready === true);
      assert.equal(await page.evaluate(() => window.fixtureDocument), true, 'Restart reloaded the document');
      assert.equal(page.url(), origin + '/stage/1');
      assert.deepEqual(sockets.map(s => s.path), Array(4).fill('/bridge/web-socket/' + ref.sid));
      assert.deepEqual(sockets.map(s => s.render), Array(4).fill(ref.render));
      assert.deepEqual(sockets.slice(1, 3).map(s => s.received), [[1], [1]]);
      assert.deepEqual(sockets.map(s => s.epochs), [['0'], [], [], ['1']]);
      await page.getByRole('button', {name: 'Record stage', exact: true}).click();
      const {events} = await control(context, 'await-click');
      assert.equal(events.filter(e => e.kind === 'peer-resume').length, 1);
      assert.deepEqual(events.filter(e => e.kind === 'click-count').map(e => e.value), [1]);
      assert.deepEqual(events.filter(e => e.kind === 'handler').map(e => [e.renderedStage, e.currentStage]), [[1, 1]]);
      assert.deepEqual(errors, []);
      console.log(JSON.stringify({engine, scenario, round, refused: 2, recovered: true}));
      return;
    }
    if (owned) {
      async function editChild() {
        assert.equal(await page.locator('#color').textContent(), '(0,0,0)');
        await page.locator('#color').click();
        await page.waitForFunction(() => document.querySelector('#color')?.textContent === '(255,0,0)');
      }
      phase = 'owned-child-edit';
      await editChild();
      phase = scenario;
      const ref = await page.evaluate(() => {
        window.fixtureDocument = true;
        window.Spoonbill.disconnect();
        return window.kfg.render;
      });
      assert.match(ref, /^[0-9a-f-]{36}\.[1-9][0-9]*$/);
      await until(async () => sockets[0].closed && (await control(context, 'status')).closed,
        'The original connection did not retire');
      // The browser's current route differs from both the HTTP render (0)
      // and the committed root (1). Only the new handshake carries this cookie.
      if (freshRoute) await page.evaluate(() => {
        history.replaceState(null, '', '/stage/2');
        document.cookie = 'fixture-marker=fresh; Path=/';
      });
      const expectedStage = freshRoute ? 2 : 1;
      await page.evaluate(() => window.Spoonbill.connect());
      await until(() => sockets.length === 2 && sockets[1].received.includes(21), 'The recovered view never became ready');
      await page.waitForFunction(stage => window.Spoonbill.ready && document.querySelector('#stage')?.textContent === String(stage),
        expectedStage);
      assert.equal(await page.evaluate(() => window.fixtureDocument), true, 'Recovery reloaded the page');
      assert.deepEqual(sockets.map(socket => socket.render), [ref, ref]);
      assert.deepEqual(sockets.map(socket => socket.epochs), [['0'], ['1']]);
      assert.equal(page.url(), origin + '/stage/' + expectedStage);
      if (projected) assert.equal(await page.locator('#next-clicks').textContent(), '1');
      // Children belong to the newly built view.
      phase = 'recovered-child-edit';
      await editChild();
      await page.getByRole('button', {name: 'Record stage', exact: true}).click();
      const status = await control(context, 'await-click');
      const handlers = status.events.filter(event => event.kind === 'handler');
      assert.deepEqual(handlers.map(event => [event.renderedStage, event.currentStage]), [[expectedStage, expectedStage]]);
      if (freshRoute) {
        assert.deepEqual(status.events.filter(event => ['fresh-load', 'route', 'acknowledged'].includes(event.kind)), [
          {kind: 'fresh-load'}, {kind: 'route', stage: 2}, ...(projected ? [] : [{kind: 'acknowledged'}]),
        ]);
      }
      assert.deepEqual(errors, []);
      console.log(JSON.stringify({engine, scenario, round, recovered: true}));
      return;
    }
    const socket = sockets[0];
    const start = socket.received.length;
    if (scenario === 'rpc-progress') {
      phase = 'rpc-held';
      await page.getByRole('button', {name: 'Wait for browser', exact: true}).click();
      await control(context, 'await-rpc-start');
      await page.waitForFunction(() => typeof window.fixtureResolveRpc === 'function');
    }
    phase = 'back';
    await page.goBack();
    await until(async () => (await control(context, 'status')).events.some(event => event.kind === 'history-input'),
      'The server must receive the history event from Back');
    if (scenario === 'rpc-progress') {
      // A real RPC remains unresolved while Back is queued. Its normal response
      // must get through and let the guarded queue complete both operations.
      assert.equal((await control(context, 'status')).confirms, 0);
      await page.evaluate(() => window.fixtureResolveRpc());
      await control(context, 'await-rpc');
    }
    await until(async () => (await control(context, 'status')).events.some(event => event.kind === 'route'),
      'The router must see Back');
    phase = 'old-handler';
    assert.equal(await page.locator('#stage').textContent(), '1', 'Back still displays the previous route');
    await page.getByRole('button', {name: 'Record stage', exact: true}).click();
    const early = await control(context, 'status');
    assert.equal(early.renders, 0, 'The click must precede the delayed render');
    assert.equal(early.confirms, 0, 'Navigation must not complete on the state write');
    assert.equal(early.events.some(event => event.kind === 'handler'), false);

    phase = 'render-progress';
    await until(() => socket.received.slice(start).includes(24), 'Navigation must complete');
    const frames = socket.received.slice(start);
    assert.ok(frames.includes(20) && frames.indexOf(20) < frames.indexOf(24), 'The patch must precede confirmation');
    await page.waitForFunction(() => document.querySelector('#stage')?.textContent === '0');
    await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => resolve())));
    await page.getByRole('button', {name: 'Record stage', exact: true}).click();
    const completed = await control(context, 'await-click');
    const kinds = completed.events.map(event => event.kind);
    assert.equal(completed.confirms, 1);
    assert.ok(kinds.indexOf('render') < kinds.indexOf('patch'));
    assert.ok(kinds.indexOf('patch') < kinds.indexOf('confirmation'));
    assert.ok(kinds.indexOf('confirmation') < kinds.indexOf('handler'));
    assert.deepEqual(completed.events.filter(event => event.kind === 'handler'), [
      {kind: 'handler', renderedStage: 0, currentStage: 0, renders: 1, patches: 1},
    ], 'Only the click on the published route should run a handler');
    if (scenario === 'rpc-progress') assert.ok(kinds.indexOf('rpc-completed') < kinds.indexOf('route'));
    assert.equal(completed.closed, false);
    assert.equal(sockets.length, 1, 'No replacement connection may stand in for progress');
    assert.equal(socket.closed, false);
    assert.deepEqual(errors, []);
    console.log(JSON.stringify({engine, scenario, round, confirmed: true, events: completed.events}));
  } catch (error) {
    console.error(JSON.stringify({engine, scenario, round, phase, failure: error.message, sockets, status: await control(context, 'status').catch(() => null)}));
    throw error;
  } finally {
    try { await control(context, 'release'); }
    finally { await context.close(); }
  }
}
(async () => {
  for (const engine of engines) {
    const env = {...process.env};
    if (engine === 'webkit' && process.platform === 'linux') {
      assert.ok(env.SPOONBILL_PLAYWRIGHT_EGL_VENDOR);
      env.__EGL_VENDOR_LIBRARY_FILENAMES = env.SPOONBILL_PLAYWRIGHT_EGL_VENDOR;
      env.LIBGL_ALWAYS_SOFTWARE = 'true';
    }
    let browser;
    try {
      browser = await ({chromium, webkit})[engine].launch({headless: true, timeout: 15000, env});
      for (const storage of ['available', 'blocked', 'full']) await exerciseCapacity(browser, engine, storage);
      for (let round = 1; round <= rounds; round++) {
        for (const scenario of ['delayed-render', 'rpc-progress', 'owned-recovery', 'owned-reconstruction', 'owned-projection', 'rolling-restart']) {
          await exercise(browser, engine, scenario, round);
        }
      }
    } finally { if (browser) await browser.close(); }
  }
  console.log('PASS: guarded navigation blocks clicks until publication, including after a queued RPC');
})().catch(error => { console.error(error.message); process.exitCode = 1; });
