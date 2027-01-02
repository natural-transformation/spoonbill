package spoonbill.effect

import java.io.{IOException, InterruptedIOException}

/** Guard at the operation site. Guarding submission alone cannot turn a
  * worker's throw into a failed effect. Let other VM errors propagate.
  */
private[spoonbill] object StreamOperation {
  inline def protect[A](inline operation: A): A =
    try operation
    catch {
      // A synchronous throw must not escape the effect worker and leave
      // its owner pending. Propagate the interruption with its cause.
      // Do not set or clear the current thread's own interrupt flag.
      case interrupted: InterruptedException =>
        throw new InterruptedIOException("Stream operation interrupted").initCause(interrupted)
      case missing: LinkageError    => throw new IOException("Cannot link input codec", missing)
      case deep: StackOverflowError => throw new IOException("Input exceeded the thread stack", deep)
    }
}
