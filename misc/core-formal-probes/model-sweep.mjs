// Drops every condition in the Lean models of modules/core/formal, one at a
// time, and moves every bound by one step. Then it builds the library. Every
// change must break a proof: then some theorem depends on that condition, or
// on that bound, alone.
//
// A condition that no theorem depends on is a rule of the model that the
// catalogue of invariants does not state. So this probe looks for invariants
// that are missing, where condition-sweep.mjs looks for rows that are.
//
// The changes are generated from the definitions of the model files, not
// listed by hand:
//
//   a ∧ b ∧ c            ->  each of a, b and c becomes `True`
//   a ∨ b                ->  each of a and b becomes `False`
//   if c then,
//   decide (c)           ->  c becomes `True`, and `False`
//   a < b, a ≤ b         ->  `≤` and `<`
//   a ≤ 80, 0 < a,
//   def bound : Nat := 3 + 1 + 128 + 60
//                        ->  each number one more, and one less unless it is 0
//
// The lines on `if` and `decide` apply where c is one condition. Where it is a
// chain of `∧` or `∨`, the first two lines drop its parts.
//
// Theorems, instances and structures are left as they are, and so are the
// tables: only a definition of a model file is changed. Every change is made
// in a copy of the Lean project under target/core-formal.
//
//   nix develop --no-write-lock-file --command \
//     node misc/core-formal-probes/model-sweep.mjs
//
// lean-kit.mjs says what `--list`, `--shard 1/3` and numbers do, and what each
// outcome means. Shards can run side by side: each has a copy of its own.
import {readFileSync} from 'node:fs';
import {run} from './lean-kit.mjs';
import {declarations, modelFiles, structure} from './lean-source.mjs';
import {change} from './scala-source.mjs';

const opening = '([{⟨';
const closing = ')]}⟩';

/** For each bracket of the code, the position of its partner. */
function brackets(code) {
  const partner = new Map();
  const open = [];
  for (let at = 0; at < code.length; at++) {
    if (opening.includes(code[at])) open.push(at);
    else if (closing.includes(code[at]) && open.length > 0) {
      const from = open.pop();
      partner.set(from, at);
      partner.set(at, from);
    }
  }
  return partner;
}

/** A line that ends like this goes on in the next line. */
const goesOn = /(∧|∨|→|↔|=|≠|≤|<|≥|>|\+|-|\*|:=|,|\(|\[|\{|⟨|=>|then|else|:)$/;

/** A word that ends an expression where it stands. */
const keyword = /^(if|then|else|fun|match|with|let|do|in|have|show|from|at|by|where)$/;

/** Whether a line ends at the line break `at`, and no expression goes on over it. */
function lineEnds(code, at) {
  const before = code.slice(code.lastIndexOf('\n', at - 1) + 1, at).trimEnd();
  const next = code.slice(at + 1).trimStart();
  return !goesOn.test(before) && !/^(∧|∨|→|↔|=|≠|≤|<|≥|>|\+|-(?!-)|\*|\)|\]|\}|⟩|then|else)/.test(next);
}

/** The word that ends at `at`, or that starts there, if one does. */
const wordEndingAt = (code, at) => (/[A-Za-z_]/.test(code[at]) && !/[\w.']/.test(code[at + 1] ?? ' ')
  ? /([A-Za-z_][\w']*)$/.exec(code.slice(Math.max(0, at - 12), at + 1))?.[1] : undefined);
const wordStartingAt = (code, at) => (/[A-Za-z_]/.test(code[at]) && !/[\w.']/.test(code[at - 1] ?? ' ')
  ? /^([A-Za-z_][\w']*)/.exec(code.slice(at, at + 12))?.[1] : undefined);

/** Where the part of a chain that ends before the operator at `operator` starts. */
function partStart(code, partner, operator, ofAnd, floor) {
  let at = operator - 1;
  while (at >= floor) {
    const unit = code[at];
    if (closing.includes(unit)) { at = (partner.get(at) ?? at) - 1; continue; }
    if (opening.includes(unit)) return at + 1;
    if (',∨→↔|'.includes(unit) || (unit === '∧' && ofAnd)) return at + 1;
    if ((unit === '=' && code[at - 1] === ':') || (unit === '>' && code[at - 1] === '=')) return at + 1;
    // The colon of a type, not of `:=` or `::`.
    if (unit === ':' && code[at + 1] !== '=' && code[at + 1] !== ':' && code[at - 1] !== ':') return at + 1;
    if (keyword.test(wordEndingAt(code, at) ?? '')) return at + 1;
    if (unit === '\n' && lineEnds(code, at)) return at + 1;
    at--;
  }
  return floor;
}

/**
 * Where the expression that starts at `from` ends. A quantifier or a function
 * goes on to the end of its bracket: its comma and the operators of its body
 * are its own.
 */
function partEnd(code, partner, from, ofAnd, ceiling) {
  const binds = /^\s*(∀|∃|λ|fun(?![\w.']))/.test(code.slice(from, from + 40));
  let at = from;
  while (at < ceiling) {
    const unit = code[at];
    if (opening.includes(unit)) { at = (partner.get(at) ?? at) + 1; continue; }
    if (closing.includes(unit)) return at;
    if (!binds && (',∨→↔|'.includes(unit) || (unit === '∧' && ofAnd) || (unit === '=' && code[at + 1] === '>'))) return at;
    if (unit === ':' && code[at + 1] === '=') return at;
    if (keyword.test(wordStartingAt(code, at) ?? '') && !(binds && at < from + 6)) return at;
    if (unit === '\n' && lineEnds(code, at)) return at;
    at++;
  }
  return ceiling;
}

/** Whether the code from `from` to `to` is one condition: no `∧` and no `∨` outside its brackets. */
function single(code, partner, from, to) {
  for (let at = from; at < to; at++) {
    if (opening.includes(code[at])) at = partner.get(at) ?? at;
    else if (code[at] === '∧' || code[at] === '∨') return false;
  }
  return true;
}

/** The definitions of a model file: the only declarations that this probe changes. */
const definitions = code => declarations(code).filter(one => one.kind === 'def' || one.kind === 'abbrev');

/** The changes of one file, in the order of the source, as the kit wants them. */
function listed(found, text, path) {
  return [...found.values()]
    .sort((left, right) => left.from - right.from || left.to - right.to || left.replacement.localeCompare(right.replacement))
    .map(one => {
      const was = text.slice(one.from, one.to).replace(/\s+/g, ' ');
      const short = was.length > 70 ? `${was.slice(0, 70)}…` : was;
      return change(path, text, one.from, one.to, one.replacement, `${short} -> ${one.replacement}`);
    });
}

/** Every drop of one model file, given its text. */
export function drops(text, path = 'Model.lean') {
  const code = structure(text);
  const partner = brackets(code);
  const found = new Map();
  const add = (start, end, replacement) => {
    let [from, to] = [start, end];
    while (from < to && /\s/.test(code[from])) from++;
    while (to > from && /\s/.test(code[to - 1])) to--;
    const was = text.slice(from, to);
    if (from < to && was !== 'True' && was !== 'False') found.set(`${from}:${to}:${replacement}`, {from, to, replacement});
  };
  for (const definition of definitions(code)) {
    const whole = (from, to) => {
      if (single(code, partner, from, to)) for (const replacement of ['True', 'False']) add(from, to, replacement);
    };
    for (let at = definition.from; at < definition.to; at++) {
      // The parts of a chain: a part of `∧` becomes True, a part of `∨` becomes False.
      if (code[at] === '∧' || code[at] === '∨') {
        const ofAnd = code[at] === '∧';
        const replacement = ofAnd ? 'True' : 'False';
        add(partStart(code, partner, at, ofAnd, definition.from), at, replacement);
        add(at + 1, partEnd(code, partner, at + 1, ofAnd, definition.to), replacement);
      }
      // One condition on its own: `if c then`, but not `if h : c then`, whose proof the branches use.
      if (wordStartingAt(code, at) === 'if') {
        const to = partEnd(code, partner, at + 2, false, definition.to);
        if (wordStartingAt(code, to) === 'then' && !/^\s*[\w']+\s*:(?![=:])/.test(code.slice(at + 2, to))) whole(at + 2, to);
      }
      if (wordStartingAt(code, at) === 'decide' && /^decide\s*\($/.test(code.slice(at, code.indexOf('(', at) + 1))) {
        const open = code.indexOf('(', at);
        whole(open + 1, partner.get(open) ?? open + 1);
      }
    }
  }
  return listed(found, text, path);
}

/** Every move of a bound in one model file, given its text. */
export function moves(text, path = 'Model.lean') {
  const code = structure(text);
  const found = new Map();
  const add = (from, to, replacement) => found.set(`${from}:${to}:${replacement}`, {from, to, replacement});
  const number = (at, digits) => {
    add(at, at + digits.length, String(BigInt(digits) + 1n));
    if (BigInt(digits) > 0n) add(at, at + digits.length, String(BigInt(digits) - 1n));
  };
  for (const definition of definitions(code)) {
    const body = code.slice(definition.from, definition.to);
    const each = (pattern, use) => {
      for (const match of body.matchAll(pattern)) use(match, definition.from + match.index);
    };
    // A comparison is made strict, or loose.
    each(/(?<=\s)[<≤](?=\s)/g, (match, at) => add(at, at + 1, match[0] === '<' ? '≤' : '<'));
    each(/(?<=\s)[>≥](?=\s)/g, (match, at) => add(at, at + 1, match[0] === '>' ? '≥' : '>'));
    // A number beside a comparison.
    each(/(?<![\w.'])(\d+)(?=\s*[<≤>≥=≠]\s)/g, (match, at) => number(at, match[1]));
    each(/(?<=\s[<≤>≥=≠]\s*)(\d+)(?![\w.'])/g, (match, at) => number(at, match[1]));
    // A named bound: a definition whose whole value is numbers and sums.
    const named = /^[^\n]*:\s*(?:Nat|Int)\s*:=\s*([\d\s+*]+)$/.exec(body.trimEnd());
    if (named) {
      const start = definition.from + body.trimEnd().length - named[1].length;
      for (const match of named[1].matchAll(/\d+/g)) number(start + match.index, match[0]);
    }
  }
  return listed(found, text, path);
}

// import.meta.main holds when node was started with this file, also through a link (such as /tmp on macOS),
// where process.argv[1] and the URL of this module name different paths.
if (import.meta.main) {
  run(modelFiles().flatMap(path => {
    const text = readFileSync(path, 'utf8');
    return [...drops(text, path), ...moves(text, path)];
  }), 'change', 'model-sweep');
}
