import assert from 'node:assert/strict';
import test from 'node:test';
import {mkdirSync, mkdtempSync, rmSync, writeFileSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {alternatives, checkSplitPackages, packagesOf, parseManifest, splitPackages} from '../scripts/check-split-packages.mjs';

/** Builds class directories from `{module: [file paths]}` and runs the check against them. */
function withModules(layout, run) {
  const root = mkdtempSync(join(tmpdir(), 'spoonbill-split-packages-'));
  try {
    const manifest = Object.entries(layout).map(([name, files]) => {
      const directory = join(root, name);
      mkdirSync(directory, {recursive: true});
      for (const file of files) {
        mkdirSync(join(directory, file, '..'), {recursive: true});
        writeFileSync(join(directory, file), '');
      }
      return `${name}\t${directory}`;
    }).join('\n');
    run({root, manifest});
  } finally { rmSync(root, {recursive: true, force: true}); }
}

const module = (name, ...packages) => ({name, packages: new Set(packages)});

test('a package is a directory that holds a class file, not one with resources or subpackages only', () => {
  withModules({core: [
    'spoonbill/core/auth/BrowserModels.class', 'spoonbill/core/auth/BrowserModels.tasty',
    'spoonbill/migrations/V1.sql', 'META-INF/versions/9/spoonbill/Shadow.class', 'Main.class',
  ]}, ({root}) => {
    assert.deepEqual(packagesOf(join(root, 'core')), new Set(['spoonbill.core.auth', '(default package)']));
  });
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

test('the check passes a layout without split packages and reports each split one', () => {
  const pairs = [['zio', 'zio2']];
  withModules({
    zio: ['spoonbill/zio/ZioEffect.class'], zio2: ['spoonbill/zio/ZioEffect.class'],
    runtime: ['spoonbill/server/Service.class'], standalone: ['spoonbill/standalone/App.class'],
  }, ({manifest}) => {
    assert.deepEqual(checkSplitPackages(manifest, {pairs}), {modules: 4, failures: []});
  });
  withModules({
    zio: ['spoonbill/zio/ZioEffect.class'], zio2: ['spoonbill/zio/ZioEffect.class'],
    runtime: ['spoonbill/server/Service.class'], standalone: ['spoonbill/server/App.class'],
  }, ({manifest}) => {
    assert.deepEqual(checkSplitPackages(manifest, {pairs}).failures, [
      {package: 'spoonbill.server', modules: ['runtime', 'standalone'], rule: 'split package'},
    ]);
  });
});

test('the check refuses an incomplete manifest instead of passing it', () => {
  const pairs = [['zio', 'zio2']];
  withModules({zio: ['spoonbill/zio/A.class'], zio2: ['spoonbill/zio/A.class'], empty: []}, ({root, manifest}) => {
    const missing = `${manifest}\nabsent\t${join(root, 'absent')}`;
    assert.deepEqual(checkSplitPackages(missing, {pairs}).failures.map(failure => [failure.module, failure.rule]), [
      ['absent', 'class directory missing; compile first'],
      ['empty', 'no compiled classes; compile first'],
    ]);
    assert.deepEqual(checkSplitPackages(`${manifest}\n${manifest.split('\n')[0]}`, {pairs}).failures
      .map(failure => failure.rule).filter(rule => rule === 'module listed twice'), ['module listed twice']);
  });
  assert.deepEqual(checkSplitPackages('', {pairs}).failures.map(failure => failure.rule), [
    'no published modules listed', 'alternative is not a published module', 'alternative is not a published module',
  ]);
  assert.throws(() => parseManifest('spoonbill-core'), /Malformed manifest line/);
  assert.throws(() => parseManifest('spoonbill-core\t\t/classes'), /Malformed manifest line/);
});

test('every repository alternative is a pair of two distinct modules', () => {
  for (const pair of alternatives) {
    assert.equal(pair.length, 2);
    assert.notEqual(pair[0], pair[1]);
  }
  assert.equal(new Set(alternatives.flat()).size, alternatives.length * 2);
});
