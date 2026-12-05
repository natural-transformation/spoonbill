// How the probes read the Scala sources of modules/core: which stretches are
// code, how one change of a source is written down, and the name that a
// change keeps when lines above it move.
import {readdirSync} from 'node:fs';
import {dirname, join, relative, resolve} from 'node:path';
import {fileURLToPath} from 'node:url';

const here = dirname(fileURLToPath(import.meta.url));
export const root = resolve(here, '../..');
export const sources = join(root, 'modules/core/src/main/scala/spoonbill/core');

/** Every Scala file below a directory, in a fixed order. */
export function scalaFiles(directory = sources) {
  return readdirSync(directory, {withFileTypes: true})
    .sort((left, right) => left.name.localeCompare(right.name))
    .flatMap(entry => {
      const path = join(directory, entry.name);
      return entry.isDirectory() ? scalaFiles(path) : entry.name.endsWith('.scala') ? [path] : [];
    });
}

/** The stretches of a Scala source that are code, and those that are string or character literals. */
export function stretches(text) {
  const found = [];
  let at = 0;
  let codeFrom = 0;
  const close = (kind, from, to) => {
    if (codeFrom < from) found.push({kind: 'code', from: codeFrom, to: from});
    if (kind !== 'comment') found.push({kind, from, to});
    codeFrom = to;
    at = to;
  };
  while (at < text.length) {
    if (text.startsWith('//', at)) {
      const end = text.indexOf('\n', at);
      close('comment', at, end < 0 ? text.length : end);
    } else if (text.startsWith('/*', at)) {
      // Scala's block comments nest.
      let depth = 1;
      let end = at + 2;
      while (end < text.length && depth > 0) {
        if (text.startsWith('/*', end)) { depth++; end += 2; }
        else if (text.startsWith('*/', end)) { depth--; end += 2; }
        else end++;
      }
      close('comment', at, end);
    } else if (text.startsWith('"""', at)) {
      let end = text.indexOf('"""', at + 3);
      end = end < 0 ? text.length : end + 3;
      while (text[end] === '"') end++;
      close('string', at, end);
    } else if (text[at] === '"') {
      let end = at + 1;
      while (end < text.length && text[end] !== '"' && text[end] !== '\n') end += text[end] === '\\' ? 2 : 1;
      close('string', at, Math.min(end + 1, text.length));
    } else if (/^'(\\.|[^\\'\n])'/.test(text.slice(at, at + 4))) {
      close('string', at, at + /^'(\\.|[^\\'\n])'/.exec(text.slice(at, at + 4))[0].length);
    } else {
      at++;
    }
  }
  if (codeFrom < text.length) found.push({kind: 'code', from: codeFrom, to: text.length});
  return found;
}

/**
 * The source with its comments blanked out and each literal filled with
 * quotes, at the same positions. So a bracket or an operator in this text is
 * one of the code.
 */
export function structure(text) {
  const out = Array.from(text, unit => (unit === '\n' ? '\n' : ' '));
  for (const stretch of stretches(text)) {
    for (let at = stretch.from; at < stretch.to; at++) {
      if (text[at] !== '\n') out[at] = stretch.kind === 'code' ? text[at] : '"';
    }
  }
  return out.join('');
}

/** One change of a source: where it is, what it says, and the source with the change made. */
export function change(path, text, from, to, replacement, note) {
  const line = text.slice(0, from).split('\n').length;
  return {
    path, line, from,
    note: note ?? `${text.slice(from, to)} -> ${replacement}`,
    source: text.split('\n')[line - 1].trim(),
    mutated: text.slice(0, from) + replacement + text.slice(to),
  };
}

/**
 * Gives each change the name that unreachable.json knows it by: its file, its
 * line of source, what it changes, and its place among equal changes of equal
 * lines. A line number would change with every edit above it. The file is
 * named from `directory`: the Scala sources of the core, unless the changes
 * are of other sources.
 */
export function named(changes, directory = sources) {
  const seen = new Map();
  return changes.map((one, index) => {
    const base = `${relative(directory, one.path)}\n${one.source}\n${one.note}`;
    const occurrence = (seen.get(base) ?? 0) + 1;
    seen.set(base, occurrence);
    return {...one, number: index + 1, name: `${base}\n${occurrence}`};
  });
}

/** The name of a record of unreachable.json, as `named` builds it. */
export const nameOf = record => `${record.file}\n${record.source}\n${record.change}\n${record.occurrence ?? 1}`;

/** Whether a module is the program that node was started with, and not one that another module reads. */
export const isProgram = url => process.argv[1] !== undefined && resolve(process.argv[1]) === fileURLToPath(url);
