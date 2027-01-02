package spoonbill.cats

import _root_.cats.effect.IO
import spoonbill.effect.AcquisitionContract

final class Ce3AcquisitionSpec extends AcquisitionContract[IO](withDefaultRuntime) {
  native(Ce3StreamBackend(base))
}
