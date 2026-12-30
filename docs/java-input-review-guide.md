# Reviewing Java input reads

The old reader used `available()` to decide when to end a stream. A pipe
can report zero while its producer is still working. A short read also
made the reader try to fill the rest of the buffer, even after EOF.

## What to inspect on GitHub

1. In [JavaIO](../modules/effect/src/main/scala/spoonbill/effect/io/JavaIO.scala),
   follow a single pull. The estimate affects allocation only. A positive
   read produces exactly that many bytes, `-1` ends the stream, and an
   invalid count fails the read. An invalid chunk size fails synchronously
   before ownership transfers. The existing `unfoldResource` owns closure.
   The default Java bulk reader can wait for every requested byte. When
   nothing is ready, ask for one. `InflaterInputStream` has its own bulk
   reader and a one-bit readiness estimate, so it gets up to 8 KiB.
2. In [JavaIOSpec](../modules/effect/src/test/scala/spoonbill/effect/io/JavaIOSpec.scala),
   the waiting input depends on `pull()` first returning its Future. A
   short read must reach the consumer without waiting for another read.
3. In [ExecutionContextSpec](../interop/ce2/src/test/scala/spoonbill/cats/ExecutionContextSpec.scala),
   the same Cats Effect 2 pull runs three times. It must return consecutive
   bytes, then EOF. `delayAsync` defers submission to `Effect.blocking`
   even when that method creates an eager Future. The adapter receives
   `ExecutionContext.global` and may use its own blocking executor.

Reads can now wait for a producer. Use the input's own timeout when
needed. This change does not add a timeout or guarantee that closing a
particular Java input will interrupt an in-flight read.
An input that never advertises data may deliver one byte per pull.

## Run locally

```sh
git diff origin/main...HEAD -- modules/effect interop/ce2
nix develop --no-write-lock-file --command sbt --batch --supershell=false \
  -Dsbt.server.autostart=false \
  'effect/testOnly spoonbill.effect.io.JavaIOSpec' \
  'ce2/testOnly spoonbill.cats.ExecutionContextSpec' \
  'standalone/testOnly spoonbill.standalone.StandaloneDownloadSpec'
```

## Reproductions

The same 100,000-byte sequence went through six sources. Each byte was
checked in order. Chunk counts vary with producer timing.

| Input | Main at `a9800015` | With the fix |
| --- | --- | --- |
| File and byte array | Complete | Complete |
| Gzip | Complete in 100,000 chunks | Complete in 14 chunks |
| Two concatenated inputs | 60,000 bytes | Complete |
| HTTP body sent in five parts | 0 bytes | Complete |
| Process output sent in five parts | 0 bytes | Complete |

Seven of eight new Java reader tests failed on the old implementation.
The overestimated input caused an out-of-bounds read after EOF.
In an additional test the producer waited for acknowledgment of byte one.
The first fix requested at least 8 KiB whenever the limit permitted it
and stalled on both the zero-byte and one-byte estimates. Respecting
positive estimates alone still stalled at zero. Requesting one byte
at zero fixed both cases and preserved the gzip result above.

In a separate trial, submitting blocking work directly without
`delayAsync` caused Cats Effect 2 to return byte 1 twice. The final
code passed all nine reader cases, both Cats Effect 2 execution
context cases and all four standalone download cases.
