package spoonbill.effect.scoped

import _root_.zio.Runtime
import spoonbill.zio.{Zio1StreamBackend, taskEffectInstance}

object NativeMain {
  def main(args: Array[String]): Unit =
    new Diagnostic(Zio1StreamBackend[Any](taskEffectInstance(Runtime.default))).run("zio", args)
}
