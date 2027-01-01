package zio.http.netty.server

import org.scalatest.funsuite.AnyFunSuite
import zio.{Ref, Runtime, Unsafe, ZIO}

final class ServerResponseScopeSpec extends AnyFunSuite {
  test("end detaches the releases before running them and reports defects after the last release") {
    val request = new ServerResponseScope
    val error = new IllegalStateException("middle release")
    val program = for {
      releases <- Ref.make(List.empty[Int])
      record = (n: Int) => releases.update(n :: _)
      _ <- request.onEnd(record(1))
      _ <- request.onEnd(record(2) *> ZIO.die(error))
      _ <- request.onEnd(record(3) *> request.onEnd(record(4)))
      first  <- request.end.exit
      _      <- request.onEnd(record(5))
      _      <- request.end
      result <- releases.get
    } yield (first, result.reverse)
    val (exit, result) = Unsafe.unsafe(implicit u => Runtime.default.unsafe.run(program).getOrThrowFiberFailure())
    assert(exit.causeOption.flatMap(_.dieOption).contains(error))
    assert(result == List(3, 2, 1))
  }
}
