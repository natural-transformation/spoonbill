package spoonbill.effect.scoped

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.Try
import spoonbill.effect.Effect

final class HubSpec extends AnyFlatSpec with Matchers {
  private given ExecutionContext = ExecutionContext.parasitic
  private def await[A](future: Future[A]): A = Await.result(future, 5.seconds)
  private val capacity = Capacity.from(4).get

  private final class Fixture(cleanup: ExecutionContext = ExecutionContext.parasitic) {
    val reports = new ConcurrentLinkedQueue[Throwable]
    // Run cleanup on the calling thread so all orderings are driven by the gates below.
    private val engine = new StreamEngine(e => { reports.add(e); () }, cleanup)
    given StreamRuntime[Future] = engine.bind(new FutureStreamBackend(Effect.futureEffect))

    def page[A](body: Scope[Future] => A): A = {
      val ready = Promise[Scope[Future]]()
      val leave = Promise[Unit]()
      val result = Scope.scoped[Future, Unit] { scope => ready.success(scope); leave.future }
      try body(await(ready.future))
      finally {
        leave.success(())
        await(result.recover { case _: StreamCanceled => () })
      }
    }

    val reading, interrupted, closed = Promise[Unit]()
    val answer = Promise[Option[Int]]()
    val source = Stream.resource[Future, Int] { opening =>
      val input = new Input[Future, Int] {
        def read(): Future[Option[Int]] = { reading.success(()); answer.future }
        def interrupt(): Future[Unit] = { interrupted.success(()); Future.unit }
        def close(): Future[Unit] = { closed.success(()); Future.unit }
      }
      opening.acquire(Future.successful(input))(_.close())
    }
  }

  "A scoped hub" should "drain a slow lane after fast EOF and unlink each producer" in {
    val f = new Fixture
    import f.given
    f.page { owner =>
      for (_ <- 1 to 200) {
        val hub = await(owner.hub(Stream.Values[Future, Int](Vector(1, 2)), capacity))
        f.page { reader =>
          val slow = await(reader.open(hub.subscribe))
          await(hub.subscribe.fold(0)(_ + _)) shouldBe 3
          owner.activeChildren shouldBe 1
          await(reader.open(hub.subscribe).failed).getMessage shouldBe "Hub is closed"
          await(slow.fold(Vector.empty[Int])(_ :+ _)) shouldBe Vector(1, 2)
          owner.activeChildren shouldBe 0
        }
      }
    }
    f.reports.isEmpty shouldBe true
  }

  it should "release the owner of an ended hub while another page still has unread values" in {
    val f = new Fixture
    import f.given
    f.page { reader =>
      val slow = f.page { owner =>
        val hub = await(owner.hub(Stream.Values[Future, Int](Vector(1, 2)), capacity))
        val lane = await(reader.open(hub.subscribe))
        await(hub.subscribe.fold(0)(_ + _)) shouldBe 3
        owner.activeChildren shouldBe 1
        lane
      }
      // The owner has finished. Its withdrawal discards the queued tail.
      await(slow.pull().failed) shouldBe a[StreamCanceled]
    }
    f.reports.isEmpty shouldBe true
  }

  it should "release the subscriber lock before the last read retires the producer" in {
    val onDispatch = new AtomicReference[() => Unit]
    val f = new Fixture(ExecutionContext.fromExecutor { task =>
      Option(onDispatch.getAndSet(null)).foreach(_())
      ExecutionContext.parasitic.execute(task)
    })
    import f.given
    f.page { owner =>
      val hub = await(owner.hub(Stream.Values[Future, Int](Vector(7)), capacity))
      f.page { reader =>
        val slow = await(reader.open(hub.subscribe))
        await(hub.subscribe.fold(0)(_ + _)) shouldBe 7
        owner.activeChildren shouldBe 1
        // Taking the last queued value dispatches the producer's release.
        // Another thread must be able to enter the reader before that dispatch returns.
        val checked = Promise[Int]()
        onDispatch.set(() => {
          val count = Future(reader.activeChildren)(ExecutionContext.global)
          checked.complete(Try(await(count)))
          ()
        })
        await(slow.pull()) shouldBe Some(7)
        await(checked.future) shouldBe 1
        owner.activeChildren shouldBe 0
        await(slow.pull()) shouldBe None
      }
    }
    f.reports.isEmpty shouldBe true
  }

  it should "keep an in-flight read for a replacement that joins before publication" in {
    val f = new Fixture
    f.page { owner =>
      val hub = await(owner.hub(f.source, capacity))
      f.page { leaving =>
        val pull = await(leaving.open(hub.subscribe)).pull()
        await(f.reading.future)
        await(leaving.requestStop())
        await(pull.failed) shouldBe a[StreamCanceled]
      }
      f.interrupted.isCompleted shouldBe false
      f.page { joining =>
        val next = await(joining.open(hub.subscribe))
        f.answer.success(Some(42))
        await(next.pull()) shouldBe Some(42)
      }
    }
    await(f.closed.future)
  }

  it should "retain a failure for idle lanes and drop their queued tails after unlinking" in {
    val f = new Fixture
    val error = new Exception("producer")
    val source = Stream.Values[Future, Int](Vector(1, 2)).evalMap {
      case 1 => Future.successful(1)
      case _ => Future.failed(error)
    }
    f.page { owner =>
      val hub = await(owner.hub(source, capacity))
      f.page { reader =>
        val idle = await(reader.open(hub.subscribe))
        val fast = await(reader.open(hub.subscribe))
        await(fast.pull()) shouldBe Some(1)
        await(fast.pull().failed) should be theSameInstanceAs error
        owner.activeChildren shouldBe 0
        await(idle.pull().failed) should be theSameInstanceAs error
        await(reader.open(hub.subscribe).failed).getMessage shouldBe "Hub is closed"
      }
    }
    f.reports.isEmpty shouldBe true
  }

  it should "report the failure of a read whose last subscriber has left, even after owner stop" in {
    for (stopOwner <- List(false, true)) {
      val f = new Fixture
      val error = new Exception("late")
      f.page { owner =>
        val hub = await(owner.hub(f.source, capacity))
        f.page { reader =>
          val pending = await(reader.open(hub.subscribe)).pull()
          await(f.reading.future)
          await(reader.requestStop())
          await(pending.failed) shouldBe a[StreamCanceled]
        }
        if (stopOwner) {
          await(owner.requestStop())
          await(f.interrupted.future)
        }
        owner.activeChildren shouldBe 1
        f.closed.isCompleted shouldBe false
        f.answer.failure(error)
        await(f.closed.future)
        owner.activeChildren shouldBe 0
      }
      f.reports.asScala.toList shouldBe List(error)
    }
  }
}
