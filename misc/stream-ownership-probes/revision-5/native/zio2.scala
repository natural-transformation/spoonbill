package spoonbill.effect.scoped

import _root_.zio.Runtime
import spoonbill.zio.{Zio2StreamBackend, taskEffectInstance}

object NativeMain {
  def main(args: Array[String]): Unit =
    new Diagnostic(Zio2StreamBackend[Any](taskEffectInstance(Runtime.default))).run("zio2", args)
}
