package spoonbill.akka

import _root_.akka.Done
import _root_.akka.actor.{ActorSystem, CoordinatedShutdown}
import _root_.akka.http.scaladsl.Http
import com.typesafe.config.ConfigFactory
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*
import spoonbill.reactivestreams.ActorHttpHostContract

final class AkkaHttpHostSpec extends ActorHttpHostContract {
  "The simple app" should "propagate route construction failure and terminate only its own actor system" in {
    val failure = new IllegalArgumentException("Invalid route")
    class Broken extends SimpleAkkaHttpSpoonbillApp() {
      def service: AkkaHttpService = _ => throw failure
    }
    val local = new Broken
    try {
      intercept[IllegalArgumentException](local.main(Array.empty)) should be theSameInstanceAs failure
      Await.result(local.actorSystem.whenTerminated, 10.seconds)
    } finally Await.result(local.actorSystem.terminate(), 10.seconds)

    val shared = ActorSystem()
    try {
      val external = new Broken { override implicit val actorSystem: ActorSystem = shared }
      // The unused system is private. Observe its actual termination without
      // adding a public accessor just for the test.
      val field = classOf[SimpleAkkaHttpSpoonbillApp].getDeclaredField("defaultSystem")
      field.setAccessible(true)
      val unused = field.get(external).asInstanceOf[ActorSystem]
      try {
        intercept[IllegalArgumentException](external.main(Array.empty)) should be theSameInstanceAs failure
        Await.result(unused.whenTerminated, 10.seconds)
        CoordinatedShutdown(shared).shutdownReason() shouldBe empty
        shared.whenTerminated.isCompleted shouldBe false
      } finally Await.result(unused.terminate(), 10.seconds)
    } finally Await.result(shared.terminate(), 10.seconds)
  }

  protected def host(fixture: Fixture, coordinated: Boolean): Host = {
    val app =
      if (coordinated) new App(fixture)
      else new App(fixture) {
        override implicit val actorSystem: ActorSystem = ActorSystem("direct-termination",
          ConfigFactory.parseString("akka.coordinated-shutdown.run-by-actor-system-terminate = off")
            .withFallback(ConfigFactory.load()))
      }
    CoordinatedShutdown(app.actorSystem).addTask(CoordinatedShutdown.PhaseServiceRequestsDone, "observe-shutdown") { () =>
      fixture.beforeSystemExit.trySuccess(fixture.cancellations.get())
      fixture.allowExit.map(_ => Done)(ExecutionContext.parasitic)
    }
    app
  }

  private class App(fixture: Fixture) extends SimpleAkkaHttpSpoonbillApp() with Host {
    private given ExecutionContext = actorSystem.dispatcher
    private lazy val owned = managedAkkaHttpService(fixture.config)(fixture.open)
    override private[spoonbill] def openManagedService() = Some(owned)
    def service: AkkaHttpService = fail("Unexpected public service construction")

    def closePages(): Unit = owned.close()

    def start(port: Int): Future[Int] =
      bind("127.0.0.1", port).map(_.localAddress.getPort)(ExecutionContext.parasitic)

    def terminated: Future[?] = actorSystem.whenTerminated

    def borrow(): Future[(Int, () => Future[Unit])] =
      Http().newServerAt("127.0.0.1", 0).bindFlow(owned.routes(AkkaHttpServerConfig())).map { binding =>
        binding.localAddress.getPort -> (() => binding.terminate(3.seconds).map(_ => ()))
      }

    def shutdown(): Future[Unit] = actorSystem.terminate().map(_ => ())(ExecutionContext.parasitic)
  }
}
