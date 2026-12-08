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
const idScript = fileURLToPath(new URL('./performance-support/id-layout.sh', import.meta.url));

/** Builds a checkout from `{path: content}` and runs a probe on it. */
function probe(files, probeScript) {
  const root = mkdtempSync(join(tmpdir(), 'spoonbill-layout-'));
  try {
    for (const [path, content] of Object.entries(files)) {
      mkdirSync(join(root, path, '..'), {recursive: true});
      writeFileSync(join(root, path), content);
    }
    const run = spawnSync('bash', [probeScript, root], {encoding: 'utf8'});
    return {status: run.status, output: run.stdout.trim(), error: run.stderr.trim()};
  } finally { rmSync(root, {recursive: true, force: true}); }
}

const layoutOf = files => probe(files, script);
const idsOf = files => probe(files, idScript);
const fenceScript = fileURLToPath(new URL('./performance-support/fence-layout.sh', import.meta.url));
const fencesOf = files => probe(files, fenceScript);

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

const corePackage = {
  'modules/core/src/main/scala/spoonbill/core/security/Identifiers.scala': 'package spoonbill.core.security\nobject Identifiers\n',
};
const typedIds = {
  'modules/core/src/main/scala/spoonbill/core/security/ViewKey.scala':
    'package spoonbill.core.security\n\nopaque type DeviceId = String\n',
};
const runtime = {'modules/spoonbill/src/main/scala/spoonbill/state/package.scala': 'package spoonbill\n'};

test('the id probe finds the id types of 12.0', () => {
  assert.deepEqual(idsOf({...build, ...runtime, ...corePackage, ...typedIds}), {status: 0, output: 'typed-ids', error: ''});
});

test('the id probe finds the id classes of 14.0', () => {
  const classIds = {
    'modules/core/src/main/scala/spoonbill/core/security/ViewKey.scala':
      'package spoonbill.core.security\n\nfinal class DeviceId private (val value: String) {\n}\n',
  };
  assert.deepEqual(idsOf({...build, ...runtime, ...corePackage, ...classIds}), {status: 0, output: 'typed-ids', error: ''});
  // The real source of the checkout is read the same way.
  assert.equal(spawnSync('bash', [idScript, fileURLToPath(new URL('..', import.meta.url))], {encoding: 'utf8'}).stdout.trim(), 'typed-ids');
});

test('the id probe reads string ids in both package layouts', () => {
  // Main between the package move and the id types has the core package but string ids.
  assert.deepEqual(layoutOf({...build, ...runtime, ...corePackage}).output, 'from-12');
  assert.deepEqual(idsOf({...build, ...runtime, ...corePackage}), {status: 0, output: 'string-ids', error: ''});
  assert.equal(idsOf({...build, ...runtime}).output, 'string-ids');
  // A mention of the type elsewhere, such as in a comment, is not its definition.
  assert.equal(idsOf({
    ...build, ...runtime,
    'modules/core/src/main/scala/spoonbill/core/security/Notes.scala': '// opaque type DeviceId = String, later\n',
  }).output, 'string-ids');
});

test('the id probe refuses a directory that is not a checkout', () => {
  const result = idsOf({...typedIds});
  assert.equal(result.status, 1);
  assert.match(result.error, /Not a Spoonbill checkout/);
});

test('the fence probe tells fences by UUID from fences by view key', () => {
  const uuidIds = 'package spoonbill.core.security\nobject Identifiers {\n  opaque type ViewSessionId = UUID\n}\n';
  // 12.0 before the fence took the view key, and an older checkout without the core module.
  assert.deepEqual(fencesOf({
    ...build, ...runtime, 'modules/core/src/main/scala/spoonbill/core/security/Identifiers.scala': uuidIds,
  }), {status: 0, output: 'uuid-fences', error: ''});
  assert.equal(fencesOf({
    ...build, 'modules/spoonbill/src/main/scala/korolev/security/Identifiers.scala': uuidIds,
  }).output, 'uuid-fences');
  // A mention in a comment is not the type.
  assert.deepEqual(fencesOf({
    ...build, ...runtime, ...corePackage,
    'modules/core/src/main/scala/spoonbill/core/security/Notes.scala': '// opaque type ViewSessionId = UUID, before\n',
  }), {status: 0, output: 'key-fences', error: ''});
  assert.equal(fencesOf({...typedIds}).status, 1);
});
