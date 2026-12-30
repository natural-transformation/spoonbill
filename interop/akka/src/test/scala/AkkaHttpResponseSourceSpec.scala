package spoonbill.akka

import _root_.akka.actor.ActorSystem
import _root_.akka.stream.Materializer
import org.reactivestreams.Publisher
import org.scalatest.BeforeAndAfterAll
import scala.concurrent.{Await, ExecutionContext, Future}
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

  protected def publish(stream: Stream[Future, Bytes], reporter: Reporter): Publisher[Bytes] =
    SpoonbillStreamPublisher.response(new HttpResponseSource(stream, reporter))

  override def afterAll(): Unit =
    try Await.result(summon[ActorSystem].terminate(), 10.seconds)
    finally super.afterAll()
}
