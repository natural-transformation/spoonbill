# Reviewing Java input reads

The old reader used `available()` to decide when to end a stream. A pipe
can report zero while its producer is still working. A short read also
made the reader try to fill the rest of the buffer, even after EOF.

## What to inspect on GitHub

1. In [JavaIO](../modules/effect/src/main/scala/spoonbill/effect/io/JavaIO.scala),
   follow a single pull. The estimate sets a request size. A positive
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
   even when that method creates an eager Future.
4. Future, Cats Effect 2 and Monix use a dedicated cached executor with
   daemon workers. A Cats Effect 2 continuation can resume on a reader
   thread. Cats Effect 3 and both ZIO versions use their native pools.
   A missing codec can throw a `LinkageError` on a worker. Translate it
   to an `IOException` with the original cause inside the read so the
   effect can complete and the resource owner can close the input.
5. In [InputExecutionSpec](../modules/effect/src/test/scala/spoonbill/effect/io/InputExecutionSpec.scala),
   follow two callers sharing one worker. Capture the context class
   loader on each submission to the reader executor. It stays installed
   through the read and inline callbacks. Restore the worker's previous
   loader even if the task changes it or throws.

Limit concurrent transfers. The cached pool has no fixed thread bound.
A waiting read can occupy a worker until the input responds. A client
disconnect or a call to `cancel()` may leave a read blocked. Set a
timeout on the input. Avoid `PipedInputStream` across long pauses
because the last reader thread can retire. For bulk sources that
always advertise zero, consider `BufferedInputStream` to avoid one
byte per pull. [FileIO.readBytes](../modules/effect/src/main/scala/spoonbill/effect/io/FileIO.scala)
uses this same reader.

## Run locally

```sh
git diff origin/main...HEAD -- modules/effect interop/ce2
nix develop --no-write-lock-file --command sbt --batch --supershell=false \
  -Dsbt.server.autostart=false \
  'effect/testOnly spoonbill.effect.io.JavaIOSpec spoonbill.effect.io.InputExecutionSpec' \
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

Seven of the first eight new Java reader tests failed on the old implementation.
The overestimated input caused an out-of-bounds read after EOF.
In an additional test the producer waited for acknowledgment of byte one.
The first fix requested at least 8 KiB whenever the limit permitted it
and stalled on both the zero-byte and one-byte estimates. Respecting
positive estimates alone still stalled at zero. Requesting one byte
at zero fixed both cases and preserved the gzip result above.

In a separate trial, submitting blocking work directly without
`delayAsync` caused Cats Effect 2 to return byte 1 twice.

## December 31 review

| Probe | First revision at `75fdd16c` | Dedicated readers |
| --- | --- | --- |
| 300 waiting reads on Future, Cats Effect 2 and Monix | 257 reads started. A global Future missed a four-second deadline on all three adapters. | 300 reads started. The Future finished in 0–2 ms. |
| 64 compute tasks with seven waiting reads on eight JVM processors | 3,072 ms on one thread | 462 ms on eight threads |
| Missing codec on Future, Cats Effect 2 and Monix | Still pending at three seconds, zero closes | Failed with the cause attached, one close |

These are individual local runs. All six adapters delivered the same
100,000 bytes in order in the five-part pipe probe. All six closed
once on codec failure. Canceling a blocked pipe still required producer
activity to wake the read.

A suite-level timer failed to bound the original stuck Future. The two
codec tests now wait at most three seconds each for the pull result.
They and the executor check failed on the earlier branch. All 14 Java
reader cases, both Cats Effect 2 execution context cases and all four
standalone download cases passed with the correction.

## Context class loader control

The JDK 21 probe loaded an application resource from a child class
loader. At `d44bc2ce` both the read and a waiting Future callback saw
the system loader and the resource lookup failed. Copying the loader
when creating the worker fixed that single-application case.

In a second trial two applications alternated for 20 submissions.
The same worker handled all 20 tasks. The factory-only change used
the wrong loader ten times and kept the first loader while idle.
Per-task installation returned the correct resource for every call
and restored the idle loader after each. The two regression tests
cover the waiting callback, task failure and restoration. A callback
scheduled on a different executor follows that executor's rules.
