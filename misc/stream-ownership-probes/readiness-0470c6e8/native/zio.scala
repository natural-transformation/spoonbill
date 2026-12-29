package spoonbill.effect.scoped

import _root_.zio.Runtime
import spoonbill.zio.{Zio1StreamBackend, taskEffectInstance}

object NativeChecks {
  def main(args: Array[String]): Unit = {
    val backend = Zio1StreamBackend[Any](taskEffectInstance(Runtime.default))
    new Matrix(backend).run()
    new NativeGate(backend).run()
  }
}
