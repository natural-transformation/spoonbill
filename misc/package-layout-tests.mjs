import assert from 'node:assert/strict';
import test from 'node:test';
import {spawnSync} from 'node:child_process';
import {mkdirSync, mkdtempSync, rmSync, writeFileSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {fileURLToPath} from 'node:url';

// A file URL percent-encodes a space in the checkout path; Bash needs the decoded path.
const probeBeside = moduleUrl => fileURLToPath(new URL('./performance-support/package-layout.sh', moduleUrl));
const script = probeBeside(import.meta.url);

/** Builds a checkout from `{path: content}` and runs the layout probe on it. */
function layoutOf(files) {
  const root = mkdtempSync(join(tmpdir(), 'spoonbill-layout-'));
  try {
    for (const [path, content] of Object.entries(files)) {
      mkdirSync(join(root, path, '..'), {recursive: true});
      writeFileSync(join(root, path), content);
    }
    const run = spawnSync('bash', [script, root], {encoding: 'utf8'});
    return {status: run.status, output: run.stdout.trim(), error: run.stderr.trim()};
  } finally { rmSync(root, {recursive: true, force: true}); }
}

test('the probe is found from a checkout whose path holds a space', () => {
  // CI checks out to a path without a space, so this case keeps the decoding covered there too.
  assert.equal(
    probeBeside('file:///work/Spoonbill%20work/misc/package-layout-tests.mjs'),
    '/work/Spoonbill work/misc/performance-support/package-layout.sh',
  );
});

const build = {'build.sbt': 'lazy val root = project\n'};

test('2.0.0 has no core module and keeps its security types in the runtime module', () => {
  assert.deepEqual(layoutOf({
    ...build,
    'modules/spoonbill/src/main/scala/korolev/security/Identifiers.scala': 'package spoonbill.security\nobject Identifiers\n',
  }), {status: 0, output: 'before-12', error: ''});
});

test('11.x keeps the core types in the runtime package names', () => {
  assert.deepEqual(layoutOf({
    ...build,
    'modules/spoonbill/src/main/scala/spoonbill/auth/BrowserAuthentication.scala': 'package spoonbill.auth\n',
    'modules/core/src/main/scala/spoonbill/security/Identifiers.scala': 'package spoonbill.security\nobject Identifiers\n',
  }).output, 'before-12');
});

test('12.0 has the core package', () => {
  assert.deepEqual(layoutOf({
    ...build,
    'modules/spoonbill/src/main/scala/spoonbill/auth/BrowserAuthentication.scala': 'package spoonbill.auth\n',
    'modules/core/src/main/scala/spoonbill/core/security/Identifiers.scala': 'package spoonbill.core.security\nobject Identifiers\n',
  }), {status: 0, output: 'from-12', error: ''});
});

test('a directory without a build or a runtime module is refused', () => {
  for (const files of [
    {'modules/spoonbill/src/main/scala/spoonbill/Context.scala': 'package spoonbill\n'},
    {...build, 'modules/core/src/main/scala/spoonbill/core/security/Identifiers.scala': 'package spoonbill.core.security\n'},
  ]) {
    const result = layoutOf(files);
    assert.equal(result.status, 1);
    assert.match(result.error, /Not a Spoonbill checkout/);
  }
});
