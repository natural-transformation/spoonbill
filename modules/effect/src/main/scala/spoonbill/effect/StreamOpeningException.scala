package spoonbill.effect

import java.io.IOException
import scala.util.control.NonFatal

/** A failure of the factory passed to [[Stream.onFirstPull]], including
  * cancellation of a dependency used by that factory. Stream cancellation
  * itself is a separate outcome.
  */
final class StreamOpeningException(cause: Throwable)
    extends IOException("Cannot open the source of this stream", cause) {
  // Format on demand. A custom Throwable's toString must never participate
  // in handing a resource over or completing the waiting callers.
  override def getMessage: String = {
    if (cause == null) super.getMessage
    else {
      val detail = try StreamOperation.protect(cause.toString)
      catch { case NonFatal(_) => cause.getClass.getName }
      s"${super.getMessage}: $detail"
    }
  }
}
