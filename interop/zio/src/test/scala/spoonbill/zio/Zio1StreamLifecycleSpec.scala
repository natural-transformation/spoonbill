package spoonbill.zio

import _root_.zio.{Runtime, Task, ZIO}
import spoonbill.effect.scoped.NativeStreamContract

final class Zio1StreamLifecycleSpec
    extends NativeStreamContract[Task](Zio1StreamBackend[Any](taskEffectInstance(Runtime.default))) {
  protected def fileReadProbe: Task[Unit] = ZIO.checkInterruptible { status =>
    if (status.isInterruptible) ZIO.fail(new IllegalStateException("interruptible file read")) else ZIO.unit
  }
}
