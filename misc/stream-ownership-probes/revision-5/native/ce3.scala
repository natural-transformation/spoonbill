package spoonbill.effect.scoped

import spoonbill.cats.{Ce3StreamBackend, withDefaultRuntime}

object NativeMain {
  def main(args: Array[String]): Unit =
    new Diagnostic(Ce3StreamBackend(withDefaultRuntime)).run("ce3", args)
}
