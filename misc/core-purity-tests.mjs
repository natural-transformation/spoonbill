import assert from 'node:assert/strict';
import test from 'node:test';
import {spawnSync} from 'node:child_process';
import {mkdtempSync, mkdirSync, rmSync, symlinkSync, writeFileSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {fileURLToPath} from 'node:url';
import {violations, checkCore, checkMachines} from '../scripts/check-core-purity.mjs';

test('pure immutable decisions accept explicit time and typed results', () => {
  assert.deepEqual(violations('import java.time.Instant\nfinal case class Value(expiry: Instant) { def valid(now: Instant) = now.isBefore(expiry) }'), []);
});

test('a machine may live in the effect module without importing effect types', () => {
  assert.deepEqual(violations('package spoonbill.effect\nobject DeadlineMachine { case class State(now: Long) }'), []);
  assert.ok(violations('package spoonbill.effect\nimport spoonbill.effect.Effect').length > 0);
  assert.ok(violations('package spoonbill.protocol; val now = System.nanoTime()').length > 0);
});

test('ambient runtime APIs and qualified calls cannot enter core', () => {
  for (const value of [
    'java.time.Instant.now()', 'java.util.UUID.randomUUID()', 'System.getenv("HOME")',
    'scala.concurrent.Future.successful(1)', 'spoonbill.effect.Effect', 'spoonbill.security.jdbc.JdbcBrowserSessions',
    'scala.collection.mutable.Map.empty', 'private var changed = false', 'Thread.currentThread()',
    'val callback: IO[Unit]', 'val job: ZIO[Any, Nothing, Unit]',
  ]) assert.ok(violations(value).length > 0, value);
});

test('a serializable value may refuse a stream, and the rest of java.io stays out of core', () => {
  assert.deepEqual(violations('private def readResolve(): AnyRef = throw new java.io.InvalidObjectException("Not an id")'), []);
  assert.deepEqual(violations('import java.io.InvalidObjectException'), []);
  for (const value of [
    'java.io.File', 'import java.io.{File, InvalidObjectException}', 'new java.io.ObjectOutputStream(out)',
    'java.io.InvalidObjectExceptions', 'import java.io._',
  ]) assert.ok(violations(value).length > 0, value);
});

test('a machine may live in the standalone package but refuses the standalone runtime', () => {
  assert.deepEqual(violations('package spoonbill.standalone\nobject SetupInputMachine { case class State(open: Boolean) }'), []);
  for (const source of [
    'import spoonbill.standalone.buildServer', 'import spoonbill.standalone', 'import spoonbill.standalone.*',
    'val server = spoonbill.standalone.buildServer(service, address, null, false)',
  ]) assert.ok(violations(source).some(failure => failure.rule === 'runtime dependency'), source);
});

test('machine discovery covers modules and adapters but excludes tests and build output', () => {
  const root = mkdtempSync(join(tmpdir(), 'spoonbill-machines-'));
  try {
    for (const path of ['modules/runtime/src/main/scala/RuntimeMachine.scala', 'interop/adapter/src/main/scala/AdapterMachine.scala',
      'modules/runtime/src/test/scala/TestMachine.scala', 'modules/runtime/target/src/main/scala/GeneratedMachine.scala']) {
      const file = join(root, path);
      mkdirSync(join(file, '..'), {recursive: true});
      writeFileSync(file, 'private var illegal = 0');
    }
    const result = checkMachines(root);
    assert.equal(result.files, 2);
    assert.equal(result.failures.length, 2);
    assert.deepEqual(new Set(result.failures.map(f => f.file)), new Set([
      'modules/runtime/src/main/scala/RuntimeMachine.scala', 'interop/adapter/src/main/scala/AdapterMachine.scala',
    ]));
  } finally { rmSync(root, {recursive: true, force: true}); }
});

test('comments do not trigger the guard and source line numbers survive block comments', () => {
  assert.deepEqual(violations('// Thread.currentThread() is forbidden\n/* Instant.now()\n comment */\nval now = Instant.now()'), [
    {line: 4, rule: 'ambient clock or entropy'},
  ]);
});

test('browser machines accept immutable decisions and reject effects or input mutation', () => {
  assert.deepEqual(violations('export const next = (state, event) => ({...state, count: state.count + event.amount});', 'javascript'), []);
  for (const source of [
    'const now = Date.now();', 'window.fetch("/view")', 'document.querySelector("main")',
    'const callback = new Promise(resolve => resolve());', 'setTimeout(callback, 10)',
    'let phase = "open";', 'state.count += 1;', 'event.value = 2;', 'state.items.push(item);',
    'const pending = new Map();', 'Math.random()', 'globalThis["fetch"]("/view")',
  ]) assert.ok(violations(source, 'javascript').length > 0, source);
});

test('browser machine discovery includes JavaScript sources without checking fixtures or bundles', () => {
  const root = mkdtempSync(join(tmpdir(), 'spoonbill-js-machines-'));
  try {
    for (const path of ['modules/runtime/src/main/es6/connection-machine.js', 'modules/runtime/src/main/es6/BridgeMachine.mjs',
      'modules/runtime/src/test/es6/test-machine.js', 'modules/runtime/target/src/main/es6/bundle-machine.js']) {
      const file = join(root, path);
      mkdirSync(join(file, '..'), {recursive: true});
      writeFileSync(file, 'const now = Date.now();');
    }
    const result = checkMachines(root);
    assert.equal(result.files, 2);
    assert.equal(result.failures.length, 2);
    assert.ok(result.failures.every(failure => failure.rule === 'ambient clock or entropy'));
  } finally { rmSync(root, {recursive: true, force: true}); }
});

test('machines may import pure core types, while machines and core refuse the plaintext runtime', () => {
  const root = mkdtempSync(join(tmpdir(), 'spoonbill-core-imports-'));
  const machine = join(root, 'modules/runtime/src/main/scala/SensitiveRuntimeMachine.scala');
  const core = join(root, 'modules/core/src/main/scala/spoonbill/core/sensitive/SensitivePresentation.scala');
  try {
    for (const file of [machine, core]) mkdirSync(join(file, '..'), {recursive: true});
    writeFileSync(core, 'package spoonbill.core.sensitive\nenum ClearReason { case Expired }');
    for (const source of [
      'import spoonbill.core.sensitive.{SensitivePresentation, ClearReason}', 'import spoonbill.core.sensitive.*',
      'import spoonbill.core.security.Identifiers.ConnectionId', 'val reason: spoonbill.core.sensitive.ClearReason',
    ]) {
      writeFileSync(machine, `${source}\nobject SensitiveRuntimeMachine`);
      assert.deepEqual(checkMachines(root).failures, [], source);
    }
    assert.deepEqual(checkCore(root).failures, []);
    for (const source of [
      'import spoonbill.sensitive.SensitivePayload', 'import spoonbill.sensitive.*',
      'import spoonbill.sensitive.{SensitivePresentation as Payload}', 'val payload: spoonbill.sensitive.SensitivePayload',
    ]) {
      writeFileSync(machine, source);
      assert.ok(checkMachines(root).failures.some(failure => failure.rule === 'runtime dependency'), source);
      writeFileSync(core, source);
      assert.ok(checkCore(root).failures.some(failure => failure.rule === 'runtime dependency'), source);
    }
  } finally { rmSync(root, {recursive: true, force: true}); }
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

test('the check started through a link reads the sources and prints its result', () => {
  const result = throughLink('scripts/check-core-purity.mjs');
  assert.ok(JSON.parse(result.stdout).coreFiles > 0, result.stderr);
  assert.equal(result.status, 0);
});
