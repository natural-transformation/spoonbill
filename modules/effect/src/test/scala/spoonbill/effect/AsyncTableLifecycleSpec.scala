package spoonbill.effect

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import scala.util.Try
import spoonbill.effect.AsyncTable.{AlreadyContainsKeyException, RemovedBeforePutException}

class AsyncTableLifecycleSpec extends AnyFlatSpec with Matchers {
  private given Effect[Future]              = Effect.futureEffect
  private def await[A](value: Future[A]): A = Await.result(value, 3.seconds)

  "Async table lifecycle" should "settle absent keys without creating a waiting entry" in {
    val table = AsyncTable.unsafeCreateEmpty[Future, String, Int]
    await(table.settled("key"))
    var fills = 0
    await(table.getFill("key") { fills += 1; Future.successful(7) }) shouldBe 7
    fills shouldBe 1
    await(table.getImmediately("key")) shouldBe Some(7)
  }

  it should "share one fill and replay the completed result" in {
    val table   = AsyncTable.unsafeCreateEmpty[Future, String, Int]
    val factory = Promise[Int]()
    var fills   = 0
    val first   = table.getFill("key") { fills += 1; factory.future }
    val second  = table.getFill("key") { fills += 1; Future.successful(99) }
    val settled = table.settled("key")
    settled.isCompleted shouldBe false
    factory.success(7)
    await(first) shouldBe 7
    await(second) shouldBe 7
    await(settled)
    await(table.getFill("key") { fills += 1; Future.successful(99) }) shouldBe 7
    fills shouldBe 1
  }

  it should "let an explicit failure settle all waiters and preserve it on silent duplicate puts" in {
    val table   = AsyncTable.unsafeCreateEmpty[Future, String, Int]
    val failure = new IllegalStateException("failure")
    val first   = table.get("key")
    val second  = table.get("key")
    val settled = table.settled("key")
    await(table.fail("key", failure))
    await(first.failed) should be theSameInstanceAs failure
    await(second.failed) should be theSameInstanceAs failure
    await(settled)
    await(table.putEither("key", Right(99), silent = true))
    await(table.get("key").failed) should be theSameInstanceAs failure
    await(table.getImmediately("key")) shouldBe None
    await(table.put("key", 99).failed) shouldBe AlreadyContainsKeyException("key")
    await(table.remove("key"))
    await(table.put("key", 1))
    await(table.get("key")) shouldBe 1
  }

  it should "complete removal waiters without treating the absent key as settled data" in {
    val table   = AsyncTable.unsafeCreateEmpty[Future, String, Int]
    val value   = table.get("key")
    val settled = table.settled("key")
    await(table.remove("key"))
    await(value.failed) shouldBe RemovedBeforePutException("key")
    await(settled)
    await(table.getImmediately("key")) shouldBe None
    await(table.getFill("key")(Future.successful(8))) shouldBe 8
  }

  it should "publish a failed fill to joined and later readers" in {
    val table   = AsyncTable.unsafeCreateEmpty[Future, String, Int]
    val factory = Promise[Int]()
    val failure = new IllegalStateException("factory failed")
    val first   = table.getFill("key")(factory.future)
    val joined  = table.get("key")
    val settled = table.settled("key")
    factory.failure(failure)
    await(first.failed) should be theSameInstanceAs failure
    joined.isCompleted shouldBe true
    await(joined.failed) should be theSameInstanceAs failure
    await(settled)
    await(table.get("key").failed) should be theSameInstanceAs failure
  }

  it should "capture a synchronous factory throw and cache it like an explicit failure" in {
    val table     = AsyncTable.unsafeCreateEmpty[Future, String, Int]
    val failure   = new IllegalStateException("factory threw")
    val attempted = Try(table.getFill("key")(throw failure))
    attempted.isSuccess shouldBe true
    await(attempted.get.failed) should be theSameInstanceAs failure
    await(table.get("key").failed) should be theSameInstanceAs failure
    await(table.settled("key"))
  }

  it should "share the original hook failure when a continuation check refuses the factory" in {
    val failure = new IllegalStateException("refused")
    val hooked  = Effect.future(Effect.FutureInstrumentation(continuation = Some(() => throw failure)))
    val table   = AsyncTable.unsafeCreateEmpty[Future, String, Int](using hooked)
    val owner   = table.getFill("key")(fail("factory ran"))
    await(owner.failed) should be theSameInstanceAs failure
    await(table.get("key").failed) should be theSameInstanceAs failure
    await(table.settled("key"))
  }

  it should "publish the actual result even if every hook after factory entry would throw" in {
    val failure = new IllegalStateException("factory")
    for (outcome <- List(scala.util.Success(7), scala.util.Failure(failure))) {
      var entered = false
      val hooked = Effect.future(Effect.FutureInstrumentation(continuation = Some { () =>
        if (entered) throw new IllegalStateException("late hook")
      }))
      val table   = AsyncTable.unsafeCreateEmpty[Future, String, Int](using hooked)
      val factory = Promise[Int]()
      val owner   = table.getFill("key") { entered = true; factory.future }
      val joined  = table.getFill("key")(fail("second factory ran"))
      val reader  = table.get("key")
      val settled = table.settled("key")
      settled.isCompleted shouldBe false
      factory.complete(outcome)
      await(settled)
      for (result <- List(owner, joined, reader, table.get("key"))) {
        Await.ready(result, 3.seconds).value.get shouldBe outcome
      }
    }
  }

  it should "preserve publication conflicts without replacing the winning explicit put" in {
    val table   = AsyncTable.unsafeCreateEmpty[Future, String, Int]
    val factory = Promise[Int]()
    val filling = table.getFill("key")(factory.future)
    await(table.put("key", 7))
    factory.success(8)
    await(filling.failed) shouldBe AlreadyContainsKeyException("key")
    await(table.get("key")) shouldBe 7
  }

  it should "keep a removed key absent when its old fill finishes" in {
    val table   = AsyncTable.unsafeCreateEmpty[Future, String, Int]
    val factory = Promise[Int]()
    val filling = table.getFill("key")(factory.future)
    await(table.remove("key"))
    factory.success(8)
    await(filling.failed) shouldBe RemovedBeforePutException("key")
    await(table.getImmediately("key")) shouldBe None
    await(table.getFill("key")(Future.successful(9))) shouldBe 9
  }

  for (fails <- List(false, true)) {
    it should s"keep a replacement's readers attached when an old fill exits (fails=$fails)" in {
      val table = AsyncTable.unsafeCreateEmpty[Future, String, Int]
      val old, fresh = Promise[Int]()
      val first = table.getFill("key")(old.future)
      val former = table.get("key")
      await(table.remove("key"))
      await(former.failed) shouldBe RemovedBeforePutException("key")

      val second  = table.getFill("key")(fresh.future)
      val joined  = table.getFill("key")(Future.successful(0))
      val reader  = table.get("key")
      val settled = table.settled("key")
      if (fails) {
        val error = new IllegalStateException("old factory")
        old.failure(error)
        await(first.failed) should be theSameInstanceAs error
      } else {
        old.success(1)
        await(first.failed) shouldBe RemovedBeforePutException("key")
      }
      for (pending <- List(second, joined, reader, settled)) pending.isCompleted shouldBe false
      fresh.success(2)
      await(settled)
      for (value <- List(second, joined, reader, table.get("key"))) await(value) shouldBe 2
    }
  }

  it should "distinguish a replacement's explicit put from a conflict on the original fill" in {
    val table = AsyncTable.unsafeCreateEmpty[Future, String, Int]
    val old = Promise[Int]()
    val first = table.getFill("key")(old.future)
    await(table.remove("key"))
    val reader = table.get("key")
    await(table.put("key", 2))
    old.success(1)
    await(first.failed) shouldBe RemovedBeforePutException("key")
    await(reader) shouldBe 2
    await(table.get("key")) shouldBe 2
  }

  it should "finish notifying the original readers when a callback replaces the entry" in {
    val table = AsyncTable.unsafeCreateEmpty[Future, String, Int]
    val old, fresh = Promise[Int]()
    val filling = table.getFill("key")(old.future)
    val joined = table.get("key")
    val replacement = table.get("key").flatMap { _ =>
      await(table.remove("key"))
      table.getFill("key")(fresh.future)
    }(ExecutionContext.parasitic)
    old.success(1)
    await(filling) shouldBe 1
    await(joined) shouldBe 1
    replacement.isCompleted shouldBe false
    fresh.success(2)
    await(replacement) shouldBe 2
    await(table.get("key")) shouldBe 2
  }

  it should "preserve the factory error when the factory already published that failure" in {
    val table   = AsyncTable.unsafeCreateEmpty[Future, String, Int]
    val failure = new IllegalStateException("already published")
    val filling = table.getFill("key") {
      await(table.fail("key", failure))
      Future.failed(failure)
    }
    await(filling.failed) should be theSameInstanceAs failure
    await(table.get("key").failed) should be theSameInstanceAs failure
  }

  it should "preserve an external value while returning the original failed factory outcome" in {
    val table   = AsyncTable.unsafeCreateEmpty[Future, String, Int]
    val factory = Promise[Int]()
    val failure = new IllegalStateException("factory failed after put")
    val filling = table.getFill("key")(factory.future)
    await(table.put("key", 7))
    factory.failure(failure)
    await(filling.failed) should be theSameInstanceAs failure
    await(table.get("key")) shouldBe 7
  }
}
