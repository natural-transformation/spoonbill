package spoonbill.cats

import _root_.cats.effect.IO
import spoonbill.effect.AcquisitionContract

final class Ce2AcquisitionSpec extends AcquisitionContract[IO](IOEffect) {
  cancellable { task =>
    val cancel = task.unsafeRunCancelable(_ => ())
    () => cancel.unsafeRunSync()
  }
}
