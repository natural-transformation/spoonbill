package spoonbill.state.ownership

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, Future, Promise}
import scala.concurrent.duration.*
import spoonbill.{Metrics, Qsid}
import spoonbill.internal.TimerTestSupport.Reports
import spoonbill.state.StateSerializer
import StorageProtocol.*

/** Compare all six readings after the fixture's work has settled. */
private[ownership] final case class StorageCounts(
  expirations: Long = 0L, stale: Long = 0L, uncertain: Long = 0L,
  renewalsFailed: Long = 0L, capacity: Long = 0L, pending: Long = 0L
)

private[ownership] object StorageCounts {
  def read(metrics: StorageMetrics): StorageCounts = StorageCounts(
    metrics.expirations, metrics.staleOperations, metrics.uncertainOutcomes,
    metrics.renewalFailures, metrics.capacityRefusals, metrics.pendingReleases
  )
}

final class StorageMetricsSpec extends AnyFlatSpec with Matchers {
  private def await[A](future: Future[A]): A = Await.result(future, 10.seconds)
  private given StateSerializer[Byte] = byte => Array(byte)

  "Storage metrics" should "distinguish stale owners and capacity from other refusals" in {
    for (reason <- Rejection.values) withClue(reason) {
      val metrics = new StorageMetrics
      val expected = reason match {
        case Rejection.Stale | Rejection.Lost => StorageCounts(stale = 1)
        case Rejection.Capacity => StorageCounts(capacity = 1)
        case _ => StorageCounts()
      }
      metrics.result(Result.Rejected(reason))
      StorageCounts.read(metrics) shouldBe expected
    }
  }

  "A remote page store" should "use the process-wide storage metrics by default" in {
    val f = new RemoteServiceFixture()
    try {
      val pages = f.keep(RemotePageStore.open(f.clients, f.workers, f.settings, f.timer, new Reports)(identity))
      await(pages.registration)
      pages.metrics should be theSameInstanceAs Metrics.storage
    } finally f.close()
  }

  for (expire <- List(false, true)) {
    it should s"finish a live view without charging its finalizer as stale (expired=$expire)" in {
      val f = new RemoteServiceFixture()
      try {
        val metrics = new StorageMetrics
        val pages = f.keep(RemotePageStore.open(f.clients, f.workers, f.settings, f.timer, new Reports,
          nanoTime = () => f.now.millis.toNanos, metrics = metrics)(identity))
        await(pages.registration)
        def render() = pages.renderLoaded(Qsid.of("device", "view").viewKey, Millis(20000))(Future.successful(1.toByte))(
          (page, _) => Future.successful(page))
        val page = await(render()).toOption.get
        val entered = Promise[Unit]()
        val exit = Promise[Unit]()
        val setup = new PageStore.Setup[Future] {
          def begin(stop: () => Future[Unit]): Boolean = true
          def lost(): Unit = ()
        }
        val result = pages.attach(page, setup) { _ =>
          pages.onShutdown(() => { exit.trySuccess(()); () }) shouldBe true
          entered.success(())
          exit.future
        }
        await(entered.future)
        if (expire) {
          f.now = f.clients.control.limits.leaseFor.value
          f.timer.fire()
          intercept[StateRepository.Rejected](await(pages.termination)).reason shouldBe Rejection.Lost
        } else pages.close()
        await(result) shouldBe Right(())
        val expected = StorageCounts(renewalsFailed = if (expire) 1 else 0)
        StorageCounts.read(metrics) shouldBe expected
        await(render()) shouldBe Left(Rejection.Lost)
        StorageCounts.read(metrics) shouldBe expected.copy(stale = 1)
      } finally f.close()
    }
  }
}
