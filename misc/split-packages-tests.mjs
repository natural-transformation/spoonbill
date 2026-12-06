import assert from 'node:assert/strict';
import test from 'node:test';
import {spawnSync} from 'node:child_process';
import {mkdtempSync, rmSync, symlinkSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {fileURLToPath} from 'node:url';
import {alternatives, checkSplitPackages, packagesOf, parseManifest, splitPackages} from '../scripts/check-split-packages.mjs';

/** A manifest as sbt's `publishedJarEntries` writes it, from `{module: [entries]}`. */
const manifest = layout => JSON.stringify(Object.entries(layout).map(([module, entries]) => ({module, entries})));
const module = (name, ...packages) => ({name, packages: new Set(packages)});
const rules = result => result.failures.map(failure => [failure.module ?? failure.package, failure.rule]);

test('a package is the directory of a class entry, not of resources, metadata or the module descriptor', () => {
  assert.deepEqual(packagesOf([
    'spoonbill/core/auth/BrowserModels.class', 'spoonbill/core/auth/BrowserModels.tasty', 'spoonbill/migrations/V1.sql',
    'META-INF/versions/9/spoonbill/Shadow.class', 'META-INF/MANIFEST.MF', 'module-info.class', 'Main.class',
  ]), new Set(['spoonbill.core.auth', '(default package)']));
});

test('two co-installable modules may not share a package', () => {
  assert.deepEqual(splitPackages([
    module('spoonbill', 'spoonbill', 'spoonbill.auth'), module('spoonbill-core', 'spoonbill.auth'),
  ], []), [{package: 'spoonbill.auth', modules: ['spoonbill', 'spoonbill-core']}]);
  assert.deepEqual(splitPackages([module('spoonbill', 'spoonbill'), module('spoonbill-core', 'spoonbill.core')], []), []);
});

test('alternatives may share a package, but no third module may join them', () => {
  const pairs = [['spoonbill-ce2', 'spoonbill-ce3']];
  assert.deepEqual(splitPackages([module('spoonbill-ce2', 'spoonbill.cats'), module('spoonbill-ce3', 'spoonbill.cats')], pairs), []);
  assert.deepEqual(splitPackages([
    module('spoonbill-ce2', 'spoonbill.cats'), module('spoonbill-ce3', 'spoonbill.cats'), module('spoonbill-monix', 'spoonbill.cats'),
  ], pairs), [{package: 'spoonbill.cats', modules: ['spoonbill-ce2', 'spoonbill-ce3', 'spoonbill-monix']}]);
});

test('a package that one JAR gets only from packaging still collides with a compiled one', () => {
  // The runtime JAR repackages upstream classes that its class directory never held.
  const pairs = [['zio', 'zio2']];
  const base = {
    zio: ['spoonbill/zio/ZioEffect.class'], zio2: ['spoonbill/zio/ZioEffect.class'],
    'zio-http-runtime': ['zio/http/netty/Patched.class', 'zio/http/codec/HttpCodec.class', 'zio/http/Body.class'],
  };
  assert.deepEqual(checkSplitPackages(manifest({...base, other: ['spoonbill/other/Other.class']}), pairs),
    {modules: 4, packages: 6, failures: []});
  assert.deepEqual(rules(checkSplitPackages(manifest({...base, other: ['zio/http/codec/Extra.class']}), pairs)), [
    ['zio.http.codec', 'split package'],
  ]);
});

test('the check refuses an incomplete manifest instead of passing it', () => {
  const pairs = [['zio', 'zio2']];
  const valid = {zio: ['spoonbill/zio/A.class'], zio2: ['spoonbill/zio/A.class']};
  assert.deepEqual(rules(checkSplitPackages(manifest({...valid, empty: ['META-INF/MANIFEST.MF']}), pairs)), [
    ['empty', 'no classes in the JAR'],
  ]);
  const twice = JSON.stringify([...JSON.parse(manifest(valid)), {module: 'zio', entries: ['spoonbill/zio/A.class']}]);
  assert.deepEqual(rules(checkSplitPackages(twice, pairs)), [['zio', 'module listed twice']]);
  assert.deepEqual(rules(checkSplitPackages('[]', pairs)), [
    [undefined, 'no published modules listed'],
    ['zio', 'alternative is not a published module'], ['zio2', 'alternative is not a published module'],
  ]);
  for (const text of ['{}', '[{"module": "core"}]', '[{"module": "", "entries": []}]', '[{"module": "core", "entries": [1]}]'])
    assert.throws(() => parseManifest(text), /Malformed manifest/, text);
});

test('every repository alternative is a pair of two distinct modules', () => {
  for (const pair of alternatives) {
    assert.equal(pair.length, 2);
    assert.notEqual(pair[0], pair[1]);
  }
  assert.equal(new Set(alternatives.flat()).size, alternatives.length * 2);
});

/**
 * Runs a program of the checkout with node, through a link to the checkout: as a run does from a checkout
 * under /tmp on macOS, where /tmp is a link. A program that compared its path with process.argv[1] took
 * itself for an import there, ran nothing and passed.
 */
function throughLink(program, ...options) {
  const folder = mkdtempSync(join(tmpdir(), 'spoonbill-link-'));
  try {
    const link = join(folder, 'checkout');
    symlinkSync(fileURLToPath(new URL('..', import.meta.url)), link);
    return spawnSync(process.execPath, [join(link, program), ...options], {encoding: 'utf8'});
  } finally {
    rmSync(folder, {recursive: true, force: true});
  }
}

test('the check started through a link runs, and refuses a call without a manifest', () => {
  const result = throughLink('scripts/check-split-packages.mjs');
  assert.match(result.stderr, /Usage: node scripts\/check-split-packages\.mjs/);
  assert.equal(result.status, 2);
});
