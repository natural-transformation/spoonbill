// How the probes read the Lean sources of modules/core/formal: which text is
// code, where each declaration starts, and which declaration an error of a
// build is in.
import {existsSync, readdirSync, readFileSync} from 'node:fs';
import {dirname, join, resolve} from 'node:path';
import {fileURLToPath} from 'node:url';
import {plain} from './sbt-session.mjs';

const here = dirname(fileURLToPath(import.meta.url));
export const root = resolve(here, '../..');
export const formal = join(root, 'modules/core/formal');
export const library = join(formal, 'SpoonbillCore');
export const readme = join(formal, 'README.md');

/**
 * The model files: the Lean files directly in the library's directory, and
 * every file that the model map of the README links. Each holds the Scala
 * decisions as functions. The theorems of a longer model and the tables are
 * in the directories below, but a model may sit there too, as
 * `BrowserPolicy/Configuration.lean` does: the map names it, so it is read as
 * a model. A file that the map links and that does not exist stops the probe.
 */
export function modelFiles(readmeText = readFileSync(readme, 'utf8')) {
  const direct = readdirSync(library, {withFileTypes: true})
    .filter(entry => entry.isFile() && entry.name.endsWith('.lean'))
    .map(entry => join(library, entry.name));
  const mapped = mappedModels(readmeText).map(path => join(formal, path));
  for (const path of mapped) {
    if (!existsSync(path)) throw new Error(`The model map of the README links a file that does not exist: ${path}`);
  }
  return [...new Set([...direct, ...mapped])].sort((left, right) => left.localeCompare(right));
}

/**
 * The Lean files that the model map of the README links, as paths from the
 * formal directory: the link in the first cell of each row of the table under
 * the heading `## Models`, below its header and separator. The map ends where
 * the table ends. A row whose first cell links no Lean file of the library
 * stops the probe: a model written another way would leave the sweep unseen.
 */
export function mappedModels(readmeText) {
  const lines = readmeText.split('\n');
  const heading = lines.indexOf('## Models');
  if (heading < 0) throw new Error('The README has no heading "## Models" above its model map.');
  const start = lines.findIndex((line, at) => at > heading && line.startsWith('|'));
  if (start < 0 || lines.slice(heading + 1, start).some(line => line.startsWith('#'))) {
    throw new Error('The README has no model map under "## Models".');
  }
  const end = lines.findIndex((line, at) => at > start && !line.startsWith('|'));
  return lines.slice(start + 2, end < 0 ? lines.length : end).map(line => {
    const match = /^\| \[[^\]]+\]\((SpoonbillCore\/[^)]+\.lean)\) \|/.exec(line);
    if (!match) throw new Error(`A row of the model map links no Lean file of SpoonbillCore: ${line}`);
    return match[1];
  });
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

/**
 * What ends a declaration without starting one: a command of another kind.
 * An error in such a line is in no declaration.
 */
const boundary = new RegExp(
  '^(?:#|(?:end|namespace|section|open|variable|universe|import|deriving|attribute|set_option|mutual|' +
  'macro|syntax|notation|infix|infixl|infixr|prefix|postfix|elab|initialize)(?![\\w.]))');

/** A line that holds attributes alone. They belong to the declaration below them. */
const attributesAlone = /^(?:@\[[^\]]*\]\s*)+$/;

/**
 * The declarations of a source, given its structure: the kind, the name, and
 * where each starts and ends. A declaration starts at its attributes and ends
 * where the next one starts, or at a command of another kind.
 */
export function declarations(code) {
  const found = [];
  let offset = 0;
  let attributes = null;
  for (const line of code.split('\n')) {
    const match = head.exec(line);
    const alone = !match && attributesAlone.test(line);
    const open = found.length > 0 && found[found.length - 1].to === undefined;
    if (open && (match || alone || boundary.test(line))) found[found.length - 1].to = offset;
    if (match) found.push({kind: match[1], name: match[2], from: attributes ?? offset});
    if (alone) attributes ??= offset;
    else if (match || line.trim() !== '') attributes = null;
    offset += line.length + 1;
  }
  if (found.length > 0 && found[found.length - 1].to === undefined) found[found.length - 1].to = code.length;
  return found;
}

/**
 * The theorems that hold a failing line. Each error of a build belongs to the
 * declaration that its line is in, whatever its kind: an error inside a
 * structure or a definition is no broken proof, also when a theorem stands
 * above that. An error in a command between two declarations belongs to
 * neither, and a comment holds no declaration. Lean puts some errors at the
 * documentation comment of a declaration, which stands above its head: such
 * an error, like one at a blank line, is read at the next line that holds
 * code. `sourceOf` gives the text of a file of the library.
 */
export function brokenTheorems(output, sourceOf) {
  const names = [];
  const read = new Map();
  for (const [, file, line] of plain(output).matchAll(/error: (SpoonbillCore\/[A-Za-z0-9/]+\.lean):(\d+):\d+/g)) {
    if (!read.has(file)) {
      const text = sourceOf(file);
      const starts = [0];
      for (let at = text.indexOf('\n'); at >= 0; at = text.indexOf('\n', at + 1)) starts.push(at + 1);
      const code = structure(text);
      read.set(file, {starts, code, found: declarations(code)});
    }
    const {starts, code, found} = read.get(file);
    // A comment is blank in `code`, so an error at a comment moves down to the declaration below it.
    // Lean counts lines from 1: a line 0, like a line past the end, stays in no declaration.
    let index = Number(line) - 1;
    while (index >= 0 && index < starts.length && code.slice(starts[index], starts[index + 1] ?? code.length).trim() === '') index++;
    const at = starts[index];
    const inside = found.find(one => one.from <= at && at < one.to);
    if (inside && (inside.kind === 'theorem' || inside.kind === 'lemma') && !names.includes(inside.name)) names.push(inside.name);
  }
  return names;
}
