package spoonbill.state.ownership.jdbc

import avocet.Id
import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}
import java.util.concurrent.atomic.AtomicLong
import javax.sql.DataSource
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import scala.util.Using
import spoonbill.Qsid
import spoonbill.state.ownership.{InMemoryLease, RemoteLease, RemoteStateManager, StateRepository}
import spoonbill.state.ownership.StorageProtocol.*
import spoonbill.state.ownership.StorageProtocol.Command.*
import spoonbill.state.ownership.StorageProtocol.Result.*

class PostgresRemoteLeaseSpec extends AnyFlatSpec with Matchers {
  private final class Timer extends InMemoryLease.Timer {
    private var task: () => Unit = () => ()
    def every(period: Millis)(tick: () => Unit): () => Unit = {
      task = tick
      () => task = () => ()
    }
    def fire(): Unit = task()
  }

  "A remote lease" should "renew and release while both a serializer and ordinary connection checkout stall" in {
    Using.resource(new StateDatabase()) { db =>
      val limits = Limits(Millis(100), Millis(50), Millis(30), Millis(60), 1, 1, 1, 16, 5, 64)
      val store = PostgresStateRepository.create(db.source, limits)
      val control = PostgresStateRepository.open(StateDatabase.source(db.schema), store)
      def send(command: Command): Result = control.commit(control.admit(command).fold(e => fail(e.toString), identity))
      def await[A](future: Future[A]): A = Await.result(future, 10.seconds)

      val encoding = Promise[Thread]()
      val checkout = new CountDownLatch(1)
      val resume = new CountDownLatch(1)
      val ordinary = StateDatabase.proxy(classOf[DataSource], db.source) {
        case ("getConnection", open) if encoding.isCompleted =>
          checkout.countDown()
          require(resume.await(60, TimeUnit.SECONDS))
          open()
      }
      val pages = PostgresStateRepository.open(ordinary, store)
      def worker() = ExecutionContext.fromExecutorService(Executors.newSingleThreadExecutor())
      val jdbc = worker()
      val service = worker()
      val reserved = worker()
      val timer = new Timer
      val now = new AtomicLong()
      def at(millis: Long): Unit = {
        db.at(millis)
        now.set(millis.millis.toNanos)
      }
      val lease = RemoteLease.start(control, RemoteLease.Settings(Millis(30), Millis(5)), timer, reserved,
        nanoTime = () => now.get())
      try {
        val epoch = await(lease.registration)
        val token = send(Reserve(epoch, Qsid.of("device", "page").viewKey)).asInstanceOf[Reserved].render
        val initial = Vector[Byte](1)
        send(Publish(token, initial, Millis(50))) shouldBe Published(token.page)
        val claim = send(Claim(epoch, token.page, Retention.Discard)).asInstanceOf[Claimed]
        val client = pages.client[Future](jdbc, service)
        val cell = new RemoteStateManager[Future](client, claim, maxQueued = 1, supervision = Some(lease))
        val serviceThread = await(Future(Thread.currentThread())(service))
        val edit = Future {
          cell.manager.write[Byte](Id.TopLevel, 2)(using value => {
            encoding.success(Thread.currentThread())
            require(resume.await(60, TimeUnit.SECONDS))
            Array(value)
          })
        }(service).flatten
        await(encoding.future) shouldBe serviceThread
        val read = client.read(claim.owner, None)
        checkout.await(10, TimeUnit.SECONDS) shouldBe true

        at(30)
        timer.fire()
        await(Future(())(reserved)) // Drain the renewal before moving past the original deadline.
        at(100)
        lease.current shouldBe Some(epoch)
        await(Future(control.read(claim.owner, None))(reserved)) shouldBe
          ReadResult.Snapshot(claim.revision, Map(Id.TopLevel -> initial))
        cell.retire()
        await(Future(send(Release(claim.owner, Retention.Discard)))(reserved)) shouldBe Released
        edit.isCompleted shouldBe false
        read.isCompleted shouldBe false

        resume.countDown()
        await(read) shouldBe ReadResult.Lost
        intercept[StateRepository.Rejected](await(edit)).reason shouldBe Rejection.Lost
      } finally {
        resume.countDown()
        lease.close()
        List(jdbc, service, reserved).foreach(_.shutdownNow())
      }
    }
  }
}
