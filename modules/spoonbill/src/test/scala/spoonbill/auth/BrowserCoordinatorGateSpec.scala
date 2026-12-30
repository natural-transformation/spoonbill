package spoonbill.auth

import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReference}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, Future, Promise}
import scala.concurrent.duration.*
import spoonbill.core.security.Sha256Digest
import spoonbill.effect.Effect

class BrowserCoordinatorGateSpec extends AnyFlatSpec with Matchers {
  // A read key is a binding's digest.
  private def k(name: String): Sha256Digest = Sha256Digest.ofUtf8(name)

  private def await[A](value: Future[A]): A = Await.result(value, 2.seconds)

  "The browser coordinator gate" should "reserve cleanup when ordinary admission is full and drain both before close" in {
    val gate                      = new BrowserCoordinatorGate[Future](1)
    val held                      = Promise[Int]()
    val order                     = new AtomicReference(Vector.empty[String])
    def mark(value: String): Unit = { order.updateAndGet(_ :+ value); () }
    val running                   = gate(held.future)
    val ordinary                  = gate { mark("ordinary"); Future.successful(2) }
    val overflowRan               = new AtomicBoolean()
    val overflow                  = gate { overflowRan.set(true); Future.successful(3) }
    await(overflow.failed)
    overflowRan.get() shouldBe false
    val cleanup        = gate.cleanup { mark("cleanup"); Future.unit }
    val closing        = gate.close { mark("close"); Future.unit }
    val lateCleanupRan = new AtomicBoolean()
    val lateCleanup    = gate.cleanup { lateCleanupRan.set(true); Future.unit }
    closing.isCompleted shouldBe false
    cleanup.isCompleted shouldBe false
    lateCleanup.isCompleted shouldBe false
    held.success(1)
    await(running) shouldBe 1
    await(ordinary) shouldBe 2
    await(cleanup)
    await(closing)
    await(lateCleanup)
    order.get().toSet shouldBe Set("ordinary", "cleanup", "close")
    order.get().size shouldBe 3
    order.get().last shouldBe "close"
    lateCleanupRan.get() shouldBe false
    await(gate(Future.successful(4)).failed)
  }

  it should "advance after synchronous construction failure" in {
    val gate    = new BrowserCoordinatorGate[Future](1)
    val failure = new IllegalStateException("Synchronous operation failure")
    val failed  = gate[Int](throw failure)
    await(failed.failed) shouldBe failure
    await(gate(Future.successful(42))) shouldBe 42
    await(gate.close(Future.unit))
  }

  it should "advance after asynchronous failure and preserve cleanup failure without stranding close" in {
    val gate           = new BrowserCoordinatorGate[Future](1)
    val held           = Promise[Int]()
    val failure        = new IllegalStateException("Asynchronous operation failure")
    val cleanupFailure = new IllegalStateException("Cleanup failure")
    val running        = gate(held.future)
    val queued         = gate(Future.successful(42))
    val cleanup        = gate.cleanup(Future.failed(cleanupFailure))
    val closed         = new AtomicBoolean()
    val closing        = gate.close { closed.set(true); Future.unit }
    held.failure(failure)
    await(running.failed) shouldBe failure
    await(queued) shouldBe 42
    await(cleanup.failed) shouldBe cleanupFailure
    await(closing)
    closed.get() shouldBe true
  }

  it should "execute close once and share its settled failure with aliases and late cleanup" in {
    val gate    = new BrowserCoordinatorGate[Future](1)
    val held    = Promise[Unit]()
    val count   = new AtomicInteger()
    val running = gate(held.future)
    val failure = new IllegalStateException("Shutdown failure")
    val first   = gate.close { count.incrementAndGet(); Future.failed(failure) }
    val second  = gate.close { count.incrementAndGet(); Future.unit }
    held.success(())
    await(running)
    await(first.failed) shouldBe failure
    await(second.failed) shouldBe failure
    await(gate.close { count.incrementAndGet(); Future.unit }.failed) shouldBe failure
    await(gate.cleanup { count.incrementAndGet(); Future.unit }.failed) shouldBe failure
    count.get() shouldBe 1
  }

  it should "answer everybody who waits for a close and never run a second one after a success" in {
    val gate  = new BrowserCoordinatorGate[Future](1)
    val held  = Promise[Unit]()
    val count = new AtomicInteger()
    def step(result: Future[Unit]): Future[Unit] = { count.incrementAndGet(); result }
    val owner   = gate.close(step(held.future))
    val waiting = List(gate.close(step(Future.unit)), gate.cleanup(step(Future.unit)))
    waiting.exists(_.isCompleted) shouldBe false
    held.success(())
    (owner :: waiting).foreach(await)
    await(gate.close(step(Future.unit)))
    await(gate.cleanup(step(Future.unit)))
    count.get() shouldBe 1
  }

  private type Gate = BrowserCoordinatorGate[Future]

  private def instrumented(hook: () => Unit): Gate =
    new Gate(2)(using Effect.future(Effect.FutureInstrumentation(continuation = Some(hook))))

  private val turns = List[(String, (Gate, () => Future[Unit]) => Future[Unit])](
    "write"   -> ((gate, step) => gate(step())),
    "read"    -> ((gate, step) => gate.read(k("reader"))(step())),
    "cleanup" -> ((gate, step) => gate.cleanup(step())),
    "close"   -> ((gate, step) => gate.close(step()))
  )

  for ((name, turn) <- turns) {
    it should s"settle a $name turn when the hook refuses the application operation" in {
      val error = new IllegalStateException("refused")
      val calls = new AtomicInteger
      val gate  = instrumented(() => if (calls.incrementAndGet() == 1) throw error)
      val ran   = new AtomicBoolean()
      def step(): Future[Unit] = { ran.set(true); Future.unit }

      await(turn(gate, step).failed) should be theSameInstanceAs error
      ran.get() shouldBe false
      gate.stats.runningReads shouldBe 0
      if (name == "close") {
        await(gate.close(step()).failed) should be theSameInstanceAs error
        await(gate.cleanup(step()).failed) should be theSameInstanceAs error
        ran.get() shouldBe false
      } else {
        await(gate(step()))
        ran.get() shouldBe true
      }
    }
  }

  it should "let only the next application step consume a hook armed during a pending read" in {
    val error = new IllegalStateException("second step")
    val armed = new AtomicBoolean()
    val gate  = instrumented(() => if (armed.getAndSet(false)) throw error)
    val held  = Promise[Int]()
    val first = gate.read(k("a"))(held.future)
    val ran   = new AtomicBoolean()
    val next  = gate { ran.set(true); Future.unit }
    val last  = gate(Future.successful(9))
    gate.stats.queuedWrites shouldBe 2
    armed.set(true)
    held.success(7)

    await(first) shouldBe 7
    await(next.failed) should be theSameInstanceAs error
    ran.get() shouldBe false
    await(last) shouldBe 9
    gate.stats.runningReads shouldBe 0
    gate.stats.queuedWrites shouldBe 0
  }

  "Read turns" should "run concurrently with each other and never with a write turn" in {
    val gate                      = new BrowserCoordinatorGate[Future](capacity = 4, readCapacity = 3)
    val order                     = new AtomicReference(Vector.empty[String])
    def mark(value: String): Unit = { order.updateAndGet(_ :+ value); () }
    val heldA                     = Promise[Int]()
    val heldB                     = Promise[Int]()
    val readA                     = gate.read(k("a")) { mark("a"); heldA.future }
    val readB                     = gate.read(k("b")) { mark("b"); heldB.future }
    order.get() shouldBe Vector("a", "b")
    gate.stats.runningReads shouldBe 2
    val write = gate { mark("write"); Future.successful(3) }
    // The queued write turn blocks a later read even though a read slot is free.
    val readC = gate.read(k("c")) { mark("c"); Future.successful(4) }
    order.get() shouldBe Vector("a", "b")
    gate.stats.queuedWrites shouldBe 1
    gate.stats.queuedReads shouldBe 1
    heldA.success(1)
    order.get() shouldBe Vector("a", "b")
    heldB.success(2)
    await(readA) shouldBe 1
    await(readB) shouldBe 2
    await(write) shouldBe 3
    await(readC) shouldBe 4
    order.get() shouldBe Vector("a", "b", "write", "c")
    await(gate.close(Future.unit))
  }

  it should "queue reads past the cap and reject only at the queue bound" in {
    val gate   = new BrowserCoordinatorGate[Future](capacity = 1, readCapacity = 1)
    val held   = Promise[Int]()
    val first  = gate.read(k("a"))(held.future)
    val ran    = new AtomicBoolean()
    val second = gate.read(k("b")) { ran.set(true); Future.successful(2) }
    ran.get() shouldBe false
    second.isCompleted shouldBe false
    await(gate.read(k("c"))(Future.successful(3)).failed)
    gate.stats.rejections shouldBe 1L
    held.success(1)
    await(first) shouldBe 1
    await(second) shouldBe 2
    await(gate.close(Future.unit))
  }

  it should "grant readers queued behind a writer up to the cap and keep the rest queued" in {
    val gate                      = new BrowserCoordinatorGate[Future](capacity = 8, readCapacity = 2)
    val order                     = new AtomicReference(Vector.empty[String])
    def mark(value: String): Unit = { order.updateAndGet(_ :+ value); () }
    val heldWrite                 = Promise[Unit]()
    val write                     = gate { mark("write"); heldWrite.future }
    val heldA                     = Promise[Unit]()
    val heldB                     = Promise[Unit]()
    val readA                     = gate.read(k("a")) { mark("a"); heldA.future }
    val readB                     = gate.read(k("b")) { mark("b"); heldB.future }
    val readC                     = gate.read(k("c")) { mark("c"); Future.unit }
    order.get() shouldBe Vector("write")
    heldWrite.success(())
    await(write)
    order.get() shouldBe Vector("write", "a", "b")
    gate.stats.runningReads shouldBe 2
    gate.stats.queuedReads shouldBe 1
    heldA.success(())
    await(readA)
    await(readC)
    order.get() shouldBe Vector("write", "a", "b", "c")
    heldB.success(())
    await(readB)
    await(gate.close(Future.unit))
  }

  it should "run one read per key, let other keys pass a waiting one, and count the wait" in {
    val gate                      = new BrowserCoordinatorGate[Future](capacity = 8, readCapacity = 2)
    val order                     = new AtomicReference(Vector.empty[String])
    def mark(value: String): Unit = { order.updateAndGet(_ :+ value); () }
    val held                      = Promise[Unit]()
    val first                     = gate.read(k("k")) { mark("k1"); held.future }
    val second                    = gate.read(k("k")) { mark("k2"); Future.unit }
    val other                     = gate.read(k("m")) { mark("m"); Future.unit }
    // The second read of the key waits in place without a slot; the other key passes it.
    order.get() shouldBe Vector("k1", "m")
    gate.stats.runningReads shouldBe 1
    gate.stats.queuedReads shouldBe 1
    held.success(())
    await(first)
    await(second)
    await(other)
    order.get() shouldBe Vector("k1", "m", "k2")
    gate.stats.bindingWaits shouldBe 1L
    await(gate.close(Future.unit))
  }

  it should "not classify a read-cap wait as a key-conflict wait" in {
    val gate = new BrowserCoordinatorGate[Future](capacity = 4, readCapacity = 1)
    val held = Promise[Unit]()
    val first = gate.read(k("same-key"))(held.future)
    val next = gate.read(k("same-key"))(Future.unit)
    next.isCompleted shouldBe false
    held.success(())
    await(first)
    await(next)
    gate.stats.bindingWaits shouldBe 0L
    await(gate.close(Future.unit))
  }

  it should "let close wait for running reads and reject reads requested after it" in {
    val gate    = new BrowserCoordinatorGate[Future](capacity = 4, readCapacity = 2)
    val held    = Promise[Unit]()
    val read    = gate.read(k("a"))(held.future)
    val closed  = new AtomicBoolean()
    val closing = gate.close { closed.set(true); Future.unit }
    gate.isClosing shouldBe true
    closed.get() shouldBe false
    await(gate.read(k("b"))(Future.unit).failed)
    held.success(())
    await(read)
    await(closing)
    closed.get() shouldBe true
    await(gate.read(k("c"))(Future.unit).failed)
  }

  it should "take a binding's digest as a read key, never the binding" in {
    import scala.compiletime.testing.typeChecks
    // typeChecks runs when this file compiles: after changing the key type,
    // clean this module before trusting the result.
    typeChecks(
      """(gate: BrowserCoordinatorGate[Future], binding: spoonbill.server.BrowserBindingSecret) =>
        gate.read(binding)(Future.unit)"""
    ) shouldBe false
    typeChecks(
      """(gate: BrowserCoordinatorGate[Future], binding: spoonbill.server.BrowserBindingSecret) =>
        gate.read(binding.digest)(Future.unit)"""
    ) shouldBe true
  }
}
