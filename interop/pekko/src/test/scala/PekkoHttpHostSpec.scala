package spoonbill.pekko

import org.apache.pekko.Done
import org.apache.pekko.actor.{ActorSystem, CoordinatedShutdown}
import org.apache.pekko.http.scaladsl.Http
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*
import spoonbill.reactivestreams.ActorHttpHostContract

final class PekkoHttpHostSpec extends ActorHttpHostContract {
  "The simple app" should "propagate route construction failure and terminate only its own actor system" in {
    val failure = new IllegalArgumentException("Invalid route")
    class Broken extends SimplePekkoHttpSpoonbillApp() {
      def service: PekkoHttpService = _ => throw failure
    }
    val local = new Broken
    try {
      intercept[IllegalArgumentException](local.main(Array.empty)) should be theSameInstanceAs failure
      Await.result(local.actorSystem.whenTerminated, 10.seconds)
    } finally Await.result(local.actorSystem.terminate(), 10.seconds)

    val shared = ActorSystem()
    try {
      val external = new Broken { override implicit val actorSystem: ActorSystem = shared }
      intercept[IllegalArgumentException](external.main(Array.empty)) should be theSameInstanceAs failure
      CoordinatedShutdown(shared).shutdownReason() shouldBe empty
      shared.whenTerminated.isCompleted shouldBe false
    } finally Await.result(shared.terminate(), 10.seconds)
  }

  protected def host(fixture: Fixture): Host = new SimplePekkoHttpSpoonbillApp() with Host {
    private given ExecutionContext = actorSystem.dispatcher
    private lazy val owned = managedPekkoHttpService(fixture.config)(fixture.open)
    override private[spoonbill] def openManagedService() = Some(owned)
    def service: PekkoHttpService = fail("Unexpected public service construction")

    CoordinatedShutdown(actorSystem).addTask(CoordinatedShutdown.PhaseServiceRequestsDone, "observe-shutdown") { () =>
      fixture.beforeSystemExit.trySuccess(fixture.cancellations.get())
      Future.successful(Done)
    }

    def start(port: Int): Future[Int] =
      bind("127.0.0.1", port).map(_.localAddress.getPort)(ExecutionContext.parasitic)

    def terminated: Future[?] = actorSystem.whenTerminated

    def borrow(): Future[(Int, () => Future[Unit])] =
      Http().newServerAt("127.0.0.1", 0).bindFlow(owned.routes(PekkoHttpServerConfig())).map { binding =>
        binding.localAddress.getPort -> (() => binding.terminate(3.seconds).map(_ => ()))
      }

    def shutdown(): Future[Unit] = actorSystem.terminate().map(_ => ())(ExecutionContext.parasitic)
  }
}
