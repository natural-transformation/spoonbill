package spoonbill.cats

import _root_.cats.effect.IO
import spoonbill.effect.scoped.NativeStreamContract

final class Ce3StreamLifecycleSpec
    extends NativeStreamContract[IO](Ce3StreamBackend(withDefaultRuntime)) {
  protected def fileReadProbe: IO[Unit] = IO.canceled
}
