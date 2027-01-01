package spoonbill.akka

import _root_.akka.actor.ActorSystem
import _root_.akka.http.scaladsl.model.HttpRequest
import _root_.akka.http.scaladsl.server.Route
import _root_.akka.stream.Materializer
import org.reactivestreams.Publisher
import org.scalatest.BeforeAndAfterAll
import scala.concurrent.{Await, ExecutionContext, ExecutionContextExecutor, Future}
import scala.concurrent.duration.*
import spoonbill.akka.util.SpoonbillStreamPublisher
import spoonbill.data.Bytes
import spoonbill.effect.{Reporter, Stream}
import spoonbill.reactivestreams.HttpResponseSourceContract
import spoonbill.server.SpoonbillServiceConfig
import spoonbill.server.internal.services.HttpResponseSource
import spoonbill.state.javaSerialization.*

final class AkkaHttpResponseSourceSpec extends HttpResponseSourceContract with BeforeAndAfterAll {
  private given ActorSystem = ActorSystem("akka-http-response-source")
  private given Materializer = Materializer(summon[ActorSystem])
  private given ExecutionContext = summon[ActorSystem].dispatcher

  protected def serve(config: SpoonbillServiceConfig[Future, Int, Unit])(test: Int => Unit): Unit =
    TestHttpServer.withPort(akkaHttpService(config), 10.seconds)(test)

  protected def direct(config: SpoonbillServiceConfig[Future, Int, Unit])(inspect: Future[?] => Unit): Unit = {
    // Drain ready callbacks before inspecting the route's result.
    given inlineTasks: ExecutionContextExecutor = ExecutionContext.fromExecutor(_.run())
    val service = akkaHttpService(config)
    try {
      Await.result(service.started, 10.seconds)
      val route = service.routes(AkkaHttpServerConfig())
      val run = Route.toFunction { context =>
        val result = route(context.withExecutionContext(inlineTasks))
        inspect(result)
        result
      }
      Await.result(run(HttpRequest(uri = "/source")), 5.seconds).status.intValue shouldBe 200
    } finally {
      service.close()
      Await.result(service.termination, 10.seconds)
    }
  }

  protected def publish(
    stream: Stream[Future, Bytes],
    reporter: Reporter,
    scheduleOn: ExecutionContext
  ): Publisher[Bytes] = {
    given ExecutionContext = scheduleOn
    SpoonbillStreamPublisher.response(new HttpResponseSource(stream, reporter))
  }

  override def afterAll(): Unit =
    try Await.result(summon[ActorSystem].terminate(), 10.seconds)
    finally super.afterAll()
}
