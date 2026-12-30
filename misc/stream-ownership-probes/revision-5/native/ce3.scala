package spoonbill.effect.scoped

import _root_.cats.effect.{Deferred, IO}
import spoonbill.cats.{Ce3StreamBackend, withDefaultRuntime}

object NativeMain {
  private def parallel(error: Throwable): IO[Unit] = Deferred[IO, Unit].flatMap { started =>
    // Keep the failure on this fiber so a losing branch cannot also
    // report the injected error as an unobserved background failure.
    (started.complete(()) *> IO.never[Unit]).start.flatMap { sibling =>
      started.get.map[Unit](_ => throw error).guarantee(sibling.cancel)
    }
  }

  def main(args: Array[String]): Unit =
    new Diagnostic(Ce3StreamBackend(withDefaultRuntime), parallel).run("ce3", args)
}
