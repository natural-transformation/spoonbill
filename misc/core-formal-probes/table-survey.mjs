// How the probe of the tables reads a printed decision table: the parts of a
// cell, and for each part whether two rows differ in it alone and are
// answered differently.

/**
 * The separators of the text form, from the outermost to the innermost. A
 * record of a table joins its values with one of them, and a record inside it
 * with a later one: a grant is `id|binding|expiry|policy|state`, its binding
 * `subject,realm,…`, and its state `R:owner:mark`.
 */
const separators = ['|', '!', '~', ';', ',', '/', ':'];

/** A word in front of the values of a record, such as `ch` for a challenge or `Closed` for a closed phase. */
const word = text => /^\+?[A-Za-z]+$/.test(text);

/**
 * The parts of a cell: each value that stands alone, with its place. A place
 * is a path: `1/2/3` is the third value of the second value of the first
 * argument. A text starts with `'` and may hold any separator but `|` and
 * `~`, so it is one part. A record that starts with a word and `:` is known
 * by that word: `1/5/Closed/2` is the second value of a closed phase. The word
 * says which kind of record it is, so it is a step of the place and no value.
 */
export function parts(cell, place = '') {
  const inside = cell.includes("'") ? ['|', '~'] : separators;
  const separator = inside.find(one => cell.includes(one));
  if (separator === undefined) return [{place, value: cell}];
  const pieces = cell.split(separator);
  const under = place === '' ? '' : `${place}/`;
  if (separator === ':' && word(pieces[0])) {
    return pieces.slice(1).flatMap((piece, at) => parts(piece, `${under}${pieces[0]}/${at + 1}`));
  }
  return pieces.flatMap((piece, at) => parts(piece, `${under}${at + 1}`));
}

/** A value that is missing: `null`, an empty `Option`, or an `Option` that holds `null`. */
const missing = new Set(['null', '-', '+null']);
export const present = value => !missing.has(value);

/**
 * The code units of a text, or `undefined` for a value that is none. The
 * tables write a text as `'` and its units: a printable ASCII character other
 * than `%`, `|` and `~` stands for itself, any other unit is `%` and four
 * hexadecimal digits. A sign may stand in front: `+'/` is a present redirect,
 * and `['a` starts a set.
 */
export function unitsOf(value) {
  const quote = value.indexOf("'");
  if (quote < 0 || !/^[+[]*$/.test(value.slice(0, quote))) return undefined;
  const units = [];
  for (let at = quote + 1; at < value.length; at++) {
    if (value[at] === '%') {
      units.push(parseInt(value.slice(at + 1, at + 5), 16));
      at += 4;
    } else {
      units.push(value.charCodeAt(at));
    }
  }
  return units;
}

/** The ASCII characters: the ones that a text is asked about. */
const ascii = 128;

/** Characters as a reader can tell them apart: a range such as `0..9`, and a number for one that does not print. */
export function charactersText(units) {
  const show = unit => (unit > 32 && unit < 127 ? String.fromCharCode(unit) : `%${unit.toString(16).padStart(2, '0')}`);
  const ranges = [];
  for (const unit of units) {
    const last = ranges[ranges.length - 1];
    if (last && last[1] === unit - 1) last[1] = unit;
    else ranges.push([unit, unit]);
  }
  return ranges.map(([from, to]) => (from === to ? show(from) : `${show(from)}..${show(to)}`)).join(' ');
}

/**
 * Adds to `deciding` the characters that decide in one place of a text.
 * `texts` are the texts of rows that are equal but for this text, each with
 * the model's answer. `split` cuts a text into the one character and the
 * rest. A character decides when two texts with the same rest differ in it
 * and are answered differently. A text of one character is left out: its
 * first place is its last.
 */
function decidingCharacters(texts, split, deciding) {
  const byRest = new Map();
  for (const {units, answer} of texts) {
    if (units.length < 2) continue;
    const [unit, rest] = split(units);
    const key = rest.join(',');
    if (!byRest.has(key)) byRest.set(key, new Map());
    byRest.get(key).set(unit, answer);
  }
  for (const answers of byRest.values()) {
    if (new Set(answers.values()).size < 2) continue;
    // Two answers among these texts: each character stands beside one that is answered differently.
    for (const unit of answers.keys()) if (unit < ascii) deciding.add(unit);
  }
}

// Two sums over the parts of a row, each part weighted by its place. Taking
// one part out of a sum gives a key for "the row without this part".
const hashes = new Map();
function hashOf(text) {
  let found = hashes.get(text);
  if (found === undefined) {
    let first = 0x811c9dc5;
    let second = 0x01000193;
    for (let at = 0; at < text.length; at++) {
      const unit = text.charCodeAt(at);
      first = Math.imul(first ^ unit, 0x01000193);
      second = Math.imul(second + unit, 0x5bd1e995) ^ (second >>> 13);
    }
    found = [first | 0, second | 0];
    hashes.set(text, found);
  }
  return found;
}
const weight = (hash, at) => Math.imul(hash ^ Math.imul(at + 1, 0x9e3779b1), 0x85ebca6b) | 0;

const states = ['one value', 'never decides', 'decides'];

/** The rows of one operation, by the places of their inputs. Rows of one form can be compared part by part. */
function formsOf(rows) {
  const forms = new Map();
  for (const cells of rows) {
    const inputs = cells.slice(1, -1).flatMap((cell, at) => parts(cell, String(at + 1)));
    const form = inputs.map(one => one.place).join(' ');
    if (!forms.has(form)) forms.set(form, {places: inputs.map(one => one.place), entries: []});
    const flat = inputs.map(one => one.value);
    const adds = flat.map((value, at) => {
      const [first, second] = hashOf(value);
      return [weight(first, at), weight(second, at)];
    });
    const sums = adds.reduce(([first, second], [a, b]) => [(first + a) | 0, (second + b) | 0], [0, 0]);
    forms.get(form).entries.push({flat, adds, sums, answer: cells[cells.length - 1], cells});
  }
  return [...forms.values()];
}

/** Judges one place of one form: updates `part` with what the rows of that form show. */
function judgePlace(part, entries, index) {
  // Rows that are equal but for this part: a value and the model's answer for each.
  const groups = new Map();
  const sameButHere = (left, right) => left.flat.every((value, at) => at === index || value === right.flat[at]);
  for (const entry of entries) {
    const value = entry.flat[index];
    if (!present(value)) continue;
    part.values.add(value);
    if (part.example === null) part.example = [entry.cells];
    const units = unitsOf(value);
    if (units !== undefined) part.text = true;
    if (part.state === 2 && units === undefined) continue;
    const key = ((entry.sums[0] - entry.adds[index][0]) | 0) * 4294967296 +
      (((entry.sums[1] - entry.adds[index][1]) | 0) >>> 0);
    let chain = groups.get(key);
    if (chain === undefined) groups.set(key, chain = []);
    // Two rows can share a key by chance, so the rows themselves are compared.
    let group = chain.find(one => sameButHere(one.first, entry));
    if (group === undefined) chain.push(group = {first: entry, answers: new Map(), texts: []});
    if (units !== undefined) group.texts.push({units, answer: entry.answer});
    if (!group.answers.has(value)) group.answers.set(value, entry);
    if (group.answers.size > 1 && part.state < 2) {
      const other = [...group.answers.values()].find(one => one.answer !== entry.answer);
      if (other) {
        part.state = 2;
        part.example = [other.cells, entry.cells];
      } else if (part.state === 0) {
        part.state = 1;
        part.example = [group.first.cells, entry.cells];
      }
    }
  }
  for (const chain of groups.values()) {
    for (const group of chain) {
      if (group.texts.length < 2) continue;
      decidingCharacters(group.texts, units => [units[0], units.slice(1)], part.first);
      decidingCharacters(group.texts, units => [units[units.length - 1], units.slice(0, -1)], part.last);
    }
  }
}

/**
 * Judges places that hold one value of a record: `decides` when two rows
 * differ in every place of the group and in nothing else, and are answered
 * differently; `never decides` when such rows exist and the answer stays;
 * `one value` when no such rows exist.
 */
function judgeGroup(group, forms) {
  let state = 'one value';
  for (const {places, entries} of forms) {
    const indexes = group.map(place => places.indexOf(place));
    if (indexes.some(index => index < 0)) continue;
    const inEvery = (left, right) => indexes.every(index =>
      present(left.flat[index]) && present(right.flat[index]) && left.flat[index] !== right.flat[index]);
    const buckets = new Map();
    for (const entry of entries) {
      const key = entry.flat.filter((_, at) => !indexes.includes(at)).join('\u0000');
      const bucket = buckets.get(key) ?? [];
      buckets.set(key, bucket);
      const beside = bucket.filter(other => inEvery(other, entry));
      if (beside.some(other => other.answer !== entry.answer)) return 'decides';
      if (beside.length > 0) state = 'never decides';
      bucket.push(entry);
    }
  }
  return state;
}

/**
 * The parts of the inputs of one operation, each with its state. `rows` are
 * the rows of the operation: its name, its arguments, and the model's answer.
 * A part is named by its place, which starts with the number of its argument.
 *
 * Two rows are compared when their inputs have the same places: a grant that
 * is reserved has an owner, and one that is available has none. A part is
 * judged over all the forms that hold it.
 *
 * `groups` are lists of places that hold one value of a record, so that none
 * of them can differ alone. Each group is judged as one part.
 */
export function survey(rows, groups = []) {
  const forms = formsOf(rows);
  const found = new Map();
  for (const {places, entries} of forms) {
    places.forEach((place, index) => {
      if (!found.has(place)) {
        found.set(place, {state: 0, values: new Set(), example: null, text: false, first: new Set(), last: new Set()});
      }
      judgePlace(found.get(place), entries, index);
    });
  }
  // A place that holds no present value is no part. Neither is a word that
  // stands alone where other rows have a record of a kind: `A` for a grant
  // that is available, beside `R:owner:mark` for one that is reserved.
  const kinds = new Set();
  for (const place of found.keys()) {
    const steps = place.split('/');
    steps.forEach((step, at) => { if (word(step)) kinds.add(steps.slice(0, at).join('/')); });
  }
  for (const [place, part] of found) {
    const alone = part.values.size === 1 && word([...part.values][0]) && kinds.has(place);
    if (part.values.size === 0 || alone) found.delete(place);
  }
  const never = deciding => Array.from({length: ascii}, (_, unit) => unit).filter(unit => !deciding.has(unit));
  return {
    parts: new Map([...found].map(([place, part]) => [place, {
      state: states[part.state], values: [...part.values], example: part.example,
      // For a text: the ASCII characters that never decide a row in its first place, and in its last.
      characters: part.text ? {first: never(part.first), last: never(part.last)} : undefined,
    }])),
    together: new Map(groups.map(group => [group.join('+'), judgeGroup(group, forms)])),
  };
}

/** The rows of a table, by operation. */
export function operationsOf(text) {
  const byOperation = new Map();
  for (const line of text.split('\n')) {
    if (line === '') continue;
    const cells = line.split('\t');
    if (!byOperation.has(cells[0])) byOperation.set(cells[0], []);
    byOperation.get(cells[0]).push(cells);
  }
  return byOperation;
}
