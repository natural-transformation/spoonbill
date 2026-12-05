// How the probes read the Lean sources of modules/core/formal: which text is
// code, where each declaration starts, and which declaration an error of a
// build is in.
import {readdirSync} from 'node:fs';
import {dirname, join, resolve} from 'node:path';
import {fileURLToPath} from 'node:url';
import {plain} from './sbt-session.mjs';

const here = dirname(fileURLToPath(import.meta.url));
export const root = resolve(here, '../..');
export const formal = join(root, 'modules/core/formal');
export const library = join(formal, 'SpoonbillCore');

/**
 * The model files: the Lean files directly in the library's directory. Each
 * holds the Scala decisions as functions. The theorems of a longer model and
 * the tables are in the directories below.
 */
export function modelFiles() {
  return readdirSync(library, {withFileTypes: true})
    .filter(entry => entry.isFile() && entry.name.endsWith('.lean'))
    .map(entry => join(library, entry.name))
    .sort((left, right) => left.localeCompare(right));
}

/**
 * The source with its comments blanked out and each string literal filled
 * with quotes, at the same positions. So a bracket or an operator in this
 * text is one of the code. Lean's block comments nest.
 */
export function structure(text) {
  const out = Array.from(text, unit => (unit === '\n' ? '\n' : ' '));
  let at = 0;
  while (at < text.length) {
    if (text.startsWith('--', at)) {
      const end = text.indexOf('\n', at);
      at = end < 0 ? text.length : end;
    } else if (text.startsWith('/-', at)) {
      let depth = 1;
      let end = at + 2;
      while (end < text.length && depth > 0) {
        if (text.startsWith('/-', end)) { depth++; end += 2; }
        else if (text.startsWith('-/', end)) { depth--; end += 2; }
        else end++;
      }
      at = end;
    } else if (text[at] === '"') {
      let end = at + 1;
      while (end < text.length && text[end] !== '"') end += text[end] === '\\' ? 2 : 1;
      for (let fill = at; fill <= end && fill < text.length; fill++) if (text[fill] !== '\n') out[fill] = '"';
      at = end + 1;
    } else {
      out[at] = text[at];
      at++;
    }
  }
  return out.join('');
}

/**
 * The head of a declaration at the start of a line: its attributes, its
 * modifiers, its keyword and its name. An instance may have no name.
 */
const head = new RegExp(
  '^(?:@\\[[^\\]]*\\]\\s*)*' +
  '(?:(?:private|protected|noncomputable|unsafe|partial|nonrec|local|scoped)\\s+)*' +
  '(theorem|lemma|def|abbrev|instance|structure|inductive|class|opaque|axiom|example)(?![\\w.])\\s*([^\\s:({\\[]*)');

/** What ends a declaration without starting one. */
const boundary = /^(end|namespace|section|open|variable|import|deriving|attribute)(?![\w.])/;

/** The declarations of a source, given its structure: the kind, the name, and where each starts and ends. */
export function declarations(code) {
  const found = [];
  let offset = 0;
  for (const line of code.split('\n')) {
    const match = head.exec(line);
    const open = found.length > 0 && found[found.length - 1].to === undefined;
    if (open && (match || boundary.test(line))) found[found.length - 1].to = offset;
    if (match) found.push({kind: match[1], name: match[2], from: offset});
    offset += line.length + 1;
  }
  if (found.length > 0 && found[found.length - 1].to === undefined) found[found.length - 1].to = code.length;
  return found;
}

/**
 * The theorems that hold a failing line. Each error of a build belongs to the
 * declaration that starts above it, whatever its kind: an error inside a
 * structure or a definition is no broken proof, also when a theorem stands
 * above that. `sourceOf` gives the text of a file of the library.
 */
export function brokenTheorems(output, sourceOf) {
  const names = [];
  for (const [, file, line] of plain(output).matchAll(/error: (SpoonbillCore\/[A-Za-z0-9/]+\.lean):(\d+):\d+/g)) {
    const lines = sourceOf(file).split('\n');
    for (let at = Number(line) - 1; at >= 0; at--) {
      const match = head.exec(lines[at] ?? '');
      if (match) {
        if ((match[1] === 'theorem' || match[1] === 'lemma') && !names.includes(match[2])) names.push(match[2]);
        break;
      }
    }
  }
  return names;
}
