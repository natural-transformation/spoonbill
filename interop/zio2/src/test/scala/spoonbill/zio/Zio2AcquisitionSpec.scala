package spoonbill.zio

import _root_.zio.{Cause, Runtime, Task, ZIO}
import spoonbill.effect.AcquisitionContract

final class Zio2AcquisitionSpec extends AcquisitionContract[Task](taskEffectInstance(Runtime.default)) {
  native(Zio2StreamBackend[Any](base))
  abnormalExit("interrupt", ZIO.interrupt)
  abnormalExit("defect", ZIO.die(new UnsatisfiedLinkError("codec")))
  // No typed failure, defect or interruption to recover. Only the
  // finalizer can wake the other pullers and releasers on this exit.
  abnormalExit("empty cause", ZIO.failCause(Cause.empty), fallback = true)
}
