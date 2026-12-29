package spoonbill.effect.scoped

import spoonbill.cats.{Ce3StreamBackend, withDefaultRuntime}

object NativeChecks {
  def main(args: Array[String]): Unit = {
    val backend = Ce3StreamBackend(withDefaultRuntime)
    new Matrix(backend).run()
    new NativeGate(backend).run()
  }
}
