import assert from 'node:assert/strict';
import {readFileSync, writeFileSync} from 'node:fs';

const [logPath, chunkedOutput, frameOutput] = process.argv.slice(2);
const log = readFileSync(logPath, 'utf8');
assert.ok(!/^\[error\]/m.test(log));
const classpaths = log.split(/\r?\n/).filter(line => line.startsWith('/') && line.includes('/target/') && line.includes(':'));
assert.equal(classpaths.length, 2);
// sbt 1 writes into each module's target/; sbt 2 into target/out/jvm/scala-<version>/<module>/.
const first = classpath => classpath.split(':')[0];
assert.match(first(classpaths[0]), /\/(modules\/http\/target|target\/out\/jvm\/[^/]+\/spoonbill-http)\//);
assert.match(first(classpaths[1]), /\/(interop\/zio-http\/target|target\/out\/jvm\/[^/]+\/spoonbill-zio-http)\//);
writeFileSync(chunkedOutput, classpaths[0] + '\n');
writeFileSync(frameOutput, classpaths[1] + '\n');
