package zio.http.netty.server

import java.util.concurrent.atomic.AtomicIntegerArray
import org.scalatest.funsuite.AnyFunSuite
import zio.{Ref, Runtime, Unsafe, ZIO}

final class ServerResponseScopeSpec extends AnyFunSuite {
  private def run[A](program: zio.UIO[A]): A =
    Unsafe.unsafe(implicit u => Runtime.default.unsafe.run(program).getOrThrowFiberFailure())

  test("joining a fiber from another request preserves the joining request") {
    val mine, other = new ServerResponseScope
    val (inChild, afterJoin) = run {
      for {
        // Let the child complete before its creator exits. Otherwise the
        // parent can interrupt the child before the foreign join even runs.
        child <- ServerResponseScope.current.locally(Some(other)) {
          ServerResponseScope.get.fork.flatMap(fiber => fiber.await.as(fiber))
        }.fork.flatMap(_.join)
        result <- ServerResponseScope.current.locally(Some(mine)) {
          child.join.zip(ServerResponseScope.get)
        }.fork.flatMap(_.join)
      } yield result
    }
    assert(inChild.exists(_ eq other))
    assert(afterJoin.exists(_ eq mine))
  }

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
    val (exit, result) = run(program)
    assert(exit.causeOption.flatMap(_.dieOption).contains(error))
    assert(result == List(3, 2, 1))
  }

  test("concurrent registrations each run exactly once") {
    val request = new ServerResponseScope
    val each = 2000
    val workers = 8
    val runs = new AtomicIntegerArray(workers * each)
    val register = ZIO.foreachParDiscard(0 until workers) { worker =>
      ZIO.blocking {
        ZIO.foreachDiscard(0 until each) { index =>
          request.onEnd(ZIO.succeed(runs.incrementAndGet(worker * each + index)).unit)
        }
      }
    }
    run(register *> request.end)
    assert((0 until runs.length()).forall(i => runs.get(i) == 1))
  }

  test("an owed release runs after the write or immediately after a late registration, once in either order") {
    val request = new ServerResponseScope
    val each = 2000
    val runs = new AtomicIntegerArray(each + 2)
    def register(i: Int) = request.onEndOrNow(ZIO.succeed(runs.incrementAndGet(i)).unit)
    run(register(0))
    assert(runs.get(0) == 0)
    run(ZIO.foreachParDiscard(1 to each)(register).zipPar(request.end))
    run(register(each + 1))
    assert((0 until runs.length()).forall(i => runs.get(i) == 1))
    run(request.end)
    assert((0 until runs.length()).forall(i => runs.get(i) == 1))
  }

  test("a release calling end cannot replay the list being released") {
    val request = new ServerResponseScope
    val count = run {
      for {
        calls <- Ref.make(0)
        // Reenter only on the first invocation to bound recursion on failure.
        _ <- request.onEnd(calls.updateAndGet(_ + 1).flatMap(n => ZIO.when(n == 1)(request.end).unit))
        _ <- request.end
        n <- calls.get
      } yield n
    }
    assert(count == 1)
  }
}
