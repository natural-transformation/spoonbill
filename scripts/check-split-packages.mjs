import {readFileSync} from 'node:fs';

// A package is split when two published modules that an application can
// install together both ship classes in it. The Java module system refuses
// such a classpath, and package-private members then cross artifact
// boundaries. Each pair below is a choice: an application installs one module
// of the pair, never both, so the two may share their packages.
export const alternatives = [
  ['spoonbill-ce2', 'spoonbill-ce3'],
  ['spoonbill-fs2-ce2', 'spoonbill-fs2-ce3'],
  ['spoonbill-zio', 'spoonbill-zio2'],
  ['spoonbill-zio-streams', 'spoonbill-zio2-streams'],
];

const defaultPackage = '(default package)';

/** Reads the `[{module, entries}]` list that sbt's `publishedJarEntries` writes. */
export function parseManifest(text) {
  const modules = JSON.parse(text);
  const valid = Array.isArray(modules) && modules.every(value =>
    value !== null && typeof value === 'object' && typeof value.module === 'string' && value.module !== '' &&
    Array.isArray(value.entries) && value.entries.every(entry => typeof entry === 'string'));
  if (!valid) throw new Error('Malformed manifest: expected [{"module": string, "entries": [string]}]');
  return modules.map(({module, entries}) => ({module, entries}));
}

/**
 * The packages of the classes among a JAR's entries. META-INF holds metadata
 * and versioned copies, and module-info.class describes a module; neither
 * belongs to a package of its own.
 */
export function packagesOf(entries) {
  const classes = entries.filter(entry =>
    entry.endsWith('.class') && !entry.startsWith('META-INF/') && entry !== 'module-info.class');
  return new Set(classes.map(entry => {
    const directory = entry.split('/').slice(0, -1);
    return directory.length ? directory.join('.') : defaultPackage;
  }));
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

/** Checks the published modules that a manifest lists. */
export function checkSplitPackages(manifestText, pairs = alternatives) {
  const entries = parseManifest(manifestText);
  const names = entries.map(entry => entry.module);
  const listed = new Set(names);
  // A module listed twice is reported once as a duplicate, not as a split with itself.
  const modules = entries.filter((entry, index) => names.indexOf(entry.module) === index)
    .map(entry => ({name: entry.module, packages: packagesOf(entry.entries)}));
  const failures = [
    ...(entries.length ? [] : [{rule: 'no published modules listed'}]),
    ...names.filter((name, index) => names.indexOf(name) !== index).map(module => ({module, rule: 'module listed twice'})),
    // A stale exception must not stay behind after a module is renamed or removed.
    ...pairs.flat().filter(name => !listed.has(name)).map(module => ({module, rule: 'alternative is not a published module'})),
    ...modules.filter(module => module.packages.size === 0).map(module => ({module: module.name, rule: 'no classes in the JAR'})),
    ...splitPackages(modules, pairs).map(split => ({...split, rule: 'split package'})),
  ];
  return {modules: entries.length, packages: modules.reduce((sum, module) => sum + module.packages.size, 0), failures};
}

// import.meta.main holds when node was started with this file, also through a link (such as /tmp on macOS),
// where process.argv[1] and the URL of this module name different paths.
if (import.meta.main) {
  const manifest = process.argv[2];
  if (!manifest) {
    console.error('Usage: node scripts/check-split-packages.mjs target/published-jar-entries.json');
    process.exit(2);
  }
  const result = checkSplitPackages(readFileSync(manifest, 'utf8'));
  console.log(JSON.stringify(result, null, 2));
  if (result.failures.length) process.exitCode = 1;
}
