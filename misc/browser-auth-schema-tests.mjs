import assert from 'node:assert/strict';
import {spawnSync} from 'node:child_process';
import {copyFileSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync} from 'node:fs';
import {tmpdir} from 'node:os';
import path from 'node:path';
import test from 'node:test';
import {fileURLToPath} from 'node:url';

const repository = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const exporter = 'scripts/export-browser-auth-schema.mjs';
const migrations = 'modules/security-jdbc/src/main/resources/spoonbill/migrations/postgresql';
const baseline = `${migrations}/V4__browser_auth.sql`;
const upgrade = `${migrations}/V5__authenticated_session_replacement.sql`;
const retention = `${migrations}/V6__browser_retention.sql`;
const references = `${migrations}/V7__snapshot_references.sql`;
const frozen = [baseline, upgrade, retention, references];

function withFixture(body) {
  const directory = mkdtempSync(path.join(tmpdir(), 'spoonbill-schema-test-'));
  try {
    for (const relative of [exporter, ...frozen]) {
      const destination = path.join(directory, relative);
      mkdirSync(path.dirname(destination), {recursive: true});
      copyFileSync(path.join(repository, relative), destination);
    }
    body(directory);
  } finally {
    rmSync(directory, {recursive: true, force: true});
  }
}

function run(directory, mode) {
  // Reuse the Nix-managed test runtime; no PATH lookup or installation occurs.
  const result = spawnSync(process.execPath, [path.join(directory, exporter), mode], {
    cwd: directory, encoding: 'utf8', timeout: 15000, maxBuffer: 1024 * 1024,
  });
  assert.ifError(result.error);
  assert.equal(result.signal, null, 'Exporter must finish without a signal');
  return result;
}

test('schema verification checks all four frozen migrations and rejects write mode', () => withFixture(directory => {
  const result = run(directory, '--check');
  assert.equal(result.status, 0, result.stderr);
  assert.equal(JSON.parse(result.stdout).frozenMigrations, 4);
  assert.notEqual(run(directory, '--write').status, 0);
}));

for (const file of frozen) {
  const version = path.basename(file).slice(0, 2);
  test(`schema verification rejects a change to historical ${version}`, () => withFixture(directory => {
    const historicalFile = path.join(directory, file);
    writeFileSync(historicalFile, Buffer.concat([readFileSync(historicalFile), Buffer.from('-- changed history\n')]));
    const result = run(directory, '--check');
    assert.notEqual(result.status, 0);
    assert.ok(result.stderr.includes(`Historical ${version} migration changed`));
  }));
}

test('reference migration defines the reference and pin tables and their deployment restrictions', () => {
  const sql = readFileSync(path.join(repository, references), 'utf8');
  assert.match(sql, /CREATE TABLE IF NOT EXISTS spoonbill_snapshot_reference/);
  assert.match(sql, /CREATE TABLE IF NOT EXISTS spoonbill_snapshot_read_pin/);
  assert.match(sql, /ALTER TABLE spoonbill_view_snapshot ADD COLUMN IF NOT EXISTS payload_operation/);
  for (const column of ['payload_digest', 'reservation_deadline', 'claim_generation', 'delete_attempts', 'retry_after', 'deleted_at'])
    assert.ok(sql.includes(column), column);
  assert.match(sql, /Drain every old serving\/writing binary and retention worker/);
  assert.match(sql, /NEVER drop a retired reference whose deletion is uncertain/);
});

test('retention migration defines permanent fences and deployment restrictions', () => {
  const sql = readFileSync(path.join(repository, retention), 'utf8');
  assert.match(sql, /CREATE TABLE IF NOT EXISTS spoonbill_browser_retention/);
  assert.match(sql, /CREATE TABLE IF NOT EXISTS spoonbill_browser_work/);
  for (const column of ['id_prefix', 'credential_key', 'id_counter', 'binding_floor', 'view_floor']) assert.ok(sql.includes(column));
  assert.match(sql, /ALTER TABLE spoonbill_browser_slot ADD COLUMN IF NOT EXISTS last_seen/);
  assert.match(sql, /ALTER TABLE spoonbill_browser_view ADD COLUMN IF NOT EXISTS last_seen/);
  assert.match(sql, /Drain every old serving\/writing binary/);
  assert.match(sql, /incompatible with rollback/);
  assert.match(sql, /NEVER delete a reclamation-floor record/);
});
