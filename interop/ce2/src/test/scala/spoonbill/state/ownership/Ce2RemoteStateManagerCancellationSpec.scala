package spoonbill.state.ownership

import cats.effect.IO
import scala.concurrent.ExecutionContext
import spoonbill.cats.IOEffect
import spoonbill.effect.Effect

final class Ce2RemoteStateManagerCancellationSpec extends RemoteStateManagerCancellationChecks[IO] {
  protected given effect: Effect[IO] = IOEffect
  protected def start(write: IO[Unit]): IO[IO[Unit]] =
    write.start(IO.contextShift(ExecutionContext.parasitic)).map(_.cancel)
}
