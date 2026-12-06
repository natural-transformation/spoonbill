// Drops every condition in the Scala sources of modules/core, one at a time,
// and runs the model check. Every drop must make the check fail: then some
// row of a decision table depends on that condition alone.
//
// The drops are generated from the sources, not listed by hand:
//
//   a && b && c                 ->  each of a, b and c becomes `true`
//   a || b                      ->  each of a and b becomes `false`
//   if (c), a guard `if c`,
//   Option.when(c), Either.cond(c, …),
//   def f: Boolean = c,
//   def f: Boolean = x match {
//     case p => c }             ->  c becomes `true`, and `false`
//   require(c, …)               ->  c becomes `true`
//   .exists(f), .forall(f),
//   .filter(f)                  ->  f answers `true` for everything, and `false`
//
// The last three lines apply where c is one condition. Where it is a chain of
// `&&` or `||`, the first two lines drop its parts.
//
// Comments are skipped. Every drop is made in a copy of the repository under
// target/core-formal: the sources of the checkout are never written.
//
// First print the tables (scripts/verify-core-formal.sh does), then:
//
//   nix develop --no-write-lock-file --command \
//     node misc/core-formal-probes/condition-sweep.mjs
//
// probe-kit.mjs says what `--list`, `--shard 1/3` and numbers do, and what
// each outcome means. Shards can run side by side: each has a copy of its own.
import {readFileSync} from 'node:fs';
import {run} from './probe-kit.mjs';
import {change, scalaFiles, structure} from './scala-source.mjs';

/** For each bracket of the code, the position of its partner. */
function brackets(code) {
  const partner = new Map();
  const open = [];
  for (let at = 0; at < code.length; at++) {
    if ('([{'.includes(code[at])) open.push(at);
    else if (')]}'.includes(code[at]) && open.length > 0) {
      const from = open.pop();
      partner.set(from, at);
      partner.set(at, from);
    }
  }
  return partner;
}

/** A line that ends like this goes on in the next line. */
const goesOn = /(&&|\|\||=>|[=(,{\[+\-*\/:.!<>])$/;

/**
 * Walks forward from `from`, over whole bracket groups, to the first position
 * where `ends` holds or the enclosing bracket closes.
 */
function forward(code, partner, from, ends) {
  let at = from;
  while (at < code.length) {
    if ('([{'.includes(code[at])) {
      at = (partner.get(at) ?? at) + 1;
    } else if (')]}'.includes(code[at]) || ends(at)) {
      return at;
    } else {
      at++;
    }
  }
  return code.length;
}

/** The same, backward: the position after the first one where `starts` holds or the enclosing bracket opens. */
function backward(code, partner, from, starts) {
  let at = from;
  while (at >= 0) {
    if (')]}'.includes(code[at])) {
      at = (partner.get(at) ?? at) - 1;
    } else if ('([{'.includes(code[at]) || starts(at)) {
      return at + 1;
    } else {
      at--;
    }
  }
  return 0;
}

/** Whether a line ends at the line break `at`, and no expression goes on over it. */
function lineEnds(code, at) {
  const before = code.slice(code.lastIndexOf('\n', at - 1) + 1, at).trimEnd();
  const next = code.slice(at + 1).trimStart();
  return !goesOn.test(before) && !/^(\.(?!\.)|&&|\|\|)/.test(next);
}

/** Where the part of a chain that ends before the operator at `operator` starts. */
function partStart(code, partner, operator, ofAnd) {
  return backward(code, partner, operator - 1, at => {
    const unit = code[at];
    if (unit === ',' || unit === ';') return true;
    if (unit === '|' && code[at - 1] === '|') return true;
    if (unit === '&' && code[at - 1] === '&') return ofAnd;
    if (unit === '>' && code[at - 1] === '=') return true;
    // The `=` of a definition, not of `==`, `!=`, `<=`, `>=` or `=>`.
    if (unit === '=' && !'=!<>'.includes(code[at - 1]) && !'=>'.includes(code[at + 1] ?? ' ')) return true;
    if (/[a-z]/.test(unit) && !/\w/.test(code[at + 1] ?? ' ') &&
      /(?<![\w.])(if|else|then|return|yield|case|do|while)$/.test(code.slice(Math.max(0, at - 12), at + 1))) return true;
    return unit === '\n' && lineEnds(code, at);
  });
}

/** Where the part of a chain that starts after the operator ends. */
function partEnd(code, partner, from, ofAnd) {
  return forward(code, partner, from, at => {
    const unit = code[at];
    if (unit === ',' || unit === ';') return true;
    if (unit === '|' && code[at + 1] === '|') return true;
    if (unit === '&' && code[at + 1] === '&') return ofAnd;
    if (unit === '=' && code[at + 1] === '>') return true;
    if (/[a-z]/.test(unit) && !/[\w.]/.test(code[at - 1] ?? ' ') &&
      /^(else|then|yield|match|do)\b/.test(code.slice(at, at + 6))) return true;
    return unit === '\n' && lineEnds(code, at);
  });
}

/** Whether the code from `from` to `to` is one condition: no `&&` and no `||` outside its brackets. */
function single(code, partner, from, to) {
  for (let at = from; at < to; at++) {
    if ('([{'.includes(code[at])) at = partner.get(at) ?? at;
    else if (code.startsWith('&&', at) || code.startsWith('||', at)) return false;
  }
  return true;
}

/** Every drop of one source, given its text. */
export function drops(text, path = 'Source.scala') {
  const code = structure(text);
  const partner = brackets(code);
  const found = new Map();
  const add = (start, end, replacement) => {
    let [from, to] = [start, end];
    while (from < to && /\s/.test(code[from])) from++;
    while (to > from && /\s/.test(code[to - 1])) to--;
    const was = text.slice(from, to);
    if (from < to && was !== replacement) found.set(`${from}:${to}:${replacement}`, {from, to, replacement});
  };
  const each = (pattern, use) => {
    for (const match of code.matchAll(pattern)) use(match, match.index);
  };

  // The parts of a chain: a part of `&&` becomes true, a part of `||` becomes false.
  each(/&&|\|\|/g, (match, at) => {
    const ofAnd = match[0] === '&&';
    const replacement = ofAnd ? 'true' : 'false';
    add(partStart(code, partner, at, ofAnd), at, replacement);
    add(at + 2, partEnd(code, partner, at + 2, ofAnd), replacement);
  });

  // One condition on its own.
  const whole = (from, to, replacements) => {
    if (single(code, partner, from, to)) for (const replacement of replacements) add(from, to, replacement);
  };
  const inside = open => [open + 1, partner.get(open) ?? open + 1];
  each(/(?<![\w.])if\s*\(/g, (match, at) => whole(...inside(at + match[0].length - 1), ['true', 'false']));
  each(/(?<![\w.])if[ \t]+(?=[^\s(])/g, (match, at) => {
    const from = at + match[0].length;
    whole(from, forward(code, partner, from, end => code.startsWith('=>', end) || code[end] === '\n'), ['true', 'false']);
  });
  each(/\bOption\.when\s*\(/g, (match, at) => whole(...inside(at + match[0].length - 1), ['true', 'false']));
  each(/(?<![\w.])(require|Either\.cond)\s*\(/g, (match, at) => {
    const [from, close] = inside(at + match[0].length - 1);
    const to = Math.min(close, forward(code, partner, from, end => code[end] === ','));
    whole(from, to, match[1] === 'require' ? ['true'] : ['true', 'false']);
  });
  each(/:\s*Boolean\s*=(?![=>])/g, (match, at) => {
    // The result of a `def` or a `val`, not the default value of a parameter.
    const head = code.slice(0, at).trimEnd();
    if (!head.endsWith(')') && !/\b(def|val)\s+\w+$/.test(head)) return;
    const from = at + match[0].length;
    const to = forward(code, partner, from, end => code[end] === ',' || code[end] === ';' ||
      (code[end] === '\n' && lineEnds(code, end)));
    const body = code.slice(from, to).trim();
    if (!body.startsWith('{') && !/(?<![\w.])(if|match)\b/.test(body)) whole(from, to, ['true', 'false']);
    // A result that is one `match`: each arm that is one condition, and not a plain answer.
    const matched = /^[\w.]+\s+match\s*\{/.exec(body);
    if (!matched) return;
    const open = code.indexOf('{', from);
    const close = partner.get(open) ?? open;
    let cursor = open + 1;
    while (cursor < close) {
      const arrow = forward(code, partner, cursor, end => code.startsWith('=>', end));
      if (arrow >= close) break;
      const armEnd = forward(code, partner, arrow + 2, end =>
        code.startsWith('case', end) && !/[\w.]/.test(code[end - 1] ?? ' ') && !/\w/.test(code[end + 4] ?? ' '));
      if (!/^(true|false)$/.test(code.slice(arrow + 2, armEnd).trim())) whole(arrow + 2, armEnd, ['true', 'false']);
      cursor = armEnd;
    }
  });

  // The test of `exists`, `forall` and `filter`: it answers the same for everything.
  each(/\.(exists|forall|filter|filterNot)\s*\(/g, (match, at) => {
    const [from, close] = inside(at + match[0].length - 1);
    const arrow = forward(code, partner, from, end => code.startsWith('=>', end));
    if (arrow < close) whole(arrow + 2, close, ['true', 'false']);
    else for (const answer of ['true', 'false']) add(from, close, `_ => ${answer}`);
  });

  return [...found.values()]
    .sort((left, right) => left.from - right.from || left.to - right.to || left.replacement.localeCompare(right.replacement))
    .map(one => {
      const was = text.slice(one.from, one.to).replace(/\s+/g, ' ');
      const short = was.length > 70 ? `${was.slice(0, 70)}…` : was;
      return change(path, text, one.from, one.to, one.replacement, `${short} -> ${one.replacement}`);
    });
}

// import.meta.main holds when node was started with this file, also through a link (such as /tmp on macOS),
// where process.argv[1] and the URL of this module name different paths.
if (import.meta.main) {
  await run(scalaFiles().flatMap(path => drops(readFileSync(path, 'utf8'), path)), 'drop', 'condition-sweep');
}
