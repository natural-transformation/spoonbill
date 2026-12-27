# Reviewing long file writes

A completed file used to be a misleading signal. With the built-in
`Future` effect, an upload could put every byte on disk and still leave
the caller waiting forever for `FileIO.write` to finish.

## Run the regression tests

From the repository root, run the tests on the file-write branch.

```sh
nix develop --no-write-lock-file --command sbt --batch --supershell=false \
  -Dsbt.server.autostart=false \
  'effect/testOnly *FileWriteSpec' 'monix/testOnly *FileWriteTaskSpec' \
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
   The new loop returns the next effect directly. One `guarantee` surrounds
   the transfer.
2. **Check the next pull.** A ready `Future` can enter the next iteration
   on the same stack. The built-in Future implementation uses
   `ExecutionContext.parasitic` to bound that recursion on the current thread.
   Other effects keep their scheduler. The Monix test checks three chunks
   and EOF on the caller's scheduler and verifies the bytes. Forcing the
   Future path on every effect switched schedulers on the second pull
   and failed this test.
3. **Check who owns the output.** Follow the [cancellation cases](#cancel-during-a-write)
   through `OutputOwner`. Each execution has one atomic reference and
   reuses the same `Open` handle for every chunk. The sink owns the
   output file. The caller still owns the input stream.
4. **Check what the caller sees.** A close failure at EOF must fail the write.
   If a pull or write has already failed, cleanup preserves that error.
   Keeping EOF close in the normal path matters because
   [ZIO finalizers](../interop/zio2/src/main/scala/spoonbill/zio/Zio2Effect.scala)
   ignore typed failures. [FileWriteZioSpec](../interop/zio2/src/test/scala/spoonbill/effect/io/FileWriteZioSpec.scala)
   checks both outcomes with a custom error type. A partial file stays on disk.

Opening now happens when the effect runs. Constructing a lazy task leaves
an existing file intact and rerunning it opens a fresh handle. A `Future`
still starts immediately. Opening errors now fail the effect instead of
escaping synchronously when the sink is applied.

## Cancel during a write

On Monix and Cats Effect 2, the cancelling thread can run cleanup while
the worker is still opening or writing the file. Check which thread owns
the close in [FileIO.scala](../modules/effect/src/main/scala/spoonbill/effect/io/FileIO.scala).

| State when cleanup runs | Who closes the output |
| --- | --- |
| `Pending` | Cleanup moves to `Released`. The opener closes any handle that arrives later. |
| `Open(stream)` | Cleanup moves to `Released` and closes the idle handle. |
| `Writing` | Cleanup records `CloseRequested` and returns. The writer moves to `Released` and closes in `finally` after the write exits. |
| `CloseRequested` or `Released` | Further cleanup has no work to do. |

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
