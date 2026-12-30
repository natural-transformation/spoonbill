package spoonbill.effect.scoped

import _root_.zio.{Promise, Runtime, Task, ZIO}
import spoonbill.zio.{Zio2StreamBackend, taskEffectInstance}

object NativeMain {
  private def parallel(error: Throwable): Task[Unit] = Promise.make[Nothing, Unit].flatMap { started =>
    val failing: Task[Unit] = started.await.map(_ => throw error)
    failing.zipPar(started.succeed(()) *> ZIO.never.interruptible).unit
  }

  def main(args: Array[String]): Unit =
    new Diagnostic(Zio2StreamBackend[Any](taskEffectInstance(Runtime.default)), parallel).run("zio2", args)
}
