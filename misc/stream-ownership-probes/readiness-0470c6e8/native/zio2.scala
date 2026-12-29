package spoonbill.effect.scoped

import _root_.zio.Runtime
import spoonbill.zio.{Zio2StreamBackend, taskEffectInstance}

object NativeChecks {
  def main(args: Array[String]): Unit = {
    val backend = Zio2StreamBackend[Any](taskEffectInstance(Runtime.default))
    new Matrix(backend).run()
    new NativeGate(backend).run()
  }
}
