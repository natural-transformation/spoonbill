package spoonbill.cats

import _root_.cats.effect.IO
import spoonbill.effect.EarlyReplyContract

final class Ce2PromiseFSpec extends EarlyReplyContract[IO](IOEffect) {
  protected def launch(task: IO[Int]): () => Unit = {
    val cancel = task.unsafeRunCancelable(_ => ())
    () => cancel.unsafeRunSync()
  }
}
