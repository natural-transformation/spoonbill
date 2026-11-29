import {existsSync, readFileSync, readdirSync} from 'node:fs';
import {join, resolve} from 'node:path';
import {pathToFileURL} from 'node:url';

// A package is split when two published modules that an application can
// install together both compile classes into it. The Java module system
// refuses such a classpath, and package-private members then cross artifact
// boundaries. Each pair below is a choice: an application installs one module
// of the pair, never both, so the two may share their packages.
export const alternatives = [
  ['spoonbill-ce2', 'spoonbill-ce3'],
  ['spoonbill-fs2-ce2', 'spoonbill-fs2-ce3'],
  ['spoonbill-zio', 'spoonbill-zio2'],
  ['spoonbill-zio-streams', 'spoonbill-zio2-streams'],
];

const defaultPackage = '(default package)';

/** Reads the `name<TAB>directory` lines that sbt's `publishedClassDirectories` writes. */
export function parseManifest(text) {
  return text.split('\n').filter(line => line.trim() !== '').map(line => {
    const fields = line.split('\t');
    if (fields.length !== 2 || fields.some(field => field.trim() === ''))
      throw new Error(`Malformed manifest line: ${JSON.stringify(line)}`);
    return {name: fields[0], directory: fields[1]};
  });
}

/** The dotted names of the directories that directly hold a class file. */
export function packagesOf(classDirectory) {
  const visit = (directory, segments) => {
    const entries = readdirSync(directory, {withFileTypes: true});
    const holdsClasses = entries.some(entry => entry.isFile() && entry.name.endsWith('.class'));
    const own = holdsClasses ? [segments.length ? segments.join('.') : defaultPackage] : [];
    // META-INF holds metadata and versioned copies, not packages of their own.
    const children = entries.filter(entry => entry.isDirectory() && !(segments.length === 0 && entry.name === 'META-INF'));
    return [...own, ...children.flatMap(entry => visit(join(directory, entry.name), [...segments, entry.name]))];
  };
  return new Set(visit(classDirectory, []));
}

const isAlternative = (first, second, pairs) =>
  pairs.some(([a, b]) => (a === first && b === second) || (a === second && b === first));

/** Every package that two co-installable modules share, with all modules that hold it. */
export function splitPackages(modules, pairs = alternatives) {
  const packages = [...new Set(modules.flatMap(module => [...module.packages]))].sort();
  return packages.flatMap(name => {
    const holders = modules.filter(module => module.packages.has(name)).map(module => module.name).sort();
    const coInstallable = holders.some((first, index) =>
      holders.slice(index + 1).some(second => !isAlternative(first, second, pairs)));
    return coInstallable ? [{package: name, modules: holders}] : [];
  });
}

/** Checks the modules that a manifest lists; `scan` reads one class directory. */
export function checkSplitPackages(manifestText, {pairs = alternatives, scan = packagesOf} = {}) {
  const entries = parseManifest(manifestText);
  const names = entries.map(entry => entry.name);
  const listed = new Set(names);
  const modules = entries.map(entry => ({...entry, packages: existsSync(entry.directory) ? scan(entry.directory) : undefined}));
  const failures = [
    ...(entries.length ? [] : [{rule: 'no published modules listed'}]),
    ...names.filter((name, index) => names.indexOf(name) !== index).map(module => ({module, rule: 'module listed twice'})),
    // A stale exception must not stay behind after a module is renamed or removed.
    ...pairs.flat().filter(name => !listed.has(name)).map(module => ({module, rule: 'alternative is not a published module'})),
    ...modules.filter(module => !module.packages).map(module => ({module: module.name, rule: 'class directory missing; compile first'})),
    ...modules.filter(module => module.packages?.size === 0).map(module => ({module: module.name, rule: 'no compiled classes; compile first'})),
    ...splitPackages(modules.filter(module => module.packages), pairs).map(split => ({...split, rule: 'split package'})),
  ];
  return {modules: entries.length, failures};
}

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  const manifest = process.argv[2];
  if (!manifest) {
    console.error('Usage: node scripts/check-split-packages.mjs target/published-class-directories.tsv');
    process.exit(2);
  }
  const result = checkSplitPackages(readFileSync(manifest, 'utf8'));
  console.log(JSON.stringify(result, null, 2));
  if (result.failures.length) process.exitCode = 1;
}
