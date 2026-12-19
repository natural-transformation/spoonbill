package spoonbill.state.ownership.jdbc

import avocet.Id
import java.io.IOException
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import scala.util.Using
import spoonbill.Qsid
import spoonbill.effect.Reporter
import spoonbill.state.ownership.{InMemoryLease, RemoteLease, RemoteRender, RenderRepository}
import spoonbill.state.ownership.StorageProtocol.*
import spoonbill.state.ownership.StorageProtocol.Command.*
import spoonbill.state.ownership.StorageProtocol.Result.*

final class PostgresRemoteRenderSpec extends AnyFlatSpec with Matchers {
  private val pageKey = Qsid.of("device", "page").viewKey
  private def await[A](future: Future[A]): A = Await.result(future, 15.seconds)

  private final class Fixture(db: StateDatabase, loseReplies: Boolean) extends InMemoryLease.Timer with AutoCloseable {
    val limits = Limits(Millis(100), Millis(50), Millis(30), Millis(60), 2, 2, 2, 32, 4, 64)
    private val store = PostgresStateRepository.create(db.source, limits)
    private def open() = PostgresStateRepository.open(StateDatabase.source(db.schema), store)
    val peer = open()
    private val backend = open()
    private def worker() = ExecutionContext.fromExecutorService(Executors.newSingleThreadExecutor())
    private val control = worker()
    private val render = worker()
    private val cleanup = worker()

    // Only the SQL clock moves. A local timeout cannot account for a refusal.
    def every(period: Millis)(tick: () => Unit): () => Unit = () => ()
    val lease = RemoteLease.start(open(), RemoteLease.Settings(Millis(10), Millis(5)), this, control,
      nanoTime = () => 0L)
    val published = Promise[(OperationId, PageRef)]()
    val resume = new CountDownLatch(1)
    @volatile var commits = Vector.empty[OperationId]
    private val renders = new RenderRepository {
      export backend.{admit, cancel, expiredCandidates, limits, read, renderRejection, resolve}
      def commit(id: OperationId): Result = {
        val result = backend.commit(id)
        val first = !commits.contains(id)
        commits :+= id
        if (loseReplies && first) {
          result match {
            case Published(page) =>
              published.success(id -> page)
              require(resume.await(60, TimeUnit.SECONDS))
            case _ => ()
          }
          throw new IOException("Lost render commit reply")
        }
        result
      }
    }
    val cleanupFailure = Promise[Throwable]()
    private val reporter = new Reporter {
      export Reporter.PrintReporter.{debug, info, warning}
      def error(message: String): Unit = error(message, new IllegalStateException(message))
      def error(message: String, cause: Throwable): Unit = { cleanupFailure.trySuccess(cause); () }
    }
    lazy val service = new RemoteRender[Future](lease, renders, open(), render, cleanup,
      RemoteRender.Settings(2, Millis(40), 2), reporter)

    def send(command: Command): Result = peer.commit(peer.admit(command).fold(e => fail(e.toString), identity))

    def close(): Unit = {
      resume.countDown()
      lease.close()
      val workers = List(control, render, cleanup)
      workers.foreach(_.shutdown())
      workers.foreach(w => if (!w.awaitTermination(15, TimeUnit.SECONDS)) w.shutdownNow())
    }
  }

  for (expire <- List(false, true)) {
    "A remote render" should s"replay both lost replies and recheck freshness before delivery (expired=$expire)" in {
      Using.resource(new StateDatabase()) { db =>
        Using.resource(new Fixture(db, loseReplies = true)) { f =>
          val epoch = await(f.lease.registration)
          val bytes = Array[Byte](1, 2)
          val response = f.service.renderLoaded(pageKey, Millis(5))(Future.successful("state")) { (page, state) =>
            bytes(0) = 9 // The renderer must have copied the codec's output already.
            Future.successful(page -> state)
          }(using _ => bytes)

          val (publish, page) = await(f.published.future)
          f.peer.resolve(publish) shouldBe Published(page)
          response.isCompleted shouldBe false
          if (expire) db.at(5)
          f.resume.countDown()
          val result = await(response)
          val reserve = f.commits.head
          f.commits shouldBe Vector(reserve, reserve, publish, publish)
          f.peer.resolve(reserve) shouldBe Reserved(RenderToken(page, reserve, epoch))
          if (expire) {
            result shouldBe Left(Rejection.Expired)
            f.peer.expiredCandidates(1) shouldBe List(ExpiryCandidate.Fresh(page, 5))
          } else {
            result shouldBe Right(page -> "state")
            val peer = f.send(Register(InstanceId(UUID.randomUUID()))).asInstanceOf[Registered].lease
            val claim = f.send(Claim(peer, page, Retention.Discard)).asInstanceOf[Claimed]
            f.peer.read(claim.owner, None) shouldBe ReadResult.Snapshot(1, Map(Id.TopLevel -> Vector[Byte](1, 2)))
          }
          f.lease.current shouldBe Some(epoch)
        }
      }
    }
  }

  it should "stop the epoch when PostgreSQL rejects the clock after the application loader returns" in {
    Using.resource(new StateDatabase()) { db =>
      db.at(1)
      Using.resource(new Fixture(db, loseReplies = false)) { f =>
        await(f.lease.registration)
        val loading = Promise[Unit]()
        val state = Promise[Byte]()
        val response = f.service.renderLoaded[Byte, Unit](pageKey, Millis(5)) {
          loading.success(())
          state.future
        }((_, _) => fail("Rendered after clock regression"))(using _ => fail("Encoded after clock regression"))
        await(loading.future)
        db.at(0)
        state.success(1.toByte)
        await(response) shouldBe Left(Rejection.Lost)
        val error = intercept[PostgresStateRepository.Failure](await(f.lease.termination))
        error.getCause.asInstanceOf[SQLException].getSQLState shouldBe "P0001"
        error.invalidatesLease shouldBe true
        f.lease.current shouldBe None
        // The same clock also refuses cleanup. Report that failure without
        // masking the one that stopped the lease.
        await(f.cleanupFailure.future).getCause.asInstanceOf[SQLException].getSQLState shouldBe "P0001"
      }
    }
  }
}
