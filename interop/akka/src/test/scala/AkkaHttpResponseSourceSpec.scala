package spoonbill.akka

import _root_.akka.actor.ActorSystem
import _root_.akka.http.scaladsl.model.{HttpMethods, HttpProtocols, HttpRequest, StatusCodes}
import _root_.akka.http.scaladsl.server.Route
import _root_.akka.stream.Materializer
import org.reactivestreams.Publisher
import org.scalatest.BeforeAndAfterAll
import scala.concurrent.{Await, ExecutionContext, ExecutionContextExecutor, Future}
import scala.concurrent.duration.*
import spoonbill.akka.util.SpoonbillStreamPublisher
import spoonbill.data.Bytes
import spoonbill.effect.{Effect, Reporter, Stream}
import spoonbill.reactivestreams.HttpResponseSourceContract
import spoonbill.server.{HttpResponse, SpoonbillServiceConfig, StateLoader}
import spoonbill.web.Response
import spoonbill.server.internal.services.HttpResponseSource
import spoonbill.state.javaSerialization.*

final class AkkaHttpResponseSourceSpec extends HttpResponseSourceContract with BeforeAndAfterAll {
  private given ActorSystem = ActorSystem("akka-http-response-source")
  private given Materializer = Materializer(summon[ActorSystem])
  private given ExecutionContext = summon[ActorSystem].dispatcher

  protected def serve(config: SpoonbillServiceConfig[Future, Int, Unit])(test: Int => Unit): Unit =
    TestHttpServer.withPort(akkaHttpService(config), 10.seconds)(test)

  protected def direct(config: SpoonbillServiceConfig[Future, Int, Unit])(inspect: Future[?] => Unit): Int = {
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
      Await.result(run(HttpRequest(uri = "/source")), 5.seconds).status.intValue
    } finally {
      service.close()
      Await.result(service.termination, 10.seconds)
    }
  }

  "Akka 205 framing" should "close only HTTP/1.x responses that need a delimiter" in {
    val service = akkaHttpService(SpoonbillServiceConfig[Future, Int, Unit](
      stateLoader = StateLoader.default(0),
      http = { case request =>
        val headers = if (request.pq.mkString == "/keep") List("cOnNeCtIoN" -> "keep-alive") else Nil
        HttpResponse[Future](Response.Status.ResetContent, headers)
      }
    ))
    try {
      Await.result(service.started, 10.seconds)
      val run = Route.toFunction(service.routes(AkkaHttpServerConfig()))
      for ((method, protocol, path, expected) <- List(
        (HttpMethods.GET, HttpProtocols.`HTTP/1.1`, "/keep", List("close")),
        (HttpMethods.POST, HttpProtocols.`HTTP/1.1`, "/reset", List("close")),
        (HttpMethods.HEAD, HttpProtocols.`HTTP/1.1`, "/reset", Nil),
        (HttpMethods.GET, HttpProtocols.`HTTP/2.0`, "/reset", Nil)
      )) withClue(s"$method $protocol $path") {
        val reply = Await.result(run(HttpRequest(method = method, uri = path, protocol = protocol)), 5.seconds)
        reply.status shouldBe StatusCodes.ResetContent
        reply.entity.isKnownEmpty() shouldBe true
        reply.headers.filter(_.is("connection")).map(_.value()).toList shouldBe expected
      }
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
