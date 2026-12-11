// Inspect the response that established the document. Guarded live resets
// replace the original script elements with inert copies without nonces.
const assert = require('node:assert/strict');

async function checkPolicyHeader(response, mode) {
  const headers = (await response.headersArray())
    .filter(({name}) => /^content-security-policy(-report-only)?$/i.test(name));
  if (mode === 'off') {
    assert.equal(headers.length, 0, 'Disabled pages must not send a policy');
    return undefined;
  }
  assert.ok(['example', 'strict', 'report-only', 'eval'].includes(mode), 'Unknown policy scenario');
  assert.equal(headers.length, 1, 'Expected one page policy');
  const {name, value} = headers[0];
  assert.equal(name.toLowerCase(), mode === 'report-only' ? 'content-security-policy-report-only' : 'content-security-policy');
  const nonce = /'nonce-([A-Za-z0-9+/]{24})'/.exec(value)?.[1];
  assert.ok(nonce, 'Missing or malformed response nonce');
  const expected = mode === 'strict'
    ? `script-src 'nonce-${nonce}' 'strict-dynamic'`
    : `script-src 'self' 'nonce-${nonce}'${mode === 'eval' ? " 'unsafe-eval'" : ''}; object-src 'none'; base-uri 'self'`;
  assert.ok(value === expected, 'Unexpected policy text');
  return nonce;
}

const seen = new Set();
async function checkPagePolicy(response, mode, recovery = false, marker) {
  assert.equal(response.status(), 200);
  assert.match(response.headers()['cache-control'], /(?:^|,\s*)no-store(?:,|$)/);
  const nonce = await checkPolicyHeader(response, mode);
  if (nonce) {
    assert.ok(!seen.has(nonce), 'The server reused a document nonce');
    seen.add(nonce);
  }
  const html = await response.text();
  const scripts = html.match(/<script\b[^>]*>/gi) ?? [];
  if (marker !== undefined) {
    const application = scripts.pop();
    assert.ok(application && html.includes(application + marker + '</script>'), 'Missing application marker');
    assert.ok(!/\snonce\b/i.test(application), 'Application scripts must not inherit the framework nonce');
  }
  assert.equal(scripts.length, recovery ? 1 : 2);
  const file = recovery ? '/auth/replacement-bootstrap.js' : '/static/spoonbill-client.min.js';
  assert.ok(scripts.at(-1).includes(` src="${file}"`), 'Missing framework script');
  if (!recovery) assert.ok(html.includes(scripts[0] + "window['kfg']="), 'Missing configuration script');
  for (const tag of scripts) {
    const attributes = tag.match(/\snonce\b[^\s>]*/gi) ?? [];
    assert.ok(nonce ? attributes.length === 1 && attributes[0] === ` nonce="${nonce}"` : attributes.length === 0,
      'Script authorization must match the policy of this response');
  }
  return {html, nonce};
}

module.exports = {checkPagePolicy};
