import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import {readFileSync} from 'node:fs';
import path from 'node:path';
import {fileURLToPath} from 'node:url';

// Applied migration bytes belong to the deployment history. PostgreSQL tests
// compare the actual migrated catalog with JdbcBrowserPersistence.initialize.
const args = process.argv.slice(2);
assert(args.length === 0 || (args.length === 1 && args[0] === '--check'),
  'Use --check. Schema migrations are maintained explicitly.');
const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const migrations = path.join(root, 'modules/security-jdbc/src/main/resources/spoonbill/migrations/postgresql');
const frozen = [
  ['V4__browser_auth.sql', '0878c9f08779d55b2a610160f757e69a3189c39b79d67f74000affc52d82a322'],
  ['V5__authenticated_session_replacement.sql', '254680c4ba844d9c63e617fbe89aab36bc2f4e3a245f7c0e9bf9051256b4d8fe'],
  ['V6__browser_retention.sql', '43b8e1fa8074e9f02c7edf63e3baf85c9ba52ef42f6a0f0ad699903283bc5884'],
  ['V7__snapshot_references.sql', '0083702b0fa6f9ef7b9e62e242ed1302f58098ee93d65908d2bc56da6b248e6e'],
];
for (const [file, hash] of frozen) {
  const bytes = readFileSync(path.join(migrations, file));
  assert.equal(createHash('sha256').update(bytes).digest('hex'), hash,
    `Historical ${file.slice(0, 2)} migration changed; restore its original bytes`);
}
console.log(JSON.stringify({status: 'pass', frozenMigrations: frozen.length}));
