# Reviewing long file writes

A completed file used to be a misleading signal. With the built-in
`Future` effect, an upload could put every byte on disk and still leave
the caller waiting forever for `FileIO.write` to finish.

## Run the regression tests

From the repository root, run the tests on the file-write branch.

```sh
nix develop --no-write-lock-file --command sbt --batch --supershell=false \
  -Dsbt.server.autostart=false \
  'effect/testOnly *FileWriteSpec *FileOutputMachineSpec' \
  'monix/testOnly *FileWriteTaskSpec' \
  'zio2/testOnly *FileWriteZioSpec'
```

Start with the three public API tests in
[FileWriteSpec](../modules/effect/src/test/scala/spoonbill/effect/io/FileWriteSpec.scala).
Each uses 50,000 one-byte chunks in a repeating sequence. The first two
answer each pull after it returns, then send either EOF or the original
connection error. The third uses an immediately available source and
checks the existing prefix in append mode. All three compare the file
contents byte for byte.

## Compare the experiments

Each case ran in a fresh JVM with the repository's JDK 21 and default
stack size. Only the compiled `FileIO` at the front of the test classpath
changed. The baseline file is unchanged between 16.0.0 and #156.

| Implementation | Deferred EOF | Deferred failure | Immediately ready |
| --- | --- | --- | --- |
| 16.0.0 | Stack overflow | Stack overflow | Stack overflow |
| `stream.foreach` with one `guarantee` | Passed | Passed | Stack overflow |
| This change | Passed | Passed | Passed |

In a separate upload simulation, a worker completed each pull with 1 KiB.
The original write completed at 100, 1,000 and 2,000 chunks. It timed out
after five seconds at 4,000, 8,000, 16,000 and 64,000 chunks, each time
with the full file on disk and a stack overflow in the log. Both alternatives
finished every size. The overflow threshold depends on the JVM and timing.

A separate stress test used a counting output with `-Xmx32m -Xss512k`.
The new loop delivered one million one-byte chunks in order and closed
once in each of three runs. One source was always ready, another deferred
every pull, and the third deferred one pull in every 2,000. These probes
exercise the sink directly. They do not measure browser upload speed.

## Follow one write

1. **Check the loop** in [FileIO.scala](../modules/effect/src/main/scala/spoonbill/effect/io/FileIO.scala).
   Wrapping the rest of the copy in a `recover` for every chunk saved a
   chain of callbacks. EOF or failure ran them all on the completing thread.
   One `guarantee` surrounds the transfer. The writer now shares
   [`Stream.foreachPull`](../modules/effect/src/main/scala/spoonbill/effect/Stream.scala)
   with `Stream.foreach`. Check that the sink still suspends each pull,
   including the first one.
2. **Check the next pull.** A ready `Future` can enter the next iteration
   on the same stack. For Future values, including those from a composed
   instance, the loop uses the supplied effect's `fork` with a
   [dispatcher of its own](../modules/effect/src/main/scala/spoonbill/effect/StreamLoop.scala).
   This bounds recursion and keeps independent loops out of its queue.
   Other effects keep their scheduler. The Monix test checks three chunks
   and EOF on the caller's scheduler and verifies the bytes. Forcing the
   Future path on every effect switched schedulers on the second pull
   and failed this test.
3. **Check who owns the output.** Follow the [cancellation cases](#cancel-during-a-write)
   through the pure [FileOutputMachine](../modules/effect/src/main/scala/spoonbill/effect/io/FileOutputMachine.scala).
   [Its tests](../modules/effect/src/test/scala/spoonbill/effect/io/FileOutputMachineSpec.scala)
   cover every state and event pair, then vary when cleanup arrives.
   `OutputOwner` commits the decision and handle together, detaches a
   handle before closing it, and performs I/O outside the atomic update.
   The caller still owns the input stream.
4. **Check what the caller sees.** A close failure at EOF must fail the write.
   If a pull or write has already failed, cleanup preserves that error.
   Keeping EOF close in the normal path matters because
   [ZIO finalizers](../interop/zio2/src/main/scala/spoonbill/zio/Zio2Effect.scala)
   ignore typed failures. [FileWriteZioSpec](../interop/zio2/src/test/scala/spoonbill/effect/io/FileWriteZioSpec.scala)
   checks both outcomes with a custom error type. A partial file stays on disk.

The [selection and replacement proofs](../modules/core/formal/SpoonbillCore/FileOutput.lean)
check the decision to begin replacing an existing file. If the first
read fails or the stream fails after only empty pieces, the old bytes
remain. After a nonempty piece, a failed transfer leaves a partial file.
Use distinct paths, including when a stream transformation obscures the
source name.

## Retry a transfer

`val sink = FileIO.write[Task, Array[Byte]](path)` is reusable. Each `stream.to(sink)` creates
one single-use effect. The first run claims it before opening the file.
Concurrent or later runs fail with `IllegalStateException` before they
can open, truncate or close the first run's file. This includes retries
after an error. Constructing a lazy task leaves the file alone. A `Future`
starts immediately, and awaiting it twice observes the same result.

On `0a806cc3`, a 1 MiB file limit interrupted a transfer of 1,500 numbered
1 KiB records. Retrying the write reported success with only records
1,026–1,500 on disk. Monix, Cats Effect 3 and ZIO 2 now reject the second
run and retain records 1–1,024. A timeout and retry on Monix likewise
kept the prefix instead of silently replacing it with the suffix.

To restart from the beginning, wait for the old writer to finish, open a
fresh source and apply the sink to it. Two pitfalls remain.

- `Task.defer(stream.to(sink))` builds a new write on each run but reuses
  the old stream. A probe still wrote only the suffix. Recreate the stream
  inside the deferred task as well.
- With `append = true`, replaying the source can duplicate a partial prefix.
  Restore the intended file position before appending again.

## Cancel during a write

On Monix and Cats Effect 2, the cancelling thread can run cleanup while
the worker is still opening or writing the file. Check which thread owns
the close in [FileIO.scala](../modules/effect/src/main/scala/spoonbill/effect/io/FileIO.scala).

| State when cleanup runs | Who closes the output |
| --- | --- |
| `Unused` | No handle exists. Only the first start can enter `Opening`. |
| `Opening` | Cleanup moves to `Released`. The opener closes any handle that arrives later. |
| `Fresh` | The output is open and no nonempty piece has arrived. Cleanup closes the handle without replacing a previous regular file. A successful empty EOF commits the empty replacement. |
| `Idle` | Cleanup moves to `Released` and closes the handle. A chunk that arrives later cannot claim it. |
| `Writing` | Cleanup moves to `Released` and returns. The writer closes in `finally` after the active write exits. |
| `Released` | Further cleanup does nothing. Only an outstanding open or write can still owe a close. |

[FileWriteTaskSpec](../interop/monix/src/test/scala/spoonbill/effect/io/FileWriteTaskSpec.scala)
pauses the worker, cancels, then waits for the worker to exit before
checking the event order. Expect one pull, one completed write and one
close. Removing the check after the write allowed an extra pull on Monix.

The original PR head `1cdb4fd6` closed the output during the write on both
Monix and Cats Effect 2. A separate Monix probe paused the second of three
chunks just before calling `FileOutputStream.write` on a temporary file.
The old version threw `IOException: Stream Closed` and left only the first
chunk. The revised version finished the second chunk and closed once.
The third chunk never started. If the underlying write blocks, closing
must wait for that write to exit.
