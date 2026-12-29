// node requests.cjs [engine]: how many requests does one download make? The page starts it exactly as spoonbill.js does, the answer has the headers of the Spoonbill route.
const playwright = require(process.env.PLAYWRIGHT_DRIVER_PATH), http = require('http');
const types = ['application/octet-stream', 'text/csv', 'application/pdf', 'image/png', 'video/mp4', 'application/zip', 'text/html'], body = Buffer.alloc(300000, 65);
(async () => {
  setTimeout(() => { console.log((process.argv[2] || 'all') + ': over the limit of 50 s, seen so far ' + JSON.stringify(seen)); process.exit(1); }, 50000);
  const seen = {};
  const server = http.createServer((q, r) => {
    const m = /^\/bridge\/(\w+)\/file\/(\d+)\//.exec(q.url);
    if (!m) { r.setHeader('content-type', 'text/html'); return r.end('<body>page</body>'); }
    const key = m[1] + '/' + m[2]; (seen[key] ||= []).push(q.method + (q.headers.range ? ' ' + q.headers.range : ''));
    r.writeHead(200, { 'content-type': types[m[2]], 'accept-ranges': 'none', ...(q.url.includes('sized') ? { 'content-length': body.length } : {}) });
    if (q.method === 'HEAD') return r.end(); r.write(body.subarray(0, 100000)); setTimeout(() => r.end(body.subarray(100000)), 150);
  }).listen(0, '127.0.0.1');
  await new Promise(ok => server.on('listening', ok)); const url = `http://127.0.0.1:${server.address().port}/`;
  const limit = (promise, ms, text) => Promise.race([promise, new Promise(ok => setTimeout(() => ok(text), ms))]);
  await Promise.all([['chromium', {}], ['firefox', {}], ['webkit', {}], ['webkit', playwright.devices['iPhone 14']], ['chromium', playwright.devices['Pixel 7']]].filter(e => !process.argv[2] || e[0] === process.argv[2]).map(async ([engine, device], n) => {
    const env = { ...process.env };
    if (engine === 'webkit' && env.SPOONBILL_PLAYWRIGHT_EGL_VENDOR) {
      env.__EGL_VENDOR_LIBRARY_FILENAMES = env.SPOONBILL_PLAYWRIGHT_EGL_VENDOR;
    }
    const browser = await playwright[engine].launch({ env }), sid = engine + n;
    const context = await browser.newContext({ ...device, acceptDownloads: true }), page = await context.newPage(); await page.goto(url); const ends = [];
    for (const size of ['sized', 'plain']) for (const [k, type] of types.entries()) {
      const got = page.waitForEvent('download', { timeout: 2500 }).then(d => limit(d.failure(), 3000, 'started, its end was not seen')).then(f => f || 'whole', e => 'no download');
      await limit(page.evaluate(([sid, k, name]) => { const a = document.createElement('a'); document.body.appendChild(a); a.style.display = 'none'; a.download = name; a.href = `/bridge/${sid}/file/${k}/${name}`; a.click(); document.body.removeChild(a); }, [sid, k, size + '.bin']), 3000);
      ends.push(await got);
    }
    const counts = types.map((t, k) => (seen[sid + '/' + k] || []).join(',')); const odd = counts.filter(c => c !== 'GET,GET');
    console.log(`${engine}${device.userAgent ? ' as ' + (engine === 'webkit' ? 'iPhone 14' : 'Pixel 7') : ''}: ${types.length} types with and without a size: ${odd.length ? 'NOT one GET each: ' + JSON.stringify(counts) : 'one GET each, no HEAD, no range'}; ends: ${[...new Set(ends)].join(', ')}`); await limit(browser.close(), 3000);
  })); process.exit(0);
})().catch(e => { console.error(e.message.split('\n')[0]); process.exit(1); });
