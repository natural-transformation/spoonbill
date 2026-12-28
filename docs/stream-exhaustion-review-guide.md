# Review guide for stream exhaustion

## Start with the failures

With the Future instance at #160, mapping the numbers 1, 2 and 3 to
three letters each gave just `1a,1b,1c` with `flatMapConcat`. A merge of
width two gave six letters. Both returned success. Mapping an empty
outer stream overflowed the stack with Future. With ZIO, Cats Effect
or Monix the empty case could instead loop without completing.
Joining two file streams with `++`
tried to read the first file again after EOF and raised `Stream closed`.

A separate standalone probe sent a file with explicit chunked framing.
The client got all the bytes, including the final chunk. The server then
read the closed file again and closed the connection. With the stream
fix, the next request on that socket completed. A body in memory worked
on both versions.

## Follow the decisions

1. [Stream.flatMapMerge](../modules/effect/src/main/scala/spoonbill/effect/Stream.scala)
   defers the mapper through the supplied effect. The shared
   [merge model](../modules/effect/src/main/scala/spoonbill/effect/StreamMergeMachine.scala)
   distinguishes the end of one child from the end of the outer stream.
   Width one drains each child. Wider merges rotate and refill slots.
   A nonpositive width fails at construction. The cost of short children
   in [wide merges](stream-skips-review-guide.md#wide-merges-with-short-children)
   also applies here.
2. [StreamConcatMachine](../modules/effect/src/main/scala/spoonbill/effect/StreamConcatMachine.scala)
   chooses whether to read, advance or stop. Only an observed EOF ends an
   input. [StreamConcat](../modules/effect/src/main/scala/spoonbill/effect/StreamConcat.scala)
   stores input handles in order. A joined stream and a longer join built
   from it have separate positions but share the observed ends of their
   common inputs, whether the join grows on the left or on the right.
   A failed pull keeps the same input selected. Repeating a bare
   one-shot source as `file ++ file` cannot rewind it.
3. Repeated runs of one lazy pull choose the current input when they
   execute. A join using a different effect retains its own operations.
   All streams here assume a single consumer. Joining a stream does not
   make sharing concurrent pulls safe. Direct chains of `++` using one
   effect flatten when composed. A wrapper whose `pull` constructs the
   next page, a `map` between joins or a differently owned right join
   keeps its own call stack. Deep synchronous delegation can still
   overflow, especially across many empty pages.
4. Cancellation of a concatenation still reaches both sides from left
   to right, including any input that already returned EOF. A merge
   still cancels only the outer source. This means an active file child
   may stay open after cancellation. A separate control on the #160
   build counted 14 open files before 500 interrupted transfers, 121
   afterwards and 14 after a forced collection. Releasing in-flight
   children safely requires a separate ownership rule. Do not rely on
   collection for timely cleanup.
5. Each materialization of `Stream.emits` acquires its own iterator. A
   canceled pull stops before asking the iterator for another value.

## Experiments

- An initial binary implementation recorded the current side and stopped
  reading files past EOF. Its nested delayed pulls overflowed a 512 KiB
  stack on 2,000 one-element inputs, where the original completed.
  Flattening joins with the same effect fixed this regression. The
  retained implementation delivered 25,000 ordered inputs on a 32 MiB
  heap and 512 KiB stack.
- The empty-chunk diagnostic timed out after ten seconds on both #160
  and the first fix. The source was a linked list. Computing its length
  and indexing it for every pull repeatedly traversed that list. With
  65,536 empty chunks before one value, a longer run took 15,605 ms
  for the list and 46 ms for a vector. With the iterator the same
  inputs took 20 ms and 76 ms respectively. These are single runs.
  A separate composed Future inside a running parasitic batch passed
  five million inputs with a 32 MiB heap and 512 KiB stack.
- The [36 matched JVM trials](../misc/stream-operator-cost/skip/iterator.jsonl)
  compare the flat join build before and after the iterator change with
  the [same fixture and runner](stream-skips-review-guide.md#repeat-the-operator-comparison).
  The table reports medians of three JVMs per version. Shared host load
  varied. The linked-list improvement does not generalize to every
  collection.

| Workload | CPU ns/output before → after | Bytes/output before → after |
| --- | ---: | ---: |
| Collect all | 32.46 → 34.09 | 173.09 → 173.12 |
| Collect half | 41.97 → 44.69 | 293.01 → 293.16 |
| One-item children | 76.38 → 74.48 | 557.40 → 557.43 |
| Four slots, 16 values per child | 40.08 → 42.57 | 202.15 → 207.87 |
| Unchunk groups of 16 | 32.47 → 30.04 | 181.57 → 182.89 |
| Alternating empty groups | 55.85 → 51.53 | 217.70 → 218.52 |

The two effect JAR SHA-256 digests, in order, were
`0c54b0f2895610492e5a43f0b44a88902b895532a202579a7764503a761276e3`
and `6795661913e6f682bc0a597c0db015157468ddc243e2ca42b001bda5e0f2ae7e`.
The fixture and dependencies match the [skip comparison](../misc/stream-operator-cost/skip/manifest.json).

### Additional review probes

The review probes exercised 462,286 random stream expressions and
560,570 programs with shared prefixes across built-in and composed
Futures, Cats Effect 2 and 3, ZIO 2 and Monix. The results matched the
list model with no pulls past EOF. A separate set of 4,000 cancellation
cases matched the original order and outcome on #160.

The reviewer's single-threaded join probe also found a cost for short
joins. The following are medians of five reads after four warmups in
one JVM per version, with stream construction outside the measurement.
The comparison used `761a345b` and the merged review builds at
`6473dd7d` and `ab1fc811`. The two-input case gains a traversal and
per-pull effect handling. Longer chains avoid repeated visits to
completed streams.

| Inputs | CPU ns/value before → after | Bytes/value before → after |
| --- | ---: | ---: |
| One header and a million body values | 56.3 → 70.5 | 336 → 456 |
| A million values then an end marker | 57.9 → 70.4 | 336 → 456 |
| 100 inputs of 10,000 values | 1,967.3 → 69.4 | 8,175.8 → 439.8 |
| 1,000 singleton inputs | 19,579.0 → 431.0 | 80,238.2 → 774.1 |

These are diagnostic measurements on a shared machine, separate from
the matched iterator trials above.

## Run locally

```sh
nix develop --no-write-lock-file --command sbt --batch --supershell=false \
  -Dsbt.server.autostart=false \
  'effect/testOnly *StreamEndSpec *StreamSkipSpec *StreamMergeMachineSpec *StreamSpec *StreamReadySpec *StreamLoopSpec *FileWriteSpec' \
  'monix/testOnly *StreamEndTaskSpec *StreamSkipTaskSpec'
nix develop --no-write-lock-file --command node scripts/check-core-purity.mjs
```

[StreamEndSpec](../modules/effect/src/test/scala/spoonbill/effect/StreamEndSpec.scala)
checks the documented order, duplicate values, strict EOF readers,
failures, cancellation, lazy sequence traversal and deep joins.
[StreamEndTaskSpec](../interop/monix/src/test/scala/spoonbill/effect/StreamEndTaskSpec.scala)
executes a single Monix pull repeatedly to catch premature selection
and checks cancellation order when a lazy task actually runs.
