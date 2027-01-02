package spoonbill.http

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import java.nio.ByteBuffer
import java.util.concurrent.CancellationException
import org.scalatest.funsuite.AnyFunSuite
import scala.concurrent.{Await, Promise}
import scala.concurrent.duration.*
import spoonbill.cats.IO3Effect
import spoonbill.effect.Effect

final class Http10StagingCancellationSpec extends AnyFunSuite {
  private given Effect[IO] = new IO3Effect(global)
  private def run[A](task: IO[A]): A = Await.result(task.unsafeToFuture(), 5.seconds)

  for (writing <- List(true, false)) {
    test(s"interruption returns staging capacity even when the owner cannot reach a final pull (writing=$writing)") {
      val pool = new Http10Staging(8192)
      val buffer = pool.newBuffer()
      val waiting = Promise[Unit]()
      val task = buffer.use {
        IO {
          buffer.append(ByteBuffer.allocate(4096), 4096)
          if (writing) {
            buffer.seal()
            assert(buffer.next().get.length == 4096)
          }
          waiting.success(())
        } *> IO.never[Unit]
      }
      val worker = run(task.start)
      try {
        Await.result(waiting.future, 5.seconds)
        assert(pool.available == 4096)
      } finally run(worker.cancel)
      assert(run(worker.join).isCanceled)
      assert(pool.available == 8192)
      intercept[CancellationException](buffer.append(ByteBuffer.allocate(1), 4096))
    }
  }
}
