package spoonbill.pekko

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.stream.Materializer
import org.reactivestreams.Publisher
import org.scalatest.BeforeAndAfterAll
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*
import spoonbill.pekko.util.SpoonbillStreamPublisher
import spoonbill.data.Bytes
import spoonbill.effect.{Reporter, Stream}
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

  protected def publish(stream: Stream[Future, Bytes], reporter: Reporter): Publisher[Bytes] =
    SpoonbillStreamPublisher.response(new HttpResponseSource(stream, reporter))

  override def afterAll(): Unit =
    try Await.result(summon[ActorSystem].terminate(), 10.seconds)
    finally super.afterAll()
}
