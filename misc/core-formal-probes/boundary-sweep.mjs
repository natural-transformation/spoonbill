// Moves every bound in the Scala sources of modules/core by one step, one at
// a time, and runs the model check. Every move must make the check fail: then
// some row of a decision table stands exactly at that bound.
//
// The moves are generated from the sources, not listed by hand:
//
//   a >= b            ->  a > b          a <= b           ->  a < b
//   a > b             ->  a >= b         a < b            ->  a <= b
//   a.isAfter(b)      ->  a >= b         a.isBefore(b)    ->  a <= b
//   a whole number beside a comparison   ->  one more, one less
//   a `val` that is one whole number     ->  one more, one less
//   Duration.ofMinutes(5) and the like   ->  one more, one less
//   {m,n} or {n} in a pattern            ->  each number one more, one less
//   a character beside a comparison      ->  the next one, the one before
//   Long.MaxValue, Int.MaxValue          ->  one less
//   any other whole number in the code   ->  one more, one less
//
// The last line takes the numbers of the arithmetic: the step of a counter,
// the rounding of a threshold, an index into a text. Default values of
// parameters are not bounds and stay as they are. Neither is the version of a
// class's serialized form, `@SerialVersionUID(1L)`: it names a format, and no
// table writes one. Comments are skipped.
//
// Every move is made in a copy of the repository under target/core-formal:
// the sources of the checkout are never written.
//
// First print the tables (scripts/verify-core-formal.sh does), then:
//
//   nix develop --no-write-lock-file --command \
//     node misc/core-formal-probes/boundary-sweep.mjs
//
// probe-kit.mjs says what `--list`, `--shard 1/3` and numbers do, and what
// each outcome means. Shards can run side by side: each has a copy of its own.
import {readFileSync} from 'node:fs';
import {run} from './probe-kit.mjs';
import {change, scalaFiles, stretches} from './scala-source.mjs';

/** The index of the bracket that closes the one at `open`. */
function closing(text, open) {
  let depth = 0;
  for (let at = open; at < text.length; at++) {
    if (text[at] === '(') depth++;
    else if (text[at] === ')' && --depth === 0) return at;
  }
  throw new Error(`No closing bracket after ${open}`);
}

const stricter = {'>=': '>', '<=': '<', '>': '>=', '<': '<='};

/** Every move of one source, given its text. */
export function moves(text, path = 'Source.scala') {
  const found = [];
  const moved = new Set();
  const add = (from, to, replacement, note) => {
    moved.add(from);
    found.push(change(path, text, from, to, replacement, note));
  };
  for (const stretch of stretches(text)) {
    const part = text.slice(stretch.from, stretch.to);
    const each = (pattern, use) => {
      for (const match of part.matchAll(pattern)) use(match, stretch.from + match.index);
    };
    if (stretch.kind === 'code') {
      // An ordered comparison, made strict or made to include its bound.
      each(/(?<=\s)(>=|<=|>|<)(?=\s)/g, (match, at) => add(at, at + match[0].length, stricter[match[0]]));
      // A comparison of two instants: `isAfter` and `isBefore` are strict.
      each(/\.(isAfter|isBefore)\(/g, (match, at) => {
        const open = at + match[0].length - 1;
        const end = closing(text, open);
        const sign = match[1] === 'isAfter' ? '>=' : '<=';
        add(at, end + 1, `.compareTo${text.slice(open, end + 1)}.${sign}(0)`, `${match[1]} -> ${sign}`);
      });
      // A whole number beside a comparison, on either side of it.
      const number = (digits, suffix, at) => {
        for (const step of [1n, -1n]) add(at, at + digits.length + suffix.length, `${BigInt(digits) + step}${suffix}`);
      };
      each(/(?<=\s(?:>=|<=|>|<|==|!=)\s+)(\d+)(L?)\b/g, (match, at) => number(match[1], match[2], at));
      each(/(?<![\w.])(\d+)(L?)(?=\s+(?:>=|<=|>|<)\s)/g, (match, at) => number(match[1], match[2], at));
      // A bound with a name: a `val` that is one whole number, or a duration of so many units.
      each(/(?<=\bval\s+\w+\s*:\s*[\w.]+\s*=\s*)(\d+)(L?)(?=[ \t]*$)/gm, (match, at) => number(match[1], match[2], at));
      each(/(?<=\bDuration\.of\w+\()(\d+)(?=\))/g, (match, at) => number(match[1], '', at));
      // The last value of a counter.
      each(/\b(Long|Int)\.MaxValue\b/g, (match, at) =>
        add(at, at + match[0].length, `(${match[0]} - 1${match[1] === 'Long' ? 'L' : ''})`));
      // Any other whole number, except the default value of a parameter: `name: Type = 80`
      // before a comma, a closing bracket or the end of the line; and except the version of a
      // serialized form, the number of `@SerialVersionUID(1L)`.
      each(/(?<![\w.])(\d+)(L?)\b(?!\.\d)/g, (match, at) => {
        const before = text.slice(text.lastIndexOf('\n', at) + 1, at);
        const typed = /\w\s*:\s*[\w.\[\]]+\s*=\s*$/.test(before);
        const alone = /^[ \t]*([,)]|\r?\n|$)/.test(text.slice(at + match[0].length));
        const version = /@SerialVersionUID\(\s*-?\s*$/.test(before);
        if (!moved.has(at) && !(typed && alone) && !version) number(match[1], match[2], at);
      });
    } else if (/^'[^\\']'$/.test(part)) {
      // A character beside an ordered comparison: the next character, and the one before.
      const before = /(>=|<=|>|<)\s$/.test(text.slice(Math.max(0, stretch.from - 4), stretch.from));
      const after = /^\s(>=|<=|>|<)\s/.test(text.slice(stretch.to, stretch.to + 4));
      if (before || after) {
        for (const step of [1, -1]) {
          const code = (part.charCodeAt(1) + step).toString(16).padStart(4, '0');
          add(stretch.from, stretch.to, `'\\u${code}'`);
        }
      }
    } else {
      // The bounds of a repetition in a pattern: `{m,n}` or `{n}`. `${...}` is an interpolation.
      each(/(?<!\$)\{(\d+)(?:,(\d+))?\}/g, (match, at) => {
        const [low, high] = [Number(match[1]), match[2] === undefined ? undefined : Number(match[2])];
        const variants = high === undefined
          ? [[low + 1], [low - 1]]
          : [[low + 1, high], [low - 1, high], [low, high + 1], [low, high - 1]];
        for (const variant of variants) {
          if (variant[0] >= 0 && (variant.length === 1 || variant[0] <= variant[1])) {
            add(at, at + match[0].length, `{${variant.join(',')}}`);
          }
        }
      });
    }
  }
  // In the order of the source, so that the moves of one line stand together.
  return found.sort((left, right) => left.from - right.from || left.note.localeCompare(right.note));
}

// import.meta.main holds when node was started with this file, also through a link (such as /tmp on macOS),
// where process.argv[1] and the URL of this module name different paths.
if (import.meta.main) {
  await run(scalaFiles().flatMap(path => moves(readFileSync(path, 'utf8'), path)), 'move', 'boundary-sweep');
}
