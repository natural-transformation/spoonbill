package spoonbill.pekko

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.http.scaladsl.model.HttpRequest
import org.apache.pekko.http.scaladsl.server.Route
import org.apache.pekko.stream.Materializer
import org.reactivestreams.Publisher
import org.scalatest.BeforeAndAfterAll
import scala.concurrent.{Await, ExecutionContext, ExecutionContextExecutor, Future}
import scala.concurrent.duration.*
import spoonbill.pekko.util.SpoonbillStreamPublisher
import spoonbill.data.Bytes
import spoonbill.effect.{Effect, Reporter, Stream}
import spoonbill.reactivestreams.HttpResponseSourceContract
import spoonbill.server.SpoonbillServiceConfig
import spoonbill.server.internal.services.HttpResponseSource
import spoonbill.state.javaSerialization.*

final class PekkoHttpResponseSourceSpec extends HttpResponseSourceContract with BeforeAndAfterAll {
  private given ActorSystem = ActorSystem("pekko-http-response-source")
  private given Materializer = Materializer(summon[ActorSystem])
  private given ExecutionContext = summon[ActorSystem].dispatcher

  protected def serve(config: SpoonbillServiceConfig[Future, Int, Unit])(test: Int => Unit): Unit =
    TestHttpServer.withPort(pekkoHttpService(config), 10.seconds)(test)

  protected def direct(config: SpoonbillServiceConfig[Future, Int, Unit])(inspect: Future[?] => Unit): Int = {
    // Drain ready callbacks before inspecting the route's result.
    given inlineTasks: ExecutionContextExecutor = ExecutionContext.fromExecutor(_.run())
    val service = pekkoHttpService(config)
    try {
      Await.result(service.started, 10.seconds)
      val route = service.routes(PekkoHttpServerConfig())
      val run = Route.toFunction { context =>
        val result = route(context.withExecutionContext(inlineTasks))
        inspect(result)
        result
      }
      Await.result(run(HttpRequest(uri = "/source")), 5.seconds).status.intValue
    } finally {
      service.close()
      Await.result(service.termination, 10.seconds)
    }
  }

  protected def publisher(source: HttpResponseSource[Future, Bytes])(using Effect[Future]): Publisher[Bytes] =
    SpoonbillStreamPublisher.response(source)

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
